#include <string.h>
#include "tiny-nv12-scale.h"

void nv12_scale_init(nv12_scale_t *s, enum target_format format, int dst_cx, int dst_cy, int src_cx, int src_cy)
{
	s->format = format;

	s->src_cx = src_cx;
	s->src_cy = src_cy;

	s->dst_cx = dst_cx;
	s->dst_cy = dst_cy;
}

static inline uint8_t clamp_u8(int v)
{
	return (uint8_t)(v < 0 ? 0 : (v > 255 ? 255 : v));
}

/* Compute centered aspect-preserving fit rectangle (even dimensions and offsets for 4:2:0 / YUY2). */
static void compute_fit(int src_cx, int src_cy, int dst_cx, int dst_cy,
			int *fit_w, int *fit_h, int *pad_x, int *pad_y)
{
	const int64_t lhs = (int64_t)src_cx * dst_cy;
	const int64_t rhs = (int64_t)dst_cx * src_cy;
	if (lhs == rhs) {
		*fit_w = dst_cx;
		*fit_h = dst_cy;
		*pad_x = 0;
		*pad_y = 0;
		return;
	}

	int fw, fh;
	if (lhs > rhs) {
		/* Source is wider than destination -> letterbox (top/bottom black bars). */
		fw = dst_cx;
		fh = (int)(((int64_t)dst_cx * src_cy / src_cx) & ~1LL);
		if (fh < 2)
			fh = 2;
		if (fh > dst_cy)
			fh = dst_cy;
	} else {
		/* Source is taller than destination -> pillarbox (left/right black bars). */
		fh = dst_cy;
		fw = (int)(((int64_t)dst_cy * src_cx / src_cy) & ~1LL);
		if (fw < 2)
			fw = 2;
		if (fw > dst_cx)
			fw = dst_cx;
	}

	*fit_w = fw;
	*fit_h = fh;
	*pad_x = ((dst_cx - fw) / 2) & ~1;
	*pad_y = ((dst_cy - fh) / 2) & ~1;
}

static void nv12_scale_nearest(nv12_scale_t *s, uint8_t *dst_start, const uint8_t *src)
{
	const int src_cx = s->src_cx;
	const int src_cy = s->src_cy;
	const int dst_cx = s->dst_cx;
	const int dst_cy = s->dst_cy;
	int fit_w, fit_h, pad_x, pad_y;
	compute_fit(src_cx, src_cy, dst_cx, dst_cy, &fit_w, &fit_h, &pad_x, &pad_y);

	const size_t dst_y_size = (size_t)dst_cx * dst_cy;
	uint8_t *dst_uv = dst_start + dst_y_size;
	if (fit_w != dst_cx || fit_h != dst_cy) {
		memset(dst_start, 16, dst_y_size);
		memset(dst_uv, 128, dst_y_size / 2);
	}

	/* lum */
	for (int y = 0; y < fit_h; y++) {
		const size_t src_line = (size_t)((int64_t)y * src_cy / fit_h) * src_cx;
		uint8_t *dst = dst_start + (size_t)(pad_y + y) * dst_cx + pad_x;
		for (int x = 0; x < fit_w; x++) {
			const int src_x = (int)((int64_t)x * src_cx / fit_w);
			dst[x] = src[src_line + src_x];
		}
	}

	const uint8_t *src_uv = src + (size_t)src_cx * src_cy;
	const int fit_w_d2 = fit_w / 2;
	const int fit_h_d2 = fit_h / 2;
	const int pad_y_d2 = pad_y / 2;

	/* uv */
	for (int y = 0; y < fit_h_d2; y++) {
		const size_t src_line = (size_t)((int64_t)y * (src_cy / 2) / fit_h_d2) * src_cx;
		uint8_t *dst = dst_uv + (size_t)(pad_y_d2 + y) * dst_cx + pad_x;
		for (int x = 0; x < fit_w_d2; x++) {
			const int src_x = (int)((int64_t)x * (src_cx / 2) / fit_w_d2) * 2;
			dst[x * 2] = src_uv[src_line + src_x];
			dst[x * 2 + 1] = src_uv[src_line + src_x + 1];
		}
	}
}

