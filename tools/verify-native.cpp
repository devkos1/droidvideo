// Test harness: no registry writes and no installed camera required.
#include <windows.h>
#include <dshow.h>
#include <cstdio>
#include <cstring>
#include <vector>
#include "shared-memory-queue.h"
#include "tiny-nv12-scale.h"

static const GUID TEST_MEDIASUBTYPE_I420 = {0x30323449, 0x0000, 0x0010, {0x80, 0x00, 0x00, 0xaa, 0x00, 0x38, 0x9b, 0x71}};

static void freeMt(AM_MEDIA_TYPE *mt) {
    if (!mt) return;
    if (mt->cbFormat) CoTaskMemFree(mt->pbFormat);
    if (mt->pUnk) mt->pUnk->Release();
    CoTaskMemFree(mt);
}

int wmain(int argc, wchar_t **argv) {
    if (argc == 2) {
        CoInitialize(nullptr);
        auto dll = LoadLibraryW(argv[1]);
        if (!dll) return 10;
        auto factory = (HRESULT(WINAPI *)(REFCLSID, REFIID, void **))GetProcAddress(dll, "DllGetClassObject");
        if (!factory) return 11;
        const CLSID cls = {0x7b9f2d13, 0xe481, 0x4ea5, {0xa8, 0x53, 0x4d, 0x70, 0x6f, 0xe1, 0xa2, 0x99}};
        IClassFactory *f = nullptr;
        if (FAILED(factory(cls, IID_IClassFactory, (void **)&f))) return 12;
        IBaseFilter *filter = nullptr;
        if (FAILED(f->CreateInstance(nullptr, IID_IBaseFilter, (void **)&filter))) return 13;
        f->Release();
        IEnumPins *pins = nullptr;
        filter->EnumPins(&pins);
        IPin *pin = nullptr;
        if (pins->Next(1, &pin, nullptr) != S_OK) return 14;
        IAMStreamConfig *config = nullptr;
        if (FAILED(pin->QueryInterface(IID_IAMStreamConfig, (void **)&config))) return 15;
        AM_MEDIA_TYPE *initial = nullptr;
        if (FAILED(config->GetFormat(&initial))) return 17;
        auto *initialVideo = (VIDEOINFOHEADER *)initial->pbFormat;
        if (initialVideo->bmiHeader.biWidth <= 0 || initialVideo->bmiHeader.biHeight <= 0 || initialVideo->AvgTimePerFrame <= 0) return 18;
        freeMt(initial);

        int count = 0, size = 0;
        config->GetNumberOfCapabilities(&count, &size);
        bool fullNV12 = false, fullYUY2 = false, fullI420 = false, fullRGB32 = false;
        bool uhdNV12 = false, uhdYUY2 = false, uhdI420 = false, uhdRGB32 = false;
        AM_MEDIA_TYPE *uhdYuy2Mt = nullptr;
        AM_MEDIA_TYPE *fullRgb32Mt = nullptr;
        std::vector<BYTE> caps(size);
        for (int i = 0; i < count; i++) {
            AM_MEDIA_TYPE *mt = nullptr;
            if (SUCCEEDED(config->GetStreamCaps(i, &mt, caps.data()))) {
                auto *v = (VIDEOINFOHEADER *)mt->pbFormat;
                int w = v->bmiHeader.biWidth, h = v->bmiHeader.biHeight;
                bool is1080p60 = (w == 1920 && h == 1080 && v->AvgTimePerFrame <= 166667);
                bool is4k30 = (w == 3840 && h == 2160 && v->AvgTimePerFrame <= 333334);
                if (mt->subtype == MEDIASUBTYPE_NV12) { fullNV12 |= is1080p60; uhdNV12 |= is4k30; }
                if (mt->subtype == MEDIASUBTYPE_YUY2) {
                    fullYUY2 |= is1080p60;
                    if (is4k30) { uhdYUY2 = true; if (!uhdYuy2Mt) { uhdYuy2Mt = mt; mt = nullptr; } }
                }
                if (mt && mt->subtype == TEST_MEDIASUBTYPE_I420) { fullI420 |= is1080p60; uhdI420 |= is4k30; }
                if (mt && mt->subtype == MEDIASUBTYPE_RGB32) {
                    if (v->bmiHeader.biCompression != BI_RGB) return 22;
                    if (is1080p60) { fullRGB32 = true; if (!fullRgb32Mt) { fullRgb32Mt = mt; mt = nullptr; } }
                    uhdRGB32 |= is4k30;
                }
                freeMt(mt);
            }
        }
        // Verify SetFormat cleanly switches to 4K YUY2 and 1080p60 RGB32 (and rejects unsupported MJPEG).
        if (!uhdYuy2Mt || FAILED(config->SetFormat(uhdYuy2Mt))) return 23;
        AM_MEDIA_TYPE *check = nullptr;
        if (FAILED(config->GetFormat(&check))) return 24;
        auto *cv = (VIDEOINFOHEADER *)check->pbFormat;
        if (check->subtype != MEDIASUBTYPE_YUY2 || cv->bmiHeader.biWidth != 3840 || cv->bmiHeader.biHeight != 2160) return 25;
        freeMt(check);
        if (!fullRgb32Mt || FAILED(config->SetFormat(fullRgb32Mt))) return 26;
        // Also verify QueryAccept rejects unsupported MJPEG while accepting 4K YUY2.
        if (pin->QueryAccept(uhdYuy2Mt) != S_OK) return 27;
        uhdYuy2Mt->subtype = MEDIASUBTYPE_MJPG;
        if (pin->QueryAccept(uhdYuy2Mt) == S_OK) return 28;
        freeMt(uhdYuy2Mt);
        freeMt(fullRgb32Mt);

        // Verify NV12 -> RGB32 (bottom-up and top-down) color conversion pixel accuracy.
        uint8_t nv12[4 * 2 * 3 / 2];
        memset(nv12, 235, 4);      // top row white (Y=235)
        memset(nv12 + 4, 16, 4);   // bottom row black (Y=16)
        memset(nv12 + 8, 128, 4);  // neutral chroma
        uint8_t rgb[4 * 2 * 4] = {};
        nv12_scale_t sc{};
        nv12_scale_init(&sc, TARGET_FORMAT_RGB32, 4, 2, 4, 2);
        nv12_do_scale(&sc, rgb, nv12);
        // Bottom-up RGB32: row 0 in memory is bottom (black=0), row 1 is top (white=255).
        if (rgb[0] != 0 || rgb[1] != 0 || rgb[2] != 0 || rgb[3] != 255) return 29;
        if (rgb[16] != 255 || rgb[17] != 255 || rgb[18] != 255 || rgb[19] != 255) return 30;
        nv12_scale_init(&sc, TARGET_FORMAT_RGB32_TOPDOWN, 4, 2, 4, 2);
        nv12_do_scale(&sc, rgb, nv12);
        if (rgb[0] != 255 || rgb[16] != 0) return 31;

        // Verify aspect-preserving pillarbox (portrait 4x8 -> landscape 8x4) produces black sidebars + centered white (ZERO stretching).
        uint8_t port[4 * 8 * 3 / 2];
        memset(port, 235, 32);
        memset(port + 32, 128, 16);
        uint8_t landNv12[8 * 4 * 3 / 2] = {};
        nv12_scale_init(&sc, TARGET_FORMAT_NV12, 8, 4, 4, 8);
        nv12_do_scale(&sc, landNv12, port);
        // fit_w = 2, pad_x = 2 (even-aligned) -> x=0,1 must be black (16), x=2,3 must be white (235), x=4..7 black (16)
        if (landNv12[0] != 16 || landNv12[1] != 16 || landNv12[2] != 235 || landNv12[3] != 235 || landNv12[6] != 16) return 32;
        uint8_t landYuy2[8 * 4 * 2] = {};
        nv12_scale_init(&sc, TARGET_FORMAT_YUY2, 8, 4, 4, 8);
        nv12_do_scale(&sc, landYuy2, port);
        if (landYuy2[0] != 16 || landYuy2[1] != 128 || landYuy2[4] != 235 || landYuy2[6] != 235 || landYuy2[12] != 16) return 33;
        uint8_t landRgb[8 * 4 * 4] = {};
        nv12_scale_init(&sc, TARGET_FORMAT_RGB32_TOPDOWN, 8, 4, 4, 8);
        nv12_do_scale(&sc, landRgb, port);
        if (landRgb[0] != 0 || landRgb[3] != 255 || landRgb[2 * 4] != 255 || landRgb[6 * 4] != 0) return 34;

        config->Release();
        pin->Release();
        pins->Release();
        filter->Release();
        CoUninitialize();
        if (!fullNV12 || !fullYUY2 || !fullI420 || !fullRGB32 || !uhdNV12 || !uhdYUY2 || !uhdI420 || !uhdRGB32) return 16;
        puts("PASS DirectShow class factory: 4K30 + 1080p60 across NV12, YUY2, I420, RGB32 (BI_RGB), SetFormat, QueryAccept, RGB32 conversion, and aspect-preserving pillarbox/letterbox");
        return 0;
    }
    video_queue_t *q = nullptr;
    for (int i = 0; i < 500; i++) {
        if (!q) q = video_queue_open();
        if (q && video_queue_state(q) == SHARED_QUEUE_STATE_READY) break;
        Sleep(10);
    }
    if (!q || video_queue_state(q) != SHARED_QUEUE_STATE_READY) return 20;
    uint32_t w, h;
    uint64_t interval, ts;
    video_queue_get_info(q, &w, &h, &interval);
    std::vector<uint8_t> pixels(size_t(w) * h * 3 / 2);
    nv12_scale_t scale{};
    nv12_scale_init(&scale, TARGET_FORMAT_NV12, w, h, w, h);
    if (!video_queue_read(q, &scale, pixels.data(), &ts)) return 21;
    printf("%u %u %llu", w, h, interval);
    for (size_t i = 0; i < pixels.size() && (pixels.size() <= 65536 || i < 24); i++) printf(" %u", pixels[i]);
    puts("");
    video_queue_close(q);
    return 0;
}
