#pragma once
// GPL-2.0-or-later: links OBS's modified shared-memory queue.
#include <windows.h>
#include <shlobj_core.h>
#include <cstdio>
#include <cstring>
#include <cmath>
#include <cstdint>
#include <vector>
#include <algorithm>
#include <emmintrin.h>
#include "shared-memory-queue.h"

static constexpr uint32_t MAGIC_ADJUST = 0x43505644U; // "DVPC"

struct VideoAdjust {
    int32_t brightness = 0;    // -50..50
    int32_t contrast = 0;      // -50..50
    int32_t gamma = 0;         // -50..50
    int32_t saturation = 0;    // -100..100
    int32_t temperature = 0;   // -50..50
    int32_t tint = 0;          // -50..50
    int32_t sharpness = 0;     // 0..100
    int32_t flipV = 0;         // 0..1
    int32_t zoomMilli = 1000;  // 1000..4000
    int32_t panXMilli = 0;     // -1000..1000
    int32_t panYMilli = 0;     // -1000..1000
};

static bool readAll(void *data, size_t n) {
    auto p = (uint8_t *)data;
    while (n) {
        DWORD got = 0;
        if (!ReadFile(GetStdHandle(STD_INPUT_HANDLE), p, DWORD(n), &got, nullptr) || !got) return false;
        p += got;
        n -= got;
    }
    return true;
}

// Tiling keeps both sides of a 4K transpose in cache.
template<typename Pixel, int Angle>
static void rotate(const uint8_t *input, uint8_t *output, int w, int h, size_t srcStride) {
    auto src = reinterpret_cast<const Pixel *>(input);
    auto dst = reinterpret_cast<Pixel *>(output);
    if constexpr (Angle == 180) {
        if (srcStride == size_t(w)) std::reverse_copy(src, src + size_t(w) * h, dst);
        else for (int y = 0; y < h; ++y) std::reverse_copy(src + size_t(y) * srcStride, src + size_t(y) * srcStride + w, dst + size_t(h - 1 - y) * w);
    } else for (int by = 0; by < h; by += 32) for (int bx = 0; bx < w; bx += 32)
        for (int y = by; y < std::min(by + 32, h); ++y) for (int x = bx; x < std::min(bx + 32, w); ++x) {
            if constexpr (Angle == 90) dst[size_t(x) * h + h - 1 - y] = src[size_t(y) * srcStride + x];
            else dst[size_t(w - 1 - x) * h + y] = src[size_t(y) * srcStride + x];
        }
}

template<typename Pixel>
static void rotatePlane(const uint8_t *src, uint8_t *dst, int w, int h, int angle, size_t srcStride) {
    if (angle == 90) rotate<Pixel, 90>(src, dst, w, h, srcStride);
    else if (angle == 180) rotate<Pixel, 180>(src, dst, w, h, srcStride);
    else rotate<Pixel, 270>(src, dst, w, h, srcStride);
}

template<typename Pixel>
static void mirrorRowsInPlace(uint8_t *buf, int w, int h) {
    auto p = reinterpret_cast<Pixel *>(buf);
    for (int y = 0; y < h; ++y) std::reverse(p + size_t(y) * w, p + size_t(y) * w + w);
}

template<typename Pixel>
static void mirrorRowsCopy(const uint8_t *input, uint8_t *output, int w, int h, size_t srcStride) {
    auto src = reinterpret_cast<const Pixel *>(input);
    auto dst = reinterpret_cast<Pixel *>(output);
    for (int y = 0; y < h; ++y) std::reverse_copy(src + size_t(y) * srcStride, src + size_t(y) * srcStride + w, dst + size_t(y) * w);
}

static void flipVerticalInPlace(uint8_t *buf, size_t rowBytes, int h) {
    for (int y = 0; y < h / 2; ++y) {
        uint8_t *a = buf + size_t(y) * rowBytes;
        uint8_t *b = buf + size_t(h - 1 - y) * rowBytes;
        std::swap_ranges(a, a + rowBytes, b);
    }
}

static void copyStrided(const uint8_t *src, uint8_t *dst, size_t rowBytes, int h, size_t srcStride) {
    if (srcStride == rowBytes) {
        memcpy(dst, src, rowBytes * h);
        return;
    }
    for (int y = 0; y < h; ++y) memcpy(dst + size_t(y) * rowBytes, src + size_t(y) * srcStride, rowBytes);
}