static void nv12_scale_nearest_to_i420(nv12_scale_t *s, uint8_t *dst_start, const uint8_t *src)
{
	const int src_cx = s->src_cx;
	const int src_cy = s->src_cy;
	const int dst_cx = s->dst_cx;
	const int dst_cy = s->dst_cy;
	int fit_w, fit_h, pad_x, pad_y;
	compute_fit(src_cx, src_cy, dst_cx, dst_cy, &fit_w, &fit_h, &pad_x, &pad_y);

	const size_t dst_y_size = (size_t)dst_cx * dst_cy;
	const size_t dst_u_size = dst_y_size / 4;
	uint8_t *dst_u = dst_start + dst_y_size;
	uint8_t *dst_v = dst_u + dst_u_size;
	if (fit_w != dst_cx || fit_h != dst_cy) {
		memset(dst_start, 16, dst_y_size);
		memset(dst_u, 128, dst_u_size * 2);
	}

	/* lum */
	for (int y = 0; y < fit_h; y++) {
		const size_t src_line = (size_t)((int64_t)y * src_cy / fit_h) * src_cx;
		uint8_t *dst = dst_start + (size_t)(pad_y + y) * dst_cx + pad_x;
		for (int x = 0; x < fit_w; x++) {
			const int src_x = (int)((int64_t)x * src_cx / fit_w);
			dst[x] = src[src_line + src_x];
		}
	}

	const uint8_t *src_uv = src + (size_t)src_cx * src_cy;
	const int dst_cx_d2 = dst_cx / 2;
	const int fit_w_d2 = fit_w / 2;
	const int fit_h_d2 = fit_h / 2;
	const int pad_x_d2 = pad_x / 2;
	const int pad_y_d2 = pad_y / 2;

	/* uv */
	for (int y = 0; y < fit_h_d2; y++) {
		const size_t src_line = (size_t)((int64_t)y * (src_cy / 2) / fit_h_d2) * src_cx;
		uint8_t *du = dst_u + (size_t)(pad_y_d2 + y) * dst_cx_d2 + pad_x_d2;
		uint8_t *dv = dst_v + (size_t)(pad_y_d2 + y) * dst_cx_d2 + pad_x_d2;
		for (int x = 0; x < fit_w_d2; x++) {
			const int src_x = (int)((int64_t)x * (src_cx / 2) / fit_w_d2) * 2;
			du[x] = src_uv[src_line + src_x];
			dv[x] = src_uv[src_line + src_x + 1];
		}
	}
}

static void nv12_convert_to_i420(nv12_scale_t *s, uint8_t *dst_start, const uint8_t *src_start)
{
	const size_t size = (size_t)s->src_cx * s->src_cy;
	const size_t size_d4 = size / 4;

	memcpy(dst_start, src_start, size);

	uint8_t *dst1 = dst_start + size;
	uint8_t *dst2 = dst1 + size_d4;
	uint8_t *dst_end = dst2 + size_d4;
	const uint8_t *src = src_start + size;

	while (dst2 < dst_end) {
		*(dst1++) = *(src++);
		*(dst2++) = *(src++);
	}
}

static void nv12_scale_nearest_to_yuy2(nv12_scale_t *s, uint8_t *dst_start, const uint8_t *src)
{
	const int src_cx = s->src_cx;
	const int src_cy = s->src_cy;
	const int dst_cx = s->dst_cx;
	const int dst_cy = s->dst_cy;
	int fit_w, fit_h, pad_x, pad_y;
	compute_fit(src_cx, src_cy, dst_cx, dst_cy, &fit_w, &fit_h, &pad_x, &pad_y);

	if (fit_w != dst_cx || fit_h != dst_cy) {
		uint32_t *dst32 = (uint32_t *)dst_start;
		const size_t pairs = (size_t)dst_cx * dst_cy / 2;
		for (size_t i = 0; i < pairs; i++)
			dst32[i] = 0x80108010U; /* BT.709 black: Y0=16, U=128, Y1=16, V=128 */
	}

	const uint8_t *src_uv = src + (size_t)src_cx * src_cy;
	for (int y = 0; y < fit_h; y++) {
		const int src_y = (int)((int64_t)y * src_cy / fit_h);
		const uint8_t *y_row = src + (size_t)src_y * src_cx;
		const uint8_t *uv_row = src_uv + (size_t)(src_y >> 1) * src_cx;
		uint8_t *dst = dst_start + (size_t)(pad_y + y) * dst_cx * 2 + (size_t)pad_x * 2;
		for (int x = 0; x < fit_w; x += 2) {
			const int sx0 = (int)((int64_t)x * src_cx / fit_w);
			const int sx1 = (int)((int64_t)(x + 1) * src_cx / fit_w);
			const int uv_x = sx0 & ~1;
			dst[0] = y_row[sx0];
			dst[1] = uv_row[uv_x];
			dst[2] = y_row[sx1];
			dst[3] = uv_row[uv_x + 1];
			dst += 4;
		}
	}
}

