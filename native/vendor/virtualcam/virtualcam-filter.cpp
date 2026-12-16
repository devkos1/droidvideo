#include "virtualcam-filter.hpp"
#include "sleepto.h"

#include <shlobj_core.h>
#include <strsafe.h>
#include <inttypes.h>
#include <vector>
#include <tuple>

using namespace DShow;

extern bool initialize_placeholder();
extern const uint8_t *get_placeholder_ptr();
extern const bool get_placeholder_size(int *out_cx, int *out_cy);
extern volatile long locks;

/* ========================================================================= */

static enum target_format to_target_format(VideoFormat fmt, bool top_down)
{
	if (fmt == VideoFormat::I420)
		return TARGET_FORMAT_I420;
	if (fmt == VideoFormat::YUY2)
		return TARGET_FORMAT_YUY2;
	if (fmt == VideoFormat::XRGB || fmt == VideoFormat::ARGB)
		return top_down ? TARGET_FORMAT_RGB32_TOPDOWN : TARGET_FORMAT_RGB32;
	return TARGET_FORMAT_NV12;
}

VCamFilter::VCamFilter() : OutputFilter()
{
	thread_start = CreateEvent(nullptr, true, false, nullptr);
	thread_stop = CreateEvent(nullptr, true, false, nullptr);

	format = VideoFormat::NV12;
	placeholder.scaled_data = nullptr;
	in_obs = false; // Separate DroidVideo queue: safe to capture in OBS.

	uint32_t active_cx = 1920;
	uint32_t active_cy = 1080;
	uint64_t active_interval = 333333;

	vq = video_queue_open();
	if (vq) {
		if (video_queue_state(vq) == SHARED_QUEUE_STATE_READY) {
			video_queue_get_info(vq, &active_cx, &active_cy, &active_interval);
		}
		video_queue_close(vq);
		vq = nullptr;
	} else {
		wchar_t res_file[MAX_PATH];
		if (SUCCEEDED(SHGetFolderPathW(nullptr, CSIDL_APPDATA, nullptr, SHGFP_TYPE_CURRENT, res_file))) {
			StringCbCatW(res_file, sizeof(res_file), L"\\droidvideo-virtualcam.txt");
			HANDLE hfile = CreateFileW(res_file, GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE, nullptr,
						   OPEN_EXISTING, 0, nullptr);
			if (hfile != INVALID_HANDLE_VALUE) {
				char res[128];
				DWORD len = 0;
				if (ReadFile(hfile, res, sizeof(res) - 1, &len, nullptr)) {
					res[len] = 0;
					uint32_t rcx = 0, rcy = 0;
					uint64_t rint = 0;
					if (sscanf(res, "%" PRIu32 "x%" PRIu32 "x%" PRIu64, &rcx, &rcy, &rint) == 3 &&
					    rcx >= 64 && rcy >= 64 && rcx <= 4096 && rcy <= 4096 && !(rcx & 1) &&
					    !(rcy & 1) && rint >= 100000 && rint <= 1000000) {
						active_cx = rcx;
						active_cy = rcy;
						active_interval = rint;
					}
				}
				CloseHandle(hfile);
			}
		}
	}

	// Advertise active/last resolution FIRST across all four common DirectShow pixel formats
	// (NV12, YUY2, I420, RGB32), followed by full 4K/1440p/1080p/720p/480p presets so apps
	// like stop-motion capture software never cap at 1280x720 or miss YUY2/RGB32 high-res modes.
	std::vector<std::tuple<uint32_t, uint32_t, uint64_t>> seen;
	auto addPreset = [&](uint32_t cx, uint32_t cy, uint64_t interval) {
		for (const auto &entry : seen) {
			if (std::get<0>(entry) == cx && std::get<1>(entry) == cy &&
			    std::get<2>(entry) == interval)
				return;
		}
		seen.emplace_back(cx, cy, interval);
		AddVideoFormat(VideoFormat::NV12, (int)cx, (int)cy, (long long)interval);
		AddVideoFormat(VideoFormat::YUY2, (int)cx, (int)cy, (long long)interval);
		AddVideoFormat(VideoFormat::I420, (int)cx, (int)cy, (long long)interval);
		AddVideoFormat(VideoFormat::XRGB, (int)cx, (int)cy, (long long)interval);
	};

	// Default to landscape (standard webcam 16:9) so apps never get trapped in a portrait pin
	// when the phone was briefly held upright, while still exposing portrait resolutions in the list.
	uint32_t default_cx = active_cx >= active_cy ? active_cx : active_cy;
	uint32_t default_cy = active_cx >= active_cy ? active_cy : active_cx;

	addPreset(default_cx, default_cy, active_interval);
	if (active_cx != default_cx || active_cy != default_cy)
		addPreset(active_cx, active_cy, active_interval);
	addPreset(3840, 2160, 333333);
	addPreset(2560, 1440, 333333);
	addPreset(1920, 1080, 166666);
	addPreset(1920, 1080, 333333);
	addPreset(1280, 720, 166666);
	addPreset(1280, 720, 333333);
	addPreset(640, 480, 333333);
	addPreset(1080, 1920, 333333);
	addPreset(2160, 3840, 333333);

	SetVideoFormat(VideoFormat::NV12, (int)default_cx, (int)default_cy, (long long)active_interval);
	obs_cx = default_cx;
	obs_cy = default_cy;
	obs_interval = active_interval;

	/* ---------------------------------------- */

	th = std::thread([this] { Thread(); });

	AddRef();
	os_atomic_inc_long(&locks);
}