static void interleave(const uint8_t *u, const uint8_t *v, uint8_t *uv, size_t count) {
    size_t i = 0;
    for (; i + 16 <= count; i += 16) {
        auto a = _mm_loadu_si128(reinterpret_cast<const __m128i *>(u + i));
        auto b = _mm_loadu_si128(reinterpret_cast<const __m128i *>(v + i));
        _mm_storeu_si128(reinterpret_cast<__m128i *>(uv + i * 2), _mm_unpacklo_epi8(a, b));
        _mm_storeu_si128(reinterpret_cast<__m128i *>(uv + i * 2 + 16), _mm_unpackhi_epi8(a, b));
    }
    for (; i < count; ++i) {
        uv[i * 2] = u[i];
        uv[i * 2 + 1] = v[i];
    }
}

static void persistVirtualCamResolution(uint32_t w, uint32_t h, uint64_t interval) {
    wchar_t dir[MAX_PATH];
    if (FAILED(SHGetFolderPathW(nullptr, CSIDL_APPDATA, nullptr, SHGFP_TYPE_CURRENT, dir))) return;
    wchar_t target[MAX_PATH], tmp[MAX_PATH];
    if (swprintf_s(target, L"%s\\droidvideo-virtualcam.txt", dir) <= 0) return;
    if (swprintf_s(tmp, L"%s\\droidvideo-virtualcam.txt.tmp", dir) <= 0) return;
    char text[96];
    int n = sprintf_s(text, "%ux%ux%llu", w, h, static_cast<unsigned long long>(interval));
    if (n <= 0) return;
    HANDLE f = CreateFileW(tmp, GENERIC_WRITE, 0, nullptr, CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (f == INVALID_HANDLE_VALUE) return;
    DWORD written = 0;
    BOOL ok = WriteFile(f, text, DWORD(n), &written, nullptr) && written == DWORD(n);
    CloseHandle(f);
    if (ok) MoveFileExW(tmp, target, MOVEFILE_REPLACE_EXISTING);
    else DeleteFileW(tmp);
}

static void zoomPanNV12(const uint8_t *srcY, const uint8_t *srcUV, uint8_t *dstY, uint8_t *dstUV,
                        int w, int h, int zoomMilli, int panXMilli, int panYMilli) {
    int cropW = std::max(4, int((int64_t(w) * 1000 / zoomMilli) & ~1));
    int cropH = std::max(4, int((int64_t(h) * 1000 / zoomMilli) & ~1));
    if (cropW > w) cropW = w;
    if (cropH > h) cropH = h;
    const int maxOffX = w - cropW;
    const int maxOffY = h - cropH;
    const int offX = std::clamp(int((int64_t(panXMilli + 1000) * maxOffX) / 2000), 0, maxOffX);
    const int offY = std::clamp(int((int64_t(panYMilli + 1000) * maxOffY) / 2000), 0, maxOffY);

    // Bilinear Y plane (16.16 fixed-point coordinates)
    const uint64_t stepX = (w > 1) ? (uint64_t(cropW - 1) << 16) / uint64_t(w - 1) : 0;
    const uint64_t stepY = (h > 1) ? (uint64_t(cropH - 1) << 16) / uint64_t(h - 1) : 0;
    const uint64_t baseX = uint64_t(offX) << 16;
    const uint64_t baseY = uint64_t(offY) << 16;

    for (int y = 0; y < h; ++y) {
        const uint64_t sy = baseY + uint64_t(y) * stepY;
        const int y0 = int(sy >> 16);
        const int y1 = std::min(y0 + 1, h - 1);
        const int fy = int((sy >> 8) & 255);
        const int iy = 256 - fy;
        const uint8_t *row0 = srcY + size_t(y0) * w;
        const uint8_t *row1 = srcY + size_t(y1) * w;
        uint8_t *out = dstY + size_t(y) * w;
        uint64_t sx = baseX;
        for (int x = 0; x < w; ++x, sx += stepX) {
            const int x0 = int(sx >> 16);
            const int x1 = std::min(x0 + 1, w - 1);
            const int fx = int((sx >> 8) & 255);
            const int ix = 256 - fx;
            const int top = row0[x0] * ix + row0[x1] * fx;
            const int bot = row1[x0] * ix + row1[x1] * fx;
            out[x] = uint8_t((top * iy + bot * fy + 32768) >> 16);
        }
    }

    // Bilinear interleaved UV plane
    const int cw = w / 2, ch = h / 2;
    const int cropCW = std::max(2, cropW / 2);
    const int cropCH = std::max(2, cropH / 2);
    const int offCX = offX / 2;
    const int offCY = offY / 2;
    const uint64_t stepCX = (cw > 1) ? (uint64_t(cropCW - 1) << 16) / uint64_t(cw - 1) : 0;
    const uint64_t stepCY = (ch > 1) ? (uint64_t(cropCH - 1) << 16) / uint64_t(ch - 1) : 0;
    const uint64_t baseCX = uint64_t(offCX) << 16;
    const uint64_t baseCY = uint64_t(offCY) << 16;

    for (int y = 0; y < ch; ++y) {
        const uint64_t sy = baseCY + uint64_t(y) * stepCY;
        const int y0 = int(sy >> 16);
        const int y1 = std::min(y0 + 1, ch - 1);
        const int fy = int((sy >> 8) & 255);
        const int iy = 256 - fy;
        const uint8_t *row0 = srcUV + size_t(y0) * w;
        const uint8_t *row1 = srcUV + size_t(y1) * w;
        uint8_t *out = dstUV + size_t(y) * w;
        uint64_t sx = baseCX;
        for (int x = 0; x < cw; ++x, sx += stepCX) {
            const int x0 = int(sx >> 16) * 2;
            const int x1 = std::min(int(sx >> 16) + 1, cw - 1) * 2;
            const int fx = int((sx >> 8) & 255);
            const int ix = 256 - fx;
            const int uTop = row0[x0] * ix + row0[x1] * fx;
            const int uBot = row1[x0] * ix + row1[x1] * fx;
            const int vTop = row0[x0 + 1] * ix + row0[x1 + 1] * fx;
            const int vBot = row1[x0 + 1] * ix + row1[x1 + 1] * fx;
            out[x * 2] = uint8_t((uTop * iy + uBot * fy + 32768) >> 16);
            out[x * 2 + 1] = uint8_t((vTop * iy + vBot * fy + 32768) >> 16);
        }
    }
}

static void sharpenLuma(const uint8_t *src, uint8_t *dst, int w, int h, int amount) {
    if (w < 3 || h < 3) {
        memcpy(dst, src, size_t(w) * h);
        return;
    }
    const int strength = amount * 2; // 0..200
    memcpy(dst, src, size_t(w));
    memcpy(dst + size_t(h - 1) * w, src + size_t(h - 1) * w, size_t(w));
    for (int y = 1; y < h - 1; ++y) {
        const uint8_t *prev = src + size_t(y - 1) * w;
        const uint8_t *cur = src + size_t(y) * w;
        const uint8_t *next = src + size_t(y + 1) * w;
        uint8_t *out = dst + size_t(y) * w;
        out[0] = cur[0];
        out[w - 1] = cur[w - 1];
        for (int x = 1; x < w - 1; ++x) {
            const int c = cur[x];
            const int lap = (c << 2) - cur[x - 1] - cur[x + 1] - prev[x] - next[x];
            const int val = c + ((lap * strength) >> 8);
            out[x] = uint8_t(val < 16 ? 16 : (val > 235 ? 235 : val));
        }
    }
}

class FrameOutput {
    video_queue_t *queue = nullptr;
    uint32_t ow = 0, oh = 0, rate = 0;
    std::vector<uint8_t> rotated, zoomed, sharpened;
    VideoAdjust adj{};
    bool hasYGrading = false, hasUVGrading = false;
    uint8_t yLut[256]{}, uLut[256]{}, vLut[256]{};
    LARGE_INTEGER frequency{};

    void rebuildLuts() {
        hasYGrading = (adj.brightness != 0 || adj.contrast != 0 || adj.gamma != 0);
        hasUVGrading = (adj.saturation != 0 || adj.temperature != 0 || adj.tint != 0);
        if (hasYGrading) {
            const double gExp = std::pow(2.0, -adj.gamma / 50.0);
            const double cFactor = (100.0 + adj.contrast) / 100.0;
            const double bOffset = adj.brightness / 125.0;
            for (int i = 0; i < 256; ++i) {
                double n = std::clamp((i - 16.0) / 219.0, 0.0, 1.0);
                if (adj.gamma != 0) n = std::pow(n, gExp);
                n = (n - 0.5) * cFactor + 0.5 + bOffset;
                int v = int(std::lround(16.0 + std::clamp(n, 0.0, 1.0) * 219.0));
                yLut[i] = uint8_t(std::clamp(v, 16, 235));
            }
        }
        if (hasUVGrading) {
            const double sat = (100.0 + adj.saturation) / 100.0;
            const double tempShift = adj.temperature * 0.48;
            const double tintShift = adj.tint * 0.42;
            for (int i = 0; i < 256; ++i) {
                const double d = (i - 128.0) * sat;
                int u = int(std::lround(128.0 + d - tempShift + tintShift));
                int v = int(std::lround(128.0 + d + tempShift + tintShift));
                uLut[i] = uint8_t(std::clamp(u, 16, 240));
                vLut[i] = uint8_t(std::clamp(v, 16, 240));
            }
        }
    }

public:
    FrameOutput() { QueryPerformanceFrequency(&frequency); }
    ~FrameOutput() { if (queue) video_queue_close(queue); }

    void setAdjust(const VideoAdjust &next) {
        adj.brightness = std::clamp(next.brightness, -50, 50);
        adj.contrast = std::clamp(next.contrast, -50, 50);
        adj.gamma = std::clamp(next.gamma, -50, 50);
        adj.saturation = std::clamp(next.saturation, -100, 100);
        adj.temperature = std::clamp(next.temperature, -50, 50);
        adj.tint = std::clamp(next.tint, -50, 50);
        adj.sharpness = std::clamp(next.sharpness, 0, 100);
        adj.flipV = next.flipV ? 1 : 0;
        adj.zoomMilli = std::clamp(next.zoomMilli, 1000, 4000);
        adj.panXMilli = std::clamp(next.panXMilli, -1000, 1000);
        adj.panYMilli = std::clamp(next.panYMilli, -1000, 1000);
        rebuildLuts();
    }

    bool write(uint8_t *y, uint8_t *uv, uint32_t w, uint32_t h, uint32_t fps, uint32_t angle, uint32_t stride = 0, bool mirror = false) {
        if (!stride) stride = w;
        const size_t ySize = size_t(w) * h;
        const uint32_t outW = angle % 180 ? h : w, outH = angle % 180 ? w : h;
        const bool needProcess = hasYGrading || hasUVGrading || adj.sharpness > 0 || adj.flipV != 0 || adj.zoomMilli > 1000;
        uint32_t outStride = stride;

        if (angle) {
            rotated.resize(ySize * 3 / 2);
            rotatePlane<uint8_t>(y, rotated.data(), int(w), int(h), int(angle), stride);
            rotatePlane<uint16_t>(uv, rotated.data() + ySize, int(w / 2), int(h / 2), int(angle), stride / 2);
            if (mirror) {
                mirrorRowsInPlace<uint8_t>(rotated.data(), int(outW), int(outH));
                mirrorRowsInPlace<uint16_t>(rotated.data() + ySize, int(outW / 2), int(outH / 2));
            }
            y = rotated.data();
            uv = y + ySize;
            outStride = outW;
        } else if (mirror) {
            rotated.resize(ySize * 3 / 2);
            mirrorRowsCopy<uint8_t>(y, rotated.data(), int(w), int(h), stride);
            mirrorRowsCopy<uint16_t>(uv, rotated.data() + ySize, int(w / 2), int(h / 2), stride / 2);
            y = rotated.data();
            uv = y + ySize;
            outStride = outW;
        } else if (needProcess) {
            rotated.resize(ySize * 3 / 2);
            copyStrided(y, rotated.data(), outW, int(outH), stride);
            copyStrided(uv, rotated.data() + ySize, outW, int(outH / 2), stride);
            y = rotated.data();
            uv = y + ySize;
            outStride = outW;
        }

        if (adj.flipV) {
            flipVerticalInPlace(y, outW, int(outH));
            flipVerticalInPlace(uv, outW, int(outH / 2));
        }
        if (adj.zoomMilli > 1000) {
            zoomed.resize(ySize * 3 / 2);
            zoomPanNV12(y, uv, zoomed.data(), zoomed.data() + ySize, int(outW), int(outH), adj.zoomMilli, adj.panXMilli, adj.panYMilli);
            y = zoomed.data();
            uv = y + ySize;
        }
        if (hasYGrading) {
            for (size_t i = 0; i < ySize; ++i) y[i] = yLut[y[i]];
        }
        if (hasUVGrading) {
            const size_t uvSize = ySize / 2;
            for (size_t i = 0; i < uvSize; i += 2) {
                uv[i] = uLut[uv[i]];
                uv[i + 1] = vLut[uv[i + 1]];
            }
        }
        if (adj.sharpness > 0) {
            sharpened.resize(ySize);
            sharpenLuma(y, sharpened.data(), int(outW), int(outH), adj.sharpness);
            y = sharpened.data();
        }

        if (queue && (ow != outW || oh != outH || rate != fps)) {
            video_queue_close(queue);
            queue = nullptr;
        }
        if (!queue) {
            const uint64_t interval = 10000000ULL / fps;
            queue = video_queue_create(outW, outH, interval);
            ow = outW;
            oh = outH;
            rate = fps;
            if (queue) persistVirtualCamResolution(std::max(outW, outH), std::min(outW, outH), interval);
        }
        if (!queue) return false;
        uint8_t *planes[2] = {y, uv};
        uint32_t strides[2] = {outStride, outStride};
        LARGE_INTEGER now;
        QueryPerformanceCounter(&now);
        video_queue_write(queue, planes, strides, uint64_t(now.QuadPart * 10000000.0 / frequency.QuadPart));
        return true;
    }
};