static void nv12_convert_to_yuy2(nv12_scale_t *s, uint8_t *dst_start, const uint8_t *src_start)
{
	const size_t size = (size_t)s->src_cx * s->src_cy;
	const size_t size_dst_line = (size_t)s->src_cx * 2;

	const uint8_t *src_y = src_start;
	const uint8_t *src_uv = src_y + size;
	uint8_t *dst = dst_start;
	uint8_t *dst_end = dst + size * 2;

	while (dst < dst_end) {
		uint8_t *dst_line_end = dst + size_dst_line;
		const uint8_t *src_uv_start = src_uv;
		while (dst < dst_line_end) {
			*(dst++) = *(src_y++);
			*(dst++) = *(src_uv++);
			*(dst++) = *(src_y++);
			*(dst++) = *(src_uv++);
		}

		dst_line_end = dst + size_dst_line;
		src_uv = src_uv_start;
		while (dst < dst_line_end) {
			*(dst++) = *(src_y++);
			*(dst++) = *(src_uv++);
			*(dst++) = *(src_y++);
			*(dst++) = *(src_uv++);
		}
	}
}

static void nv12_scale_to_rgb32(nv12_scale_t *s, uint8_t *dst_start, const uint8_t *src, bool top_down)
{
	const int src_cx = s->src_cx;
	const int src_cy = s->src_cy;
	const int dst_cx = s->dst_cx;
	const int dst_cy = s->dst_cy;
	int fit_w, fit_h, pad_x, pad_y;
	compute_fit(src_cx, src_cy, dst_cx, dst_cy, &fit_w, &fit_h, &pad_x, &pad_y);

	if (fit_w != dst_cx || fit_h != dst_cy) {
		uint32_t *dst32 = (uint32_t *)dst_start;
		const size_t pixels = (size_t)dst_cx * dst_cy;
		for (size_t i = 0; i < pixels; i++)
			dst32[i] = 0xFF000000U; /* Opaque black BGRA */
	}

	const uint8_t *src_uv = src + (size_t)src_cx * src_cy;

	for (int y = 0; y < fit_h; y++) {
		const int src_y = (int)((int64_t)y * src_cy / fit_h);
		const uint8_t *y_row = src + (size_t)src_y * src_cx;
		const uint8_t *uv_row = src_uv + (size_t)(src_y >> 1) * src_cx;
		const int dst_y = pad_y + y;
		const int out_y = top_down ? dst_y : (dst_cy - 1 - dst_y);
		uint8_t *dst = dst_start + (size_t)out_y * dst_cx * 4 + (size_t)pad_x * 4;

		for (int x = 0; x < fit_w; x++) {
			const int src_x = (int)((int64_t)x * src_cx / fit_w);
			const int uv_x = (src_x & ~1);
			int c = (int)y_row[src_x] - 16;
			if (c < 0)
				c = 0;
			const int d = (int)uv_row[uv_x] - 128;
			const int e = (int)uv_row[uv_x + 1] - 128;
			const int y1192 = 1192 * c + 512;
			dst[0] = clamp_u8((y1192 + 2163 * d) >> 10);
			dst[1] = clamp_u8((y1192 - 218 * d - 546 * e) >> 10);
			dst[2] = clamp_u8((y1192 + 1836 * e) >> 10);
			dst[3] = 255;
			dst += 4;
		}
	}
}

void nv12_do_scale(nv12_scale_t *s, uint8_t *dst, const uint8_t *src)
{
	if (s->format == TARGET_FORMAT_RGB32 || s->format == TARGET_FORMAT_RGB32_TOPDOWN) {
		nv12_scale_to_rgb32(s, dst, src, s->format == TARGET_FORMAT_RGB32_TOPDOWN);
		return;
	}
	if (s->src_cx == s->dst_cx && s->src_cy == s->dst_cy) {
		if (s->format == TARGET_FORMAT_I420)
			nv12_convert_to_i420(s, dst, src);
		else if (s->format == TARGET_FORMAT_YUY2)
			nv12_convert_to_yuy2(s, dst, src);
		else
			memcpy(dst, src, (size_t)s->src_cx * s->src_cy * 3 / 2);
	} else {
		if (s->format == TARGET_FORMAT_I420)
			nv12_scale_nearest_to_i420(s, dst, src);
		else if (s->format == TARGET_FORMAT_YUY2)
			nv12_scale_nearest_to_yuy2(s, dst, src);
		else
			nv12_scale_nearest(s, dst, src);
	}
}