VCamFilter::~VCamFilter()
{
	SetEvent(thread_stop);
	if (th.joinable())
		th.join();
	video_queue_close(vq);

	if (placeholder.scaled_data)
		free(placeholder.scaled_data);

	os_atomic_dec_long(&locks);
}

const wchar_t *VCamFilter::FilterName() const
{
	return L"VCamFilter";
}

STDMETHODIMP VCamFilter::Pause()
{
	HRESULT hr;

	hr = OutputFilter::Pause();
	if (FAILED(hr)) {
		return hr;
	}

	os_atomic_set_bool(&active, true);
	SetEvent(thread_start);
	return S_OK;
}

STDMETHODIMP VCamFilter::Run(REFERENCE_TIME tStart)
{
	os_atomic_set_bool(&active, true);
	return OutputFilter::Run(tStart);
}

STDMETHODIMP VCamFilter::Stop()
{
	os_atomic_set_bool(&active, false);
	return OutputFilter::Stop();
}

inline uint64_t VCamFilter::GetTime()
{
	if (!!clock) {
		REFERENCE_TIME rt;
		HRESULT hr = clock->GetTime(&rt);
		if (SUCCEEDED(hr)) {
			return (uint64_t)rt;
		}
	}

	return gettime_100ns();
}

void VCamFilter::Thread()
{
	HANDLE h[2] = {thread_start, thread_stop};
	DWORD ret = WaitForMultipleObjects(2, h, false, INFINITE);
	if (ret != WAIT_OBJECT_0)
		return;

	uint64_t cur_time = gettime_100ns();
	uint64_t filter_time = GetTime();

	obs_cx = (uint32_t)GetCX();
	obs_cy = (uint32_t)GetCY();
	obs_interval = (uint64_t)GetInterval();
	filter_cx = obs_cx;
	filter_cy = obs_cy;
	format = GetVideoFormat();
	top_down = IsTopDown();
	enum target_format tfmt = to_target_format(format, top_down);

	/* ---------------------------------------- */
	/* load placeholder image                   */

	if (initialize_placeholder()) {
		placeholder.source_data = get_placeholder_ptr();
		get_placeholder_size(&placeholder.cx, &placeholder.cy);
	} else {
		placeholder.source_data = nullptr;
	}

	/* Created dynamically based on output resolution changes */
	placeholder.scaled_data = nullptr;

	nv12_scale_init(&scaler, tfmt, obs_cx, obs_cy, obs_cx, obs_cy);
	nv12_scale_init(&placeholder.scaler, tfmt, obs_cx, obs_cy, placeholder.cx, placeholder.cy);

	UpdatePlaceholder();

	while (!stopped()) {
		if (os_atomic_load_bool(&active))
			Frame(filter_time);
		sleepto_100ns(cur_time += obs_interval);
		filter_time += obs_interval;
	}
}

void VCamFilter::Frame(uint64_t ts)
{
	uint32_t new_obs_cx = obs_cx;
	uint32_t new_obs_cy = obs_cy;
	uint64_t new_obs_interval = obs_interval;

	/* cx, cy and interval are the resolution and frame rate of the
	   virtual camera _source_, ie OBS' output. Do not confuse cx / cy
	   with GetCX() / GetCY() / GetInterval() which return the virtualcam
	   filter output! */

	if (!vq) {
		vq = video_queue_open();
	}

	enum queue_state state = video_queue_state(vq);
	if (state != prev_state) {
		if (state == SHARED_QUEUE_STATE_READY) {
			/* The virtualcam output from OBS has started, get
			   the actual cx / cy of the data stream */
			video_queue_get_info(vq, &new_obs_cx, &new_obs_cy, &new_obs_interval);
		} else if (state == SHARED_QUEUE_STATE_STOPPING) {
			video_queue_close(vq);
			vq = nullptr;
		}

		prev_state = state;
	}

	uint32_t new_filter_cx = (uint32_t)GetCX();
	uint32_t new_filter_cy = (uint32_t)GetCY();

	if (state != SHARED_QUEUE_STATE_READY) {
		/* Virtualcam output not yet started, assume it's
		   the same resolution as the filter output */
		new_obs_cx = new_filter_cx;
		new_obs_cy = new_filter_cy;
		new_obs_interval = GetInterval();
	}

	if (new_obs_cx != obs_cx || new_obs_cy != obs_cy || new_obs_interval != obs_interval) {
		/* The res / FPS of the video coming from OBS has
		   changed, update parameters as needed */
		if (in_obs) {
			/* If the vcam is being used inside obs, adjust
			   the format we present to match */
			SetVideoFormat(GetVideoFormat(), new_obs_cx, new_obs_cy, new_obs_interval);

			/* Update the new filter size immediately since we
			   know it just changed above */
			new_filter_cx = new_obs_cx;
			new_filter_cy = new_obs_cy;
		}

		/* Re-initialize the main scaler to use the new resolution */
		nv12_scale_init(&scaler, scaler.format, new_filter_cx, new_filter_cy, new_obs_cx, new_obs_cy);

		obs_cx = new_obs_cx;
		obs_cy = new_obs_cy;
		obs_interval = new_obs_interval;
		filter_cx = new_filter_cx;
		filter_cy = new_filter_cy;

		UpdatePlaceholder();

	} else if (new_filter_cx != filter_cx || new_filter_cy != filter_cy) {
		filter_cx = new_filter_cx;
		filter_cy = new_filter_cy;

		/* Re-initialize the main scaler to use the new resolution */
		nv12_scale_init(&scaler, scaler.format, new_filter_cx, new_filter_cy, new_obs_cx, new_obs_cy);

		UpdatePlaceholder();
	}

	VideoFormat current_format = GetVideoFormat();
	bool current_top_down = IsTopDown();

	if (current_format != format || current_top_down != top_down) {
		/* The output format changed, update the scalers */
		scaler.format = placeholder.scaler.format = to_target_format(current_format, current_top_down);
		format = current_format;
		top_down = current_top_down;

		UpdatePlaceholder();
	}

	/* Actual output */
	uint8_t *ptr;
	if (LockSampleData(&ptr)) {
		if (state == SHARED_QUEUE_STATE_READY)
			ShowOBSFrame(ptr);
		else
			ShowDefaultFrame(ptr);

		UnlockSampleData(ts, ts + obs_interval);
	}
}

void VCamFilter::ShowOBSFrame(uint8_t *ptr)
{
	uint64_t temp;
	if (!video_queue_read(vq, &scaler, ptr, &temp)) {
		video_queue_close(vq);
		vq = nullptr;
	}
}

void VCamFilter::ShowDefaultFrame(uint8_t *ptr)
{
	if (placeholder.scaled_data) {
		memcpy(ptr, placeholder.scaled_data, GetOutputBufferSize());
	} else {
		memset(ptr, 127, GetOutputBufferSize());
	}
}

/* Called when the output resolution or format has changed to re-scale
   the placeholder graphic into the placeholder.scaled_data buffer. */
void VCamFilter::UpdatePlaceholder(void)
{
	if (!placeholder.source_data)
		return;

	if (placeholder.scaled_data)
		free(placeholder.scaled_data);

	placeholder.scaled_data = (uint8_t *)malloc(GetOutputBufferSize());
	if (!placeholder.scaled_data)
		return;

	if (placeholder.cx == GetCX() && placeholder.cy == GetCY() && placeholder.scaler.format == TARGET_FORMAT_NV12) {
		/* No scaling necessary if it matches exactly */
		memcpy(placeholder.scaled_data, placeholder.source_data, GetOutputBufferSize());
	} else {
		nv12_scale_init(&placeholder.scaler, placeholder.scaler.format, GetCX(), GetCY(), placeholder.cx,
				placeholder.cy);
		nv12_do_scale(&placeholder.scaler, placeholder.scaled_data, placeholder.source_data);
	}
}

/* Calculate the size of the output buffer based on the filter's
   resolution and format */
const int VCamFilter::GetOutputBufferSize(void)
{
	int bits = VFormatBits(GetVideoFormat());
	return (int)((size_t)GetCX() * (size_t)GetCY() * (size_t)bits / 8);
}
