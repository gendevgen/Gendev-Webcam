// Gendev Webcam — Zoom/Meet/Discord/OBS Compatible DirectShow Virtual Camera (Win10 & Win11)
//
// Exposes 4 independent system video capture devices (CLSIDs reserved for slots 1..8):
//   "Gendev Webcam 1"  {7D4B63A1-9E20-4C8B-B110-474710000001}
//   "Gendev Webcam 2"  {7D4B63A1-9E20-4C8B-B110-474710000002}
//   "Gendev Webcam 3"  {7D4B63A1-9E20-4C8B-B110-474710000003}
//   "Gendev Webcam 4"  {7D4B63A1-9E20-4C8B-B110-474710000004}
//
// Fixes for Zoom ("Cannot start video"), Google Meet, Teams, Discord, and OBS:
//   - Advertises YUY2, NV12, RGB24, and RGB32 (640x480, 1280x720, 1920x1080 @ 30 FPS)
//   - Iterates all supported formats in IPin::Connect() until ReceiveConnection() succeeds
//   - Implements IAMFilterMiscFlags (AM_FILTER_MISC_FLAGS_IS_SOURCE) on the filter
//   - Implements IAMPushSource on the capture pin and returns VFW_S_CANT_CUE while paused
//   - Supports BOTH bottom-up (biHeight > 0) and top-down (biHeight < 0) RGB formats
//   - Writes unique DevicePath per slot via IPropertyBag (required by Zoom/Chromium WebRTC)
//   - Commits allocator synchronously on Pause/Run and decommits on Stop
//   - Logs lifecycle diagnostics to %TEMP%\gendev_vcam.log

#ifdef _WIN32

#include <windows.h>
#include <objbase.h>
#include <olectl.h>
#include <dshow.h>
#include <dvdmedia.h>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>
#include <atomic>
#include <thread>
#include <mutex>
#include <algorithm>
#include <climits>
#include <cstdarg>
#include <cstdlib>
#include <cwchar>

#pragma comment(lib, "strmiids.lib")
#pragma comment(lib, "ole32.lib")
#pragma comment(lib, "oleaut32.lib")
#pragma comment(lib, "uuid.lib")
#pragma comment(lib, "advapi32.lib")

// Define FOURCC values explicitly for MinGW/MSVC portability
#ifndef MAKEFOURCC
#define MAKEFOURCC(ch0, ch1, ch2, ch3) \
    ((DWORD)(BYTE)(ch0) | ((DWORD)(BYTE)(ch1) << 8) | \
     ((DWORD)(BYTE)(ch2) << 16) | ((DWORD)(BYTE)(ch3) << 24))
#endif

// Standard MEDIASUBTYPE_NV12 GUID (avoids initguid.h LNK2005 conflicts with strmiids.lib)
static const GUID GENDEV_MEDIASUBTYPE_NV12 = {
    0x3231564E, 0x0000, 0x0010, { 0x80, 0x00, 0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71 }
};

namespace {

constexpr int kSlotCount = 4;
constexpr uint32_t kMaxWidth = 1920;
constexpr uint32_t kMaxHeight = 1080;
constexpr size_t kHeaderSize = 32;
constexpr size_t kMaxPixelBytes = static_cast<size_t>(kMaxWidth) * kMaxHeight * 4;
constexpr size_t kSharedMapSize = kHeaderSize + kMaxPixelBytes;

#pragma pack(push, 1)
struct SharedPixelHeader {
    uint64_t sequence;
    int64_t  timestampUs;
    uint32_t width;
    uint32_t height;
    uint32_t stride;
    uint32_t active;
};
#pragma pack(pop)
static_assert(sizeof(SharedPixelHeader) == kHeaderSize, "SharedPixelHeader must be 32 bytes");

enum class PixFmt {
    YUY2,
    NV12,
    RGB24,
    RGB32,
};

struct FormatSpec {
    uint32_t width;
    uint32_t height;
    uint32_t fps;
    PixFmt   fmt;
};

// Ordered by Zoom / Meet / Discord / OBS preference (YUY2 first, then NV12, RGB24, RGB32)
const FormatSpec kSupportedFormats[] = {
    { 1280, 720,  30, PixFmt::YUY2  },
    { 640,  480,  30, PixFmt::YUY2  },
    { 1920, 1080, 30, PixFmt::YUY2  },
    { 1280, 720,  30, PixFmt::NV12  },
    { 640,  480,  30, PixFmt::NV12  },
    { 1920, 1080, 30, PixFmt::NV12  },
    { 1280, 720,  30, PixFmt::RGB24 },
    { 640,  480,  30, PixFmt::RGB24 },
    { 1920, 1080, 30, PixFmt::RGB24 },
    { 1280, 720,  30, PixFmt::RGB32 },
    { 640,  480,  30, PixFmt::RGB32 },
};
constexpr int kFormatCount = static_cast<int>(sizeof(kSupportedFormats) / sizeof(kSupportedFormats[0]));

const CLSID kSlotClsids[8] = {
    { 0x7D4B63A1, 0x9E20, 0x4C8B, { 0xB1, 0x10, 0x47, 0x47, 0x10, 0x00, 0x00, 0x01 } },
    { 0x7D4B63A1, 0x9E20, 0x4C8B, { 0xB1, 0x10, 0x47, 0x47, 0x10, 0x00, 0x00, 0x02 } },
    { 0x7D4B63A1, 0x9E20, 0x4C8B, { 0xB1, 0x10, 0x47, 0x47, 0x10, 0x00, 0x00, 0x03 } },
    { 0x7D4B63A1, 0x9E20, 0x4C8B, { 0xB1, 0x10, 0x47, 0x47, 0x10, 0x00, 0x00, 0x04 } },
    { 0x7D4B63A1, 0x9E20, 0x4C8B, { 0xB1, 0x10, 0x47, 0x47, 0x10, 0x00, 0x00, 0x05 } },
    { 0x7D4B63A1, 0x9E20, 0x4C8B, { 0xB1, 0x10, 0x47, 0x47, 0x10, 0x00, 0x00, 0x06 } },
    { 0x7D4B63A1, 0x9E20, 0x4C8B, { 0xB1, 0x10, 0x47, 0x47, 0x10, 0x00, 0x00, 0x07 } },
    { 0x7D4B63A1, 0x9E20, 0x4C8B, { 0xB1, 0x10, 0x47, 0x47, 0x10, 0x00, 0x00, 0x08 } },
};

HINSTANCE g_hInstance = nullptr;
std::atomic<long> g_dllRefCount{0};
std::mutex g_logMutex;

void VCamLog(const char* fmt, ...) {
    std::lock_guard<std::mutex> lock(g_logMutex);
    wchar_t tempDir[MAX_PATH]{};
    if (!GetTempPathW(MAX_PATH, tempDir)) return;
    std::wstring logPath = std::wstring(tempDir) + L"gendev_vcam.log";
    FILE* f = _wfopen(logPath.c_str(), L"a");
    if (!f) return;
    SYSTEMTIME st{};
    GetLocalTime(&st);
    fprintf(f, "[%02d:%02d:%02d.%03d][PID %lu] ",
            st.wHour, st.wMinute, st.wSecond, st.wMilliseconds, GetCurrentProcessId());
    va_list args;
    va_start(args, fmt);
    vfprintf(f, fmt, args);
    va_end(args);
    fprintf(f, "\n");
    fclose(f);
}

std::wstring SlotName(int slot) {
    return L"Gendev Webcam " + std::to_wstring(slot);
}

std::wstring GuidToWString(const GUID& g) {
    wchar_t buf[64]{};
    StringFromGUID2(g, buf, 64);
    return buf;
}

std::wstring GetHostProcessExe() {
    wchar_t exePath[MAX_PATH]{};
    if (!GetModuleFileNameW(nullptr, exePath, MAX_PATH)) return L"<unknown>";
    const wchar_t* slash = wcsrchr(exePath, L'\\');
    return slash ? std::wstring(slash + 1) : std::wstring(exePath);
}

bool RecordSeenGuid(GUID* list, int& count, int maxCount, const GUID& g) {
    for (int i = 0; i < count; ++i) {
        if (list[i] == g) return false;
    }
    if (count < maxCount) {
        list[count++] = g;
        return true;
    }
    return false;
}

const char* PixFmtName(PixFmt fmt) {
    switch (fmt) {
        case PixFmt::YUY2:  return "YUY2";
        case PixFmt::NV12:  return "NV12";
        case PixFmt::RGB24: return "RGB24";
        case PixFmt::RGB32: return "RGB32";
    }
    return "UNKNOWN";
}

DWORD CalcSampleSize(uint32_t w, uint32_t h, PixFmt fmt) {
    switch (fmt) {
        case PixFmt::YUY2:  return w * h * 2;
        case PixFmt::NV12:  return (w * h * 3) / 2;
        case PixFmt::RGB24: return ((w * 3 + 3) & ~3u) * h;
        case PixFmt::RGB32: return w * h * 4;
    }
    return w * h * 4;
}

void FreeMediaTypeContents(AM_MEDIA_TYPE& mt) {
    if (mt.cbFormat != 0 && mt.pbFormat) {
        CoTaskMemFree(mt.pbFormat);
        mt.cbFormat = 0;
        mt.pbFormat = nullptr;
    }
    if (mt.pUnk) {
        mt.pUnk->Release();
        mt.pUnk = nullptr;
    }
}

void DeleteMediaTypeHeap(AM_MEDIA_TYPE* pmt) {
    if (pmt) {
        FreeMediaTypeContents(*pmt);
        CoTaskMemFree(pmt);
    }
}

HRESULT CopyMediaTypeData(AM_MEDIA_TYPE* dst, const AM_MEDIA_TYPE* src) {
    if (!dst || !src) return E_POINTER;
    *dst = *src;
    if (src->cbFormat > 0 && src->pbFormat) {
        dst->pbFormat = reinterpret_cast<BYTE*>(CoTaskMemAlloc(src->cbFormat));
        if (!dst->pbFormat) {
            dst->cbFormat = 0;
            return E_OUTOFMEMORY;
        }
        std::memcpy(dst->pbFormat, src->pbFormat, src->cbFormat);
    } else {
        dst->cbFormat = 0;
        dst->pbFormat = nullptr;
    }
    if (dst->pUnk) dst->pUnk->AddRef();
    return S_OK;
}

bool ParseSubtype(const GUID& subtype, PixFmt& outFmt) {
    if (subtype == MEDIASUBTYPE_YUY2)  { outFmt = PixFmt::YUY2;  return true; }
    if (subtype == GENDEV_MEDIASUBTYPE_NV12) { outFmt = PixFmt::NV12; return true; }
    if (subtype == MEDIASUBTYPE_RGB24) { outFmt = PixFmt::RGB24; return true; }
    if (subtype == MEDIASUBTYPE_RGB32) { outFmt = PixFmt::RGB32; return true; }
    return false;
}

AM_MEDIA_TYPE* CreateMediaType(const FormatSpec& spec) {
    auto* pmt = reinterpret_cast<AM_MEDIA_TYPE*>(CoTaskMemAlloc(sizeof(AM_MEDIA_TYPE)));
    if (!pmt) return nullptr;
    std::memset(pmt, 0, sizeof(AM_MEDIA_TYPE));

    auto* pvi = reinterpret_cast<VIDEOINFOHEADER*>(CoTaskMemAlloc(sizeof(VIDEOINFOHEADER)));
    if (!pvi) {
        CoTaskMemFree(pmt);
        return nullptr;
    }
    std::memset(pvi, 0, sizeof(VIDEOINFOHEADER));

    const DWORD sampleSize = CalcSampleSize(spec.width, spec.height, spec.fmt);
    pvi->rcSource = { 0, 0, static_cast<LONG>(spec.width), static_cast<LONG>(spec.height) };
    pvi->rcTarget = { 0, 0, static_cast<LONG>(spec.width), static_cast<LONG>(spec.height) };
    const uint64_t bitRate64 = static_cast<uint64_t>(sampleSize) * spec.fps * 8ULL;
    pvi->dwBitRate = static_cast<DWORD>(std::min<uint64_t>(bitRate64, UINT32_MAX));
    pvi->AvgTimePerFrame = 10000000LL / static_cast<REFERENCE_TIME>(spec.fps);

    auto& bih = pvi->bmiHeader;
    bih.biSize = sizeof(BITMAPINFOHEADER);
    bih.biWidth = static_cast<LONG>(spec.width);
    bih.biHeight = static_cast<LONG>(spec.height); // positive height (top-down for YUV, bottom-up for RGB)
    bih.biPlanes = 1;
    bih.biSizeImage = sampleSize;

    switch (spec.fmt) {
        case PixFmt::YUY2:
            pmt->subtype = MEDIASUBTYPE_YUY2;
            bih.biBitCount = 16;
            bih.biCompression = MAKEFOURCC('Y', 'U', 'Y', '2');
            break;
        case PixFmt::NV12:
            pmt->subtype = GENDEV_MEDIASUBTYPE_NV12;
            bih.biBitCount = 12;
            bih.biCompression = MAKEFOURCC('N', 'V', '1', '2');
            break;
        case PixFmt::RGB24:
            pmt->subtype = MEDIASUBTYPE_RGB24;
            bih.biBitCount = 24;
            bih.biCompression = BI_RGB;
            break;
        case PixFmt::RGB32:
            pmt->subtype = MEDIASUBTYPE_RGB32;
            bih.biBitCount = 32;
            bih.biCompression = BI_RGB;
            break;
    }

    pmt->majortype = MEDIATYPE_Video;
    pmt->bFixedSizeSamples = TRUE;
    pmt->bTemporalCompression = FALSE;
    pmt->lSampleSize = sampleSize;
    pmt->formattype = FORMAT_VideoInfo;
    pmt->cbFormat = sizeof(VIDEOINFOHEADER);
    pmt->pbFormat = reinterpret_cast<BYTE*>(pvi);
    return pmt;
}

inline uint8_t ClampByte(int v) {
    return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v));
}

inline void BgraToYuv(uint8_t b, uint8_t g, uint8_t r, int& y, int& u, int& v) {
    y = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
    u = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
    v = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
}

// Forward declarations
class GendevCameraFilter;
class GendevCapturePin;

// --- Shared Memory Reader with Multi-Format Conversion ---
class SharedFrameReader {
public:
    explicit SharedFrameReader(int slot) : slot_(slot) {}
    ~SharedFrameReader() { Close(); }

    void FillFrame(BYTE* dst, uint32_t dstW, uint32_t dstH, PixFmt fmt, bool topDownRgb, uint64_t tick) {
        EnsureOpen();
        const uint32_t total = dstW * dstH;

        bool gotLive = false;
        SharedPixelHeader hdr{};
        if (view_) {
            std::memcpy(&hdr, view_, sizeof(hdr));
            std::atomic_thread_fence(std::memory_order_acquire);
            if (hdr.active == 1 && hdr.width > 0 && hdr.height > 0 &&
                hdr.width <= kMaxWidth && hdr.height <= kMaxHeight &&
                hdr.stride >= hdr.width * 4 &&
                static_cast<size_t>(hdr.stride) * hdr.height <= kMaxPixelBytes) {
                gotLive = true;
            }
        }

        if (!gotLive) {
            if (standbyBgra_.size() != static_cast<size_t>(total)) {
                standbyBgra_.resize(total);
            }
            RenderStandbyBgra(standbyBgra_.data(), dstW, dstH, tick);
            ConvertFromBgra(reinterpret_cast<const BYTE*>(standbyBgra_.data()),
                            dstW, dstH, dstW * 4, dst, dstW, dstH, fmt, topDownRgb);
            return;
        }

        ConvertFromBgra(view_ + kHeaderSize,
                        hdr.width, hdr.height, hdr.stride,
                        dst, dstW, dstH, fmt, topDownRgb);
    }

private:
    void ConvertFromBgra(const BYTE* srcBase, uint32_t srcW, uint32_t srcH, uint32_t srcStride,
                         BYTE* dst, uint32_t dstW, uint32_t dstH,
                         PixFmt fmt, bool topDownRgb) const {
        switch (fmt) {
            case PixFmt::RGB32: {
                const size_t dstStride = static_cast<size_t>(dstW) * 4;
                for (uint32_t dy = 0; dy < dstH; ++dy) {
                    const uint32_t sy = (dy * srcH) / dstH;
                    const uint32_t outY = topDownRgb ? dy : (dstH - 1 - dy);
                    const BYTE* srcRow = srcBase + static_cast<size_t>(sy) * srcStride;
                    BYTE* dstRow = dst + static_cast<size_t>(outY) * dstStride;
                    if (srcW == dstW) {
                        std::memcpy(dstRow, srcRow, dstStride);
                    } else {
                        const auto* sp = reinterpret_cast<const uint32_t*>(srcRow);
                        auto* dp = reinterpret_cast<uint32_t*>(dstRow);
                        for (uint32_t dx = 0; dx < dstW; ++dx) dp[dx] = sp[(dx * srcW) / dstW];
                    }
                }
                break;
            }
            case PixFmt::RGB24: {
                const size_t dstStride = (static_cast<size_t>(dstW) * 3 + 3) & ~static_cast<size_t>(3);
                const bool sameSize = (srcW == dstW && srcH == dstH);
                for (uint32_t dy = 0; dy < dstH; ++dy) {
                    const uint32_t sy = sameSize ? dy : (dy * srcH) / dstH;
                    const uint32_t outY = topDownRgb ? dy : (dstH - 1 - dy);
                    const BYTE* srcRow = srcBase + static_cast<size_t>(sy) * srcStride;
                    BYTE* dstRow = dst + static_cast<size_t>(outY) * dstStride;
                    if (sameSize) {
                        for (uint32_t dx = 0; dx < dstW; ++dx) {
                            const BYTE* p = srcRow + static_cast<size_t>(dx) * 4;
                            dstRow[dx * 3 + 0] = p[0]; // B
                            dstRow[dx * 3 + 1] = p[1]; // G
                            dstRow[dx * 3 + 2] = p[2]; // R
                        }
                    } else {
                        for (uint32_t dx = 0; dx < dstW; ++dx) {
                            const uint32_t sx = (dx * srcW) / dstW;
                            const BYTE* p = srcRow + static_cast<size_t>(sx) * 4;
                            dstRow[dx * 3 + 0] = p[0]; // B
                            dstRow[dx * 3 + 1] = p[1]; // G
                            dstRow[dx * 3 + 2] = p[2]; // R
                        }
                    }
                }
                break;
            }
            case PixFmt::YUY2: {
                const uint32_t pairs = dstW / 2;
                const bool sameSize = (srcW == dstW && srcH == dstH);
                for (uint32_t dy = 0; dy < dstH; ++dy) {
                    const uint32_t sy = sameSize ? dy : (dy * srcH) / dstH;
                    const BYTE* srcRow = srcBase + static_cast<size_t>(sy) * srcStride;
                    BYTE* dstRow = dst + static_cast<size_t>(dy) * dstW * 2;
                    if (sameSize) {
                        for (uint32_t p = 0; p < pairs; ++p) {
                            const BYTE* p0 = srcRow + static_cast<size_t>(p) * 8;
                            const BYTE* p1 = p0 + 4;
                            int y0, u0, v0, y1, u1, v1;
                            BgraToYuv(p0[0], p0[1], p0[2], y0, u0, v0);
                            BgraToYuv(p1[0], p1[1], p1[2], y1, u1, v1);
                            dstRow[p * 4 + 0] = ClampByte(y0);
                            dstRow[p * 4 + 1] = ClampByte((u0 + u1) >> 1);
                            dstRow[p * 4 + 2] = ClampByte(y1);
                            dstRow[p * 4 + 3] = ClampByte((v0 + v1) >> 1);
                        }
                    } else {
                        for (uint32_t p = 0; p < pairs; ++p) {
                            const uint32_t x0 = p * 2;
                            const uint32_t sx0 = (x0 * srcW) / dstW;
                            const uint32_t sx1 = ((x0 + 1) * srcW) / dstW;
                            const BYTE* p0 = srcRow + static_cast<size_t>(sx0) * 4;
                            const BYTE* p1 = srcRow + static_cast<size_t>(sx1) * 4;
                            int y0, u0, v0, y1, u1, v1;
                            BgraToYuv(p0[0], p0[1], p0[2], y0, u0, v0);
                            BgraToYuv(p1[0], p1[1], p1[2], y1, u1, v1);
                            dstRow[p * 4 + 0] = ClampByte(y0);
                            dstRow[p * 4 + 1] = ClampByte((u0 + u1) >> 1);
                            dstRow[p * 4 + 2] = ClampByte(y1);
                            dstRow[p * 4 + 3] = ClampByte((v0 + v1) >> 1);
                        }
                    }
                }
                break;
            }
            case PixFmt::NV12: {
                BYTE* yPlane = dst;
                BYTE* uvPlane = dst + static_cast<size_t>(dstW) * dstH;
                const bool sameSize = (srcW == dstW && srcH == dstH);
                for (uint32_t dy = 0; dy < dstH; ++dy) {
                    const uint32_t sy = sameSize ? dy : (dy * srcH) / dstH;
                    const BYTE* srcRow = srcBase + static_cast<size_t>(sy) * srcStride;
                    BYTE* yRow = yPlane + static_cast<size_t>(dy) * dstW;
                    const bool writeUv = (dy & 1u) == 0;
                    BYTE* uvRow = uvPlane + static_cast<size_t>(dy >> 1) * dstW;
                    if (sameSize) {
                        for (uint32_t dx = 0; dx < dstW; ++dx) {
                            const BYTE* p = srcRow + static_cast<size_t>(dx) * 4;
                            int y, u, v;
                            BgraToYuv(p[0], p[1], p[2], y, u, v);
                            yRow[dx] = ClampByte(y);
                            if (writeUv && (dx & 1u) == 0) {
                                uvRow[dx] = ClampByte(u);
                                uvRow[dx + 1] = ClampByte(v);
                            }
                        }
                    } else {
                        for (uint32_t dx = 0; dx < dstW; ++dx) {
                            const uint32_t sx = (dx * srcW) / dstW;
                            const BYTE* p = srcRow + static_cast<size_t>(sx) * 4;
                            int y, u, v;
                            BgraToYuv(p[0], p[1], p[2], y, u, v);
                            yRow[dx] = ClampByte(y);
                            if (writeUv && (dx & 1u) == 0) {
                                uvRow[dx] = ClampByte(u);
                                uvRow[dx + 1] = ClampByte(v);
                            }
                        }
                    }
                }
                break;
            }
        }
    }

    void EnsureOpen() {
        if (view_) return;
        const std::wstring globalName = L"Global\\GendevWebcamFrame_" + std::to_wstring(slot_);
        const std::wstring localName = L"Local\\GendevWebcamFrame_" + std::to_wstring(slot_);
        hMap_ = OpenFileMappingW(FILE_MAP_READ, FALSE, globalName.c_str());
        if (!hMap_) {
            const DWORD globalErr = GetLastError();
            if (globalErr == ERROR_ACCESS_DENIED && !loggedAccessDenied_) {
                VCamLog("Slot %d OpenFileMappingW(Global) ACCESS_DENIED (check if Desktop app runs as Admin while Zoom runs standard user)", slot_);
                loggedAccessDenied_ = true;
            }
            hMap_ = OpenFileMappingW(FILE_MAP_READ, FALSE, localName.c_str());
        }
        if (hMap_) {
            view_ = reinterpret_cast<const BYTE*>(MapViewOfFile(hMap_, FILE_MAP_READ, 0, 0, kSharedMapSize));
            if (!view_) {
                CloseHandle(hMap_);
                hMap_ = nullptr;
            }
        }
    }

    void Close() {
        if (view_) { UnmapViewOfFile(view_); view_ = nullptr; }
        if (hMap_) { CloseHandle(hMap_); hMap_ = nullptr; }
    }

    void RenderStandbyBgra(uint32_t* px, uint32_t w, uint32_t h, uint64_t tick) const {
        const uint32_t bg = 0xFF090C10u;
        const uint32_t accent = 0xFF22D3EEu;
        const uint32_t border = 0xFF1F2836u;
        const uint32_t slotColor = 0xFF10B981u;

        const size_t total = static_cast<size_t>(w) * h;
        for (size_t i = 0; i < total; ++i) px[i] = bg;

        const uint32_t barW = w / 3;
        const uint32_t barX0 = (w - barW) / 2;
        const uint32_t barY = h / 2;
        const uint32_t pulseX = barX0 + static_cast<uint32_t>((tick * 8) % std::max<uint32_t>(1, barW - 48));
        for (uint32_t y = barY; y < std::min(h, barY + 6); ++y) {
            uint32_t* row = px + static_cast<size_t>(y) * w;
            for (uint32_t x = barX0; x < barX0 + barW; ++x) {
                row[x] = (x >= pulseX && x < pulseX + 48) ? accent : border;
            }
        }
        // Top-left slot bars (slot 1..4)
        for (int s = 0; s < 4; ++s) {
            const uint32_t bx0 = 28 + s * 22;
            const uint32_t c = (s < slot_) ? slotColor : border;
            for (uint32_t y = 28; y < 40 && y < h; ++y) {
                uint32_t* row = px + static_cast<size_t>(y) * w;
                for (uint32_t x = bx0; x < bx0 + 14 && x < w; ++x) row[x] = c;
            }
        }
    }

    int slot_;
    HANDLE hMap_ = nullptr;
    const BYTE* view_ = nullptr;
    bool loggedAccessDenied_ = false;
    std::vector<uint32_t> standbyBgra_;
};

// --- IEnumMediaTypes ---
class GendevEnumMediaTypes final : public IEnumMediaTypes {
public:
    explicit GendevEnumMediaTypes(int index = 0) : ref_(1), idx_(index) { g_dllRefCount++; }
    ~GendevEnumMediaTypes() { g_dllRefCount--; }

    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == IID_IEnumMediaTypes) {
            *ppv = static_cast<IEnumMediaTypes*>(this);
            AddRef();
            return S_OK;
        }
        *ppv = nullptr;
        return E_NOINTERFACE;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return static_cast<ULONG>(++ref_); }
    ULONG STDMETHODCALLTYPE Release() override {
        long r = --ref_;
        if (r == 0) delete this;
        return static_cast<ULONG>(r);
    }

    HRESULT STDMETHODCALLTYPE Next(ULONG cMediaTypes, AM_MEDIA_TYPE** ppMediaTypes, ULONG* pcFetched) override {
        if (!ppMediaTypes) return E_POINTER;
        ULONG fetched = 0;
        while (fetched < cMediaTypes && idx_ < kFormatCount) {
            ppMediaTypes[fetched++] = CreateMediaType(kSupportedFormats[idx_++]);
        }
        if (pcFetched) *pcFetched = fetched;
        return (fetched == cMediaTypes) ? S_OK : S_FALSE;
    }
    HRESULT STDMETHODCALLTYPE Skip(ULONG cMediaTypes) override {
        idx_ = std::min(kFormatCount, idx_ + static_cast<int>(cMediaTypes));
        return idx_ < kFormatCount ? S_OK : S_FALSE;
    }
    HRESULT STDMETHODCALLTYPE Reset() override { idx_ = 0; return S_OK; }
    HRESULT STDMETHODCALLTYPE Clone(IEnumMediaTypes** ppEnum) override {
        if (!ppEnum) return E_POINTER;
        *ppEnum = new GendevEnumMediaTypes(idx_);
        return S_OK;
    }

private:
    std::atomic<long> ref_;
    int idx_;
};

// --- IEnumPins ---
class GendevEnumPins final : public IEnumPins {
public:
    explicit GendevEnumPins(IPin* pin, int index = 0) : ref_(1), pin_(pin), idx_(index) {
        if (pin_) pin_->AddRef();
        g_dllRefCount++;
    }
    ~GendevEnumPins() {
        if (pin_) pin_->Release();
        g_dllRefCount--;
    }

    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == IID_IEnumPins) {
            *ppv = static_cast<IEnumPins*>(this);
            AddRef();
            return S_OK;
        }
        *ppv = nullptr;
        return E_NOINTERFACE;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return static_cast<ULONG>(++ref_); }
    ULONG STDMETHODCALLTYPE Release() override {
        long r = --ref_;
        if (r == 0) delete this;
        return static_cast<ULONG>(r);
    }

    HRESULT STDMETHODCALLTYPE Next(ULONG cPins, IPin** ppPins, ULONG* pcFetched) override {
        if (!ppPins) return E_POINTER;
        ULONG fetched = 0;
        if (cPins > 0 && idx_ == 0 && pin_) {
            ppPins[0] = pin_;
            pin_->AddRef();
            fetched = 1;
            idx_ = 1;
        }
        if (pcFetched) *pcFetched = fetched;
        return (fetched == cPins) ? S_OK : S_FALSE;
    }
    HRESULT STDMETHODCALLTYPE Skip(ULONG cPins) override {
        idx_ = std::min(1, idx_ + static_cast<int>(cPins));
        return idx_ < 1 ? S_OK : S_FALSE;
    }
    HRESULT STDMETHODCALLTYPE Reset() override { idx_ = 0; return S_OK; }
    HRESULT STDMETHODCALLTYPE Clone(IEnumPins** ppEnum) override {
        if (!ppEnum) return E_POINTER;
        *ppEnum = new GendevEnumPins(pin_, idx_);
        return S_OK;
    }

private:
    std::atomic<long> ref_;
    IPin* pin_;
    int idx_;
};

// --- Capture Output Pin (IPin + IAMStreamConfig + IKsPropertySet + IAMPushSource + IAMBufferNegotiation) ---
class GendevCapturePin final : public IPin, public IAMStreamConfig, public IKsPropertySet,
                               public IAMPushSource, public IAMBufferNegotiation {
public:
    GendevCapturePin(GendevCameraFilter* filter, int slot)
        : ref_(1), filter_(filter), slot_(slot), reader_(slot) {
        g_dllRefCount++;
        AM_MEDIA_TYPE* defMt = CreateMediaType(kSupportedFormats[0]);
        if (defMt) {
            CopyMediaTypeData(&currentMt_, defMt);
            DeleteMediaTypeHeap(defMt);
        }
    }
    ~GendevCapturePin() {
        StopStreaming();
        Disconnect();
        FreeMediaTypeContents(currentMt_);
        g_dllRefCount--;
    }

    void PrepareAllocator() {
        IMemAllocator* pAlloc = nullptr;
        {
            std::lock_guard<std::recursive_mutex> lock(mu_);
            pAlloc = allocator_;
            if (pAlloc) pAlloc->AddRef();
        }
        if (pAlloc) {
            HRESULT hr = pAlloc->Commit();
            VCamLog("Slot %d PrepareAllocator Commit hr=0x%08lX", slot_, hr);
            pAlloc->Release();
        } else {
            VCamLog("Slot %d PrepareAllocator skipped (no allocator)", slot_);
        }
    }

    void StartStreaming(REFERENCE_TIME tStart, IReferenceClock* clock) {
        tStart_ = tStart;
        if (clock) {
            clock->AddRef();
        }
        IMemAllocator* pAlloc = nullptr;
        uint32_t w = 1280, h = 720, fps = 30;
        PixFmt fmt = PixFmt::YUY2;
        bool topDown = false;
        {
            std::lock_guard<std::recursive_mutex> lock(mu_);
            if (streamClock_) streamClock_->Release();
            streamClock_ = clock;
            pAlloc = allocator_;
            if (pAlloc) pAlloc->AddRef();
            w = width_; h = height_; fps = fps_; fmt = pixFmt_; topDown = topDownRgb_;
        }
        if (pAlloc) {
            HRESULT hr = pAlloc->Commit();
            if (FAILED(hr)) {
                VCamLog("Slot %d StartStreaming Commit hr=0x%08lX", slot_, hr);
            }
            pAlloc->Release();
        }
        if (running_.exchange(true)) return;
        VCamLog("Slot %d StartStreaming %ux%u@%u %s topDown=%d",
                slot_, w, h, fps, PixFmtName(fmt), topDown ? 1 : 0);
        streamThread_ = std::thread([this]() { StreamLoop(); });
    }

    void StopStreaming() {
        const bool wasRunning = running_.exchange(false);
        // CRITICAL: Decommit allocator BEFORE join() so StreamLoop() wakes up if blocked in GetBuffer()
        IMemAllocator* pAlloc = nullptr;
        {
            std::lock_guard<std::recursive_mutex> lock(mu_);
            pAlloc = allocator_;
            if (pAlloc) pAlloc->AddRef();
        }
        if (pAlloc) {
            pAlloc->Decommit();
            pAlloc->Release();
        }
        if (streamThread_.joinable() && streamThread_.get_id() != std::this_thread::get_id()) {
            streamThread_.join();
        }
        {
            std::lock_guard<std::recursive_mutex> lock(mu_);
            if (streamClock_) { streamClock_->Release(); streamClock_ = nullptr; }
        }
        if (wasRunning) {
            VCamLog("Slot %d StopStreaming", slot_);
        }
    }

    // IUnknown
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == IID_IPin) {
            *ppv = static_cast<IPin*>(this);
        } else if (riid == IID_IAMStreamConfig) {
            *ppv = static_cast<IAMStreamConfig*>(this);
        } else if (riid == IID_IKsPropertySet) {
            *ppv = static_cast<IKsPropertySet*>(this);
        } else if (riid == IID_IAMPushSource || riid == IID_IAMLatency) {
            *ppv = static_cast<IAMPushSource*>(this);
        } else if (riid == IID_IAMBufferNegotiation) {
            *ppv = static_cast<IAMBufferNegotiation*>(this);
        } else {
            if (RecordSeenGuid(seenPinGuids_, seenPinGuidCount_, 24, riid)) {
                VCamLog("Slot %d Pin QueryInterface E_NOINTERFACE %ls", slot_, GuidToWString(riid).c_str());
            }
            *ppv = nullptr;
            return E_NOINTERFACE;
        }
        AddRef();
        return S_OK;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return static_cast<ULONG>(++ref_); }
    ULONG STDMETHODCALLTYPE Release() override {
        long r = --ref_;
        if (r == 0) delete this;
        return static_cast<ULONG>(r);
    }

    // IPin::Connect — avoids holding lock across outbound COM calls to prevent Zoom re-entrancy deadlocks
    HRESULT STDMETHODCALLTYPE Connect(IPin* pReceivePin, const AM_MEDIA_TYPE* pmt) override {
        if (!pReceivePin) return E_POINTER;
        FormatSpec curSpec{};
        {
            std::lock_guard<std::recursive_mutex> lock(mu_);
            if (connectedPin_) return VFW_E_ALREADY_CONNECTED;
            curSpec = { width_, height_, fps_, pixFmt_ };
        }

        AM_MEDIA_TYPE* acceptedMt = nullptr;

        if (pmt && pmt->majortype == MEDIATYPE_Video &&
            (pmt->formattype == FORMAT_VideoInfo || pmt->formattype == FORMAT_VideoInfo2) && pmt->pbFormat) {
            if (QueryAccept(pmt) == S_OK) {
                AM_MEDIA_TYPE* tryMt = reinterpret_cast<AM_MEDIA_TYPE*>(CoTaskMemAlloc(sizeof(AM_MEDIA_TYPE)));
                if (tryMt && SUCCEEDED(CopyMediaTypeData(tryMt, pmt))) {
                    HRESULT hr = pReceivePin->ReceiveConnection(this, tryMt);
                    if (SUCCEEDED(hr)) {
                        acceptedMt = tryMt;
                        VCamLog("Slot %d Connected using requested %s media type",
                                slot_, (pmt->formattype == FORMAT_VideoInfo2) ? "VideoInfo2" : "VideoInfo");
                    } else {
                        VCamLog("Slot %d ReceiveConnection rejected requested mt hr=0x%08lX — falling back to supported formats",
                                slot_, hr);
                        DeleteMediaTypeHeap(tryMt);
                    }
                } else {
                    if (tryMt) CoTaskMemFree(tryMt);
                    return E_OUTOFMEMORY;
                }
            }
        }

        if (!acceptedMt) {
            auto trySpec = [&](const FormatSpec& spec) -> bool {
                AM_MEDIA_TYPE* tryMt = CreateMediaType(spec);
                if (!tryMt) return false;
                HRESULT hr = pReceivePin->ReceiveConnection(this, tryMt);
                if (SUCCEEDED(hr)) {
                    acceptedMt = tryMt;
                    VCamLog("Slot %d Connected using %ux%u@%u %s",
                            slot_, spec.width, spec.height, spec.fps, PixFmtName(spec.fmt));
                    return true;
                }
                DeleteMediaTypeHeap(tryMt);
                return false;
            };

            if (!trySpec(curSpec)) {
                for (int i = 0; i < kFormatCount; ++i) {
                    if (trySpec(kSupportedFormats[i])) break;
                }
            }
        }

        if (!acceptedMt) {
            VCamLog("Slot %d Connect failed: receiver rejected all formats", slot_);
            return VFW_E_NO_ACCEPTABLE_TYPES;
        }

        // Record connection immediately so re-entrant ConnectedTo()/ConnectionMediaType() calls succeed
        DWORD requiredBytes = 0;
        ALLOCATOR_PROPERTIES suggested{};
        bool hasSuggested = false;
        {
            std::lock_guard<std::recursive_mutex> lock(mu_);
            if (connectedPin_) {
                DeleteMediaTypeHeap(acceptedMt);
                pReceivePin->Disconnect();
                return VFW_E_ALREADY_CONNECTED;
            }
            ApplyFormatFromMediaType(acceptedMt);
            requiredBytes = CalcSampleSize(width_, height_, pixFmt_);
            FreeMediaTypeContents(currentMt_);
            CopyMediaTypeData(&currentMt_, acceptedMt);
            currentMt_.bFixedSizeSamples = TRUE;
            currentMt_.lSampleSize = requiredBytes;
            suggested = suggestedAllocProps_;
            hasSuggested = hasSuggestedAllocProps_;
            connectedPin_ = pReceivePin;
            connectedPin_->AddRef();
        }

        auto rollbackConnection = [&]() {
            {
                std::lock_guard<std::recursive_mutex> lock(mu_);
                if (connectedPin_ == pReceivePin) {
                    connectedPin_->Release();
                    connectedPin_ = nullptr;
                }
                negotiatedAllocProps_ = {};
            }
            pReceivePin->Disconnect();
            DeleteMediaTypeHeap(acceptedMt);
        };

        IMemInputPin* pMemIn = nullptr;
        HRESULT hr = pReceivePin->QueryInterface(IID_IMemInputPin, reinterpret_cast<void**>(&pMemIn));
        VCamLog("Slot %d QueryInterface(IMemInputPin) hr=0x%08lX requiredBytes=%lu (mt.lSampleSize=%lu)",
                slot_, hr, requiredBytes, acceptedMt->lSampleSize);
        if (FAILED(hr) || !pMemIn) {
            rollbackConnection();
            return VFW_E_NO_TRANSPORT;
        }

        IMemAllocator* pAlloc = nullptr;
        hr = pMemIn->GetAllocator(&pAlloc);
        bool usedFallbackAlloc = false;
        if (FAILED(hr) || !pAlloc) {
            VCamLog("Slot %d Receiver GetAllocator hr=0x%08lX — creating CLSID_MemoryAllocator", slot_, hr);
            pAlloc = nullptr;
            usedFallbackAlloc = true;
            hr = CoCreateInstance(CLSID_MemoryAllocator, nullptr, CLSCTX_INPROC_SERVER,
                                  IID_IMemAllocator, reinterpret_cast<void**>(&pAlloc));
            VCamLog("Slot %d CoCreateInstance(MemoryAllocator) hr=0x%08lX", slot_, hr);
        } else {
            VCamLog("Slot %d Using receiver allocator", slot_);
        }
        if (FAILED(hr) || !pAlloc) {
            pMemIn->Release();
            rollbackConnection();
            return E_FAIL;
        }

        ALLOCATOR_PROPERTIES req{}, actual{};
        pMemIn->GetAllocatorRequirements(&req);
        if (hasSuggested) {
            if (suggested.cBuffers > req.cBuffers) req.cBuffers = suggested.cBuffers;
            if (suggested.cbBuffer > req.cbBuffer) req.cbBuffer = suggested.cbBuffer;
            if (suggested.cbAlign > req.cbAlign) req.cbAlign = suggested.cbAlign;
            if (suggested.cbPrefix > req.cbPrefix) req.cbPrefix = suggested.cbPrefix;
        }
        if (req.cBuffers < 3) req.cBuffers = 3;
        if (req.cbBuffer < static_cast<long>(requiredBytes))
            req.cbBuffer = static_cast<long>(requiredBytes);
        if (req.cbAlign < 1) req.cbAlign = 1;
        if (req.cbPrefix < 0) req.cbPrefix = 0;

        hr = pAlloc->SetProperties(&req, &actual);
        VCamLog("Slot %d SetProperties hr=0x%08lX req=(%ld,%ld,%ld,%ld) actual=(%ld,%ld,%ld,%ld)",
                slot_, hr, req.cBuffers, req.cbBuffer, req.cbAlign, req.cbPrefix,
                actual.cBuffers, actual.cbBuffer, actual.cbAlign, actual.cbPrefix);

        const bool allocTooSmall = SUCCEEDED(hr) && actual.cbBuffer < static_cast<long>(requiredBytes);
        if ((FAILED(hr) || allocTooSmall) && !usedFallbackAlloc) {
            if (allocTooSmall) {
                VCamLog("Slot %d Receiver allocator too small (%ld < %ld) — using CLSID_MemoryAllocator",
                        slot_, actual.cbBuffer, static_cast<long>(requiredBytes));
            }
            pAlloc->Release();
            pAlloc = nullptr;
            hr = CoCreateInstance(CLSID_MemoryAllocator, nullptr, CLSCTX_INPROC_SERVER,
                                  IID_IMemAllocator, reinterpret_cast<void**>(&pAlloc));
            VCamLog("Slot %d Fallback CoCreateInstance(MemoryAllocator) hr=0x%08lX", slot_, hr);
            if (SUCCEEDED(hr) && pAlloc) {
                actual = {};
                hr = pAlloc->SetProperties(&req, &actual);
                VCamLog("Slot %d Fallback SetProperties hr=0x%08lX actual=(%ld,%ld,%ld,%ld)",
                        slot_, hr, actual.cBuffers, actual.cbBuffer, actual.cbAlign, actual.cbPrefix);
            }
        }
        if (FAILED(hr) || !pAlloc || actual.cbBuffer < static_cast<long>(requiredBytes)) {
            VCamLog("Slot %d Final allocator unsuitable hr=0x%08lX actual.cbBuffer=%ld need=%ld",
                    slot_, hr, actual.cbBuffer, static_cast<long>(requiredBytes));
            if (pAlloc) pAlloc->Release();
            pMemIn->Release();
            rollbackConnection();
            return E_FAIL;
        }

        hr = pMemIn->NotifyAllocator(pAlloc, FALSE);
        VCamLog("Slot %d NotifyAllocator(readOnly=FALSE) hr=0x%08lX", slot_, hr);
        if (FAILED(hr)) {
            hr = pMemIn->NotifyAllocator(pAlloc, TRUE);
            VCamLog("Slot %d NotifyAllocator(readOnly=TRUE) hr=0x%08lX", slot_, hr);
            if (FAILED(hr)) {
                pAlloc->Release();
                pMemIn->Release();
                rollbackConnection();
                return hr;
            }
        }

        DeleteMediaTypeHeap(acceptedMt);
        {
            std::lock_guard<std::recursive_mutex> lock(mu_);
            if (memInputPin_) memInputPin_->Release();
            if (allocator_) allocator_->Release();
            memInputPin_ = pMemIn;
            allocator_ = pAlloc;
            negotiatedAllocProps_ = actual;
        }
        VCamLog("Slot %d Connect returning S_OK", slot_);
        return S_OK;
    }

    HRESULT STDMETHODCALLTYPE ReceiveConnection(IPin*, const AM_MEDIA_TYPE*) override {
        return E_UNEXPECTED;
    }

    HRESULT STDMETHODCALLTYPE Disconnect() override {
        StopStreaming();
        IMemAllocator* pAlloc = nullptr;
        IMemInputPin* pMemIn = nullptr;
        IPin* pPin = nullptr;
        {
            std::lock_guard<std::recursive_mutex> lock(mu_);
            pAlloc = allocator_; allocator_ = nullptr;
            pMemIn = memInputPin_; memInputPin_ = nullptr;
            pPin = connectedPin_; connectedPin_ = nullptr;
        }
        if (pAlloc) {
            pAlloc->Decommit();
            pAlloc->Release();
        }
        if (pMemIn) pMemIn->Release();
        if (pPin) pPin->Release();
        return S_OK;
    }

    HRESULT STDMETHODCALLTYPE ConnectedTo(IPin** ppPin) override {
        if (!ppPin) return E_POINTER;
        std::lock_guard<std::recursive_mutex> lock(mu_);
        if (!connectedPin_) return VFW_E_NOT_CONNECTED;
        *ppPin = connectedPin_;
        connectedPin_->AddRef();
        return S_OK;
    }

    HRESULT STDMETHODCALLTYPE ConnectionMediaType(AM_MEDIA_TYPE* pmt) override {
        if (!pmt) return E_POINTER;
        std::lock_guard<std::recursive_mutex> lock(mu_);
        if (!connectedPin_) return VFW_E_NOT_CONNECTED;
        return CopyMediaTypeData(pmt, &currentMt_);
    }

    HRESULT STDMETHODCALLTYPE QueryPinInfo(PIN_INFO* pInfo) override;

    HRESULT STDMETHODCALLTYPE QueryDirection(PIN_DIRECTION* pPinDir) override {
        if (!pPinDir) return E_POINTER;
        *pPinDir = PINDIR_OUTPUT;
        return S_OK;
    }

    HRESULT STDMETHODCALLTYPE QueryId(LPWSTR* Id) override {
        if (!Id) return E_POINTER;
        *Id = reinterpret_cast<LPWSTR>(CoTaskMemAlloc(sizeof(wchar_t) * 8));
        if (!*Id) return E_OUTOFMEMORY;
        wcscpy_s(*Id, 8, L"Capture");
        return S_OK;
    }

    HRESULT STDMETHODCALLTYPE QueryAccept(const AM_MEDIA_TYPE* pmt) override {
        if (!pmt) return E_POINTER;
        if (pmt->majortype != MEDIATYPE_Video) return S_FALSE;
        PixFmt fmt{};
        if (!ParseSubtype(pmt->subtype, fmt)) return S_FALSE;
        const BITMAPINFOHEADER* bih = nullptr;
        if (pmt->formattype == FORMAT_VideoInfo && pmt->pbFormat && pmt->cbFormat >= sizeof(VIDEOINFOHEADER)) {
            bih = &reinterpret_cast<const VIDEOINFOHEADER*>(pmt->pbFormat)->bmiHeader;
        } else if (pmt->formattype == FORMAT_VideoInfo2 && pmt->pbFormat && pmt->cbFormat >= sizeof(VIDEOINFOHEADER2)) {
            bih = &reinterpret_cast<const VIDEOINFOHEADER2*>(pmt->pbFormat)->bmiHeader;
        } else {
            return S_FALSE;
        }
        if (bih->biSize < sizeof(BITMAPINFOHEADER)) return S_FALSE;
        const LONG w = bih->biWidth;
        const LONG h = std::abs(bih->biHeight);
        if (w <= 0 || h <= 0 || w > static_cast<LONG>(kMaxWidth) || h > static_cast<LONG>(kMaxHeight))
            return S_FALSE;
        if ((fmt == PixFmt::YUY2 || fmt == PixFmt::NV12) && ((w & 1) || (h & 1)))
            return S_FALSE;
        return S_OK;
    }

    HRESULT STDMETHODCALLTYPE EnumMediaTypes(IEnumMediaTypes** ppEnum) override {
        if (!ppEnum) return E_POINTER;
        *ppEnum = new GendevEnumMediaTypes();
        return S_OK;
    }

    HRESULT STDMETHODCALLTYPE QueryInternalConnections(IPin**, ULONG*) override { return E_NOTIMPL; }
    HRESULT STDMETHODCALLTYPE EndOfStream() override { return E_UNEXPECTED; }
    HRESULT STDMETHODCALLTYPE BeginFlush() override { return E_UNEXPECTED; }
    HRESULT STDMETHODCALLTYPE EndFlush() override { return E_UNEXPECTED; }
    HRESULT STDMETHODCALLTYPE NewSegment(REFERENCE_TIME, REFERENCE_TIME, double) override { return S_OK; }

    // IAMStreamConfig
    HRESULT STDMETHODCALLTYPE SetFormat(AM_MEDIA_TYPE* pmt) override {
        if (!pmt) {
            // DirectShow IAMStreamConfig::SetFormat(NULL) resets to the default format
            std::lock_guard<std::recursive_mutex> lock(mu_);
            AM_MEDIA_TYPE* defMt = CreateMediaType(kSupportedFormats[0]);
            if (defMt) {
                ApplyFormatFromMediaType(defMt);
                FreeMediaTypeContents(currentMt_);
                CopyMediaTypeData(&currentMt_, defMt);
                DeleteMediaTypeHeap(defMt);
            }
            VCamLog("Slot %d SetFormat(NULL) reset to %ux%u@%u %s",
                    slot_, width_, height_, fps_, PixFmtName(pixFmt_));
            return S_OK;
        }
        if (QueryAccept(pmt) != S_OK) {
            VCamLog("Slot %d SetFormat rejected", slot_);
            return VFW_E_TYPE_NOT_ACCEPTED;
        }
        std::lock_guard<std::recursive_mutex> lock(mu_);
        ApplyFormatFromMediaType(pmt);
        const DWORD reqBytes = CalcSampleSize(width_, height_, pixFmt_);
        FreeMediaTypeContents(currentMt_);
        CopyMediaTypeData(&currentMt_, pmt);
        currentMt_.bFixedSizeSamples = TRUE;
        currentMt_.lSampleSize = reqBytes;
        VCamLog("Slot %d SetFormat %ux%u@%u %s topDown=%d bytes=%lu",
                slot_, width_, height_, fps_, PixFmtName(pixFmt_), topDownRgb_ ? 1 : 0, reqBytes);
        return S_OK;
    }

    HRESULT STDMETHODCALLTYPE GetFormat(AM_MEDIA_TYPE** ppmt) override {
        if (!ppmt) return E_POINTER;
        std::lock_guard<std::recursive_mutex> lock(mu_);
        FormatSpec spec{ width_, height_, fps_, pixFmt_ };
        *ppmt = CreateMediaType(spec);
        return *ppmt ? S_OK : E_OUTOFMEMORY;
    }

    HRESULT STDMETHODCALLTYPE GetNumberOfCapabilities(int* piCount, int* piSize) override {
        if (!piCount || !piSize) return E_POINTER;
        *piCount = kFormatCount;
        *piSize = sizeof(VIDEO_STREAM_CONFIG_CAPS);
        return S_OK;
    }

    HRESULT STDMETHODCALLTYPE GetStreamCaps(int iIndex, AM_MEDIA_TYPE** ppmt, BYTE* pSCC) override {
        if (iIndex < 0 || iIndex >= kFormatCount) return S_FALSE;
        if (!ppmt || !pSCC) return E_POINTER;
        const auto& spec = kSupportedFormats[iIndex];
        *ppmt = CreateMediaType(spec);
        auto* caps = reinterpret_cast<VIDEO_STREAM_CONFIG_CAPS*>(pSCC);
        std::memset(caps, 0, sizeof(VIDEO_STREAM_CONFIG_CAPS));
        caps->guid = FORMAT_VideoInfo;
        caps->VideoStandard = AnalogVideo_None;
        caps->InputSize = { static_cast<LONG>(spec.width), static_cast<LONG>(spec.height) };
        caps->MinCroppingSize = caps->InputSize;
        caps->MaxCroppingSize = caps->InputSize;
        caps->CropGranularityX = 1;
        caps->CropGranularityY = 1;
        caps->CropAlignX = 1;
        caps->CropAlignY = 1;
        caps->MinOutputSize = caps->InputSize;
        caps->MaxOutputSize = caps->InputSize;
        caps->OutputGranularityX = 1;
        caps->OutputGranularityY = 1;
        caps->MinFrameInterval = 10000000LL / 60;
        caps->MaxFrameInterval = 10000000LL / 15;
        const DWORD frameBytes = CalcSampleSize(spec.width, spec.height, spec.fmt);
        const uint64_t minBps = static_cast<uint64_t>(frameBytes) * 15ULL * 8ULL;
        const uint64_t maxBps = static_cast<uint64_t>(frameBytes) * 60ULL * 8ULL;
        caps->MinBitsPerSecond = static_cast<LONG>(std::min<uint64_t>(minBps, static_cast<uint64_t>(LONG_MAX)));
        caps->MaxBitsPerSecond = static_cast<LONG>(std::min<uint64_t>(maxBps, static_cast<uint64_t>(LONG_MAX)));
        return S_OK;
    }

    // IKsPropertySet
    HRESULT STDMETHODCALLTYPE Set(REFGUID, DWORD, LPVOID, DWORD, LPVOID, DWORD) override {
        return E_NOTIMPL;
    }
    HRESULT STDMETHODCALLTYPE Get(REFGUID guidPropSet, DWORD dwPropID, LPVOID, DWORD,
                                  LPVOID pPropData, DWORD cbPropData, DWORD* pcbReturned) override {
        if (guidPropSet != AMPROPSETID_Pin) return E_PROP_SET_UNSUPPORTED;
        if (dwPropID != AMPROPERTY_PIN_CATEGORY) return E_PROP_ID_UNSUPPORTED;
        if (pPropData == nullptr && pcbReturned == nullptr) return E_POINTER;
        if (pcbReturned) *pcbReturned = sizeof(GUID);
        if (pPropData == nullptr) return S_OK;
        if (cbPropData < sizeof(GUID)) return E_UNEXPECTED;
        *reinterpret_cast<GUID*>(pPropData) = PIN_CATEGORY_CAPTURE;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE QuerySupported(REFGUID guidPropSet, DWORD dwPropID, DWORD* pTypeSupport) override {
        if (guidPropSet != AMPROPSETID_Pin) return E_PROP_SET_UNSUPPORTED;
        if (dwPropID != AMPROPERTY_PIN_CATEGORY) return E_PROP_ID_UNSUPPORTED;
        if (pTypeSupport) *pTypeSupport = KSPROPERTY_SUPPORT_GET;
        return S_OK;
    }

    // IAMLatency + IAMPushSource
    HRESULT STDMETHODCALLTYPE GetLatency(REFERENCE_TIME* prtLatency) override {
        if (!prtLatency) return E_POINTER;
        *prtLatency = 10000000LL / static_cast<REFERENCE_TIME>(std::max<uint32_t>(1, fps_));
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetPushSourceFlags(ULONG* pFlags) override {
        if (!pFlags) return E_POINTER;
        *pFlags = 0; // Live source, no special flags
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE SetPushSourceFlags(ULONG) override { return E_NOTIMPL; }
    HRESULT STDMETHODCALLTYPE SetStreamOffset(REFERENCE_TIME rtOffset) override {
        streamOffset_ = rtOffset;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetStreamOffset(REFERENCE_TIME* prtOffset) override {
        if (!prtOffset) return E_POINTER;
        *prtOffset = streamOffset_;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetMaxStreamOffset(REFERENCE_TIME* prtMaxOffset) override {
        if (!prtMaxOffset) return E_POINTER;
        *prtMaxOffset = 10000000LL;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE SetMaxStreamOffset(REFERENCE_TIME) override { return S_OK; }

    // IAMBufferNegotiation (queried by Zoom / WebRTC / OBS before allocator negotiation)
    HRESULT STDMETHODCALLTYPE SuggestAllocatorProperties(const ALLOCATOR_PROPERTIES* pprop) override {
        if (!pprop) return E_POINTER;
        std::lock_guard<std::recursive_mutex> lock(mu_);
        if (connectedPin_) return VFW_E_ALREADY_CONNECTED;
        suggestedAllocProps_ = *pprop;
        hasSuggestedAllocProps_ = true;
        VCamLog("Slot %d SuggestAllocatorProperties (%ld,%ld,%ld,%ld)",
                slot_, pprop->cBuffers, pprop->cbBuffer, pprop->cbAlign, pprop->cbPrefix);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetAllocatorProperties(ALLOCATOR_PROPERTIES* pprop) override {
        if (!pprop) return E_POINTER;
        std::lock_guard<std::recursive_mutex> lock(mu_);
        if (!connectedPin_) return E_UNEXPECTED;
        *pprop = negotiatedAllocProps_;
        return S_OK;
    }

private:
    void ApplyFormatFromMediaType(const AM_MEDIA_TYPE* pmt) {
        if (!pmt) return;
        PixFmt fmt{};
        if (ParseSubtype(pmt->subtype, fmt)) pixFmt_ = fmt;
        const BITMAPINFOHEADER* bih = nullptr;
        REFERENCE_TIME avgTime = 0;
        if (pmt->formattype == FORMAT_VideoInfo && pmt->pbFormat && pmt->cbFormat >= sizeof(VIDEOINFOHEADER)) {
            const auto* pvi = reinterpret_cast<const VIDEOINFOHEADER*>(pmt->pbFormat);
            bih = &pvi->bmiHeader;
            avgTime = pvi->AvgTimePerFrame;
        } else if (pmt->formattype == FORMAT_VideoInfo2 && pmt->pbFormat && pmt->cbFormat >= sizeof(VIDEOINFOHEADER2)) {
            const auto* pvi2 = reinterpret_cast<const VIDEOINFOHEADER2*>(pmt->pbFormat);
            bih = &pvi2->bmiHeader;
            avgTime = pvi2->AvgTimePerFrame;
        }
        if (bih) {
            width_ = static_cast<uint32_t>(std::max<LONG>(16, bih->biWidth));
            height_ = static_cast<uint32_t>(std::max<LONG>(16, std::abs(bih->biHeight)));
            topDownRgb_ = (bih->biHeight < 0);
        }
        if (avgTime > 0) {
            fps_ = static_cast<uint32_t>(std::clamp<REFERENCE_TIME>(10000000LL / avgTime, 10, 60));
        }
    }

    void StreamLoop() {
        const HRESULT coHr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        IMemAllocator* pAlloc = nullptr;
        IMemInputPin* pMemIn = nullptr;
        IReferenceClock* pClock = nullptr;
        uint32_t w = 1280, h = 720, fps = 30;
        PixFmt fmt = PixFmt::YUY2;
        bool topDownRgb = false;
        {
            std::lock_guard<std::recursive_mutex> lock(mu_);
            pAlloc = allocator_;
            pMemIn = memInputPin_;
            pClock = streamClock_;
            if (pAlloc) pAlloc->AddRef();
            if (pMemIn) pMemIn->AddRef();
            if (pClock) pClock->AddRef();
            w = width_; h = height_; fps = fps_; fmt = pixFmt_; topDownRgb = topDownRgb_;
        }
        if (!pAlloc || !pMemIn) {
            VCamLog("Slot %d StreamLoop aborted (missing alloc/memIn)", slot_);
            if (pAlloc) pAlloc->Release();
            if (pMemIn) pMemIn->Release();
            if (pClock) pClock->Release();
            if (SUCCEEDED(coHr)) CoUninitialize();
            return;
        }

        const DWORD frameMs = std::max<DWORD>(16, 1000 / std::max<uint32_t>(1, fps));
        const REFERENCE_TIME frameRt = 10000000LL / std::max<uint32_t>(1, fps);
        const DWORD bytesNeeded = CalcSampleSize(w, h, fmt);
        REFERENCE_TIME lastEndRt = 0;
        uint64_t tick = 0;
        int consecutiveFailures = 0;
        bool loggedGetBufErr = false;
        bool loggedSizeErr = false;
        bool loggedSFalse = false;

        while (running_.load()) {
            const DWORD t0 = GetTickCount();
            IMediaSample* pSample = nullptr;
            HRESULT hr = pAlloc->GetBuffer(&pSample, nullptr, nullptr, 0);
            if (FAILED(hr) || !pSample) {
                if (!running_.load()) break;
                if (!loggedGetBufErr) {
                    VCamLog("Slot %d GetBuffer failed hr=0x%08lX", slot_, hr);
                    loggedGetBufErr = true;
                }
                Sleep(4);
                continue;
            }

            BYTE* pData = nullptr;
            const HRESULT ptrHr = pSample->GetPointer(&pData);
            const long sampleSize = pSample->GetSize();
            if (SUCCEEDED(ptrHr) && pData && sampleSize >= static_cast<long>(bytesNeeded)) {
                reader_.FillFrame(pData, w, h, fmt, topDownRgb, tick);
                pSample->SetActualDataLength(static_cast<long>(bytesNeeded));

                REFERENCE_TIME start = lastEndRt;
                if (pClock) {
                    REFERENCE_TIME now = 0;
                    if (SUCCEEDED(pClock->GetTime(&now)) && now >= tStart_) {
                        const REFERENCE_TIME clockStart = now - tStart_ + streamOffset_;
                        // Strictly monotonic timestamps; avoid massive jumps if clock epoch differs
                        if (clockStart >= lastEndRt && (lastEndRt == 0 || (clockStart - lastEndRt) < 50000000LL)) {
                            start = clockStart;
                        }
                    }
                }
                REFERENCE_TIME end = start + frameRt;
                LONGLONG mediaStart = static_cast<LONGLONG>(tick);
                LONGLONG mediaEnd = mediaStart + 1;
                pSample->SetTime(&start, &end);
                pSample->SetMediaTime(&mediaStart, &mediaEnd);
                pSample->SetSyncPoint(TRUE);
                pSample->SetPreroll(FALSE);
                pSample->SetDiscontinuity(tick == 0 ? TRUE : FALSE);
                lastEndRt = end;

                hr = pMemIn->Receive(pSample);
                if (tick == 0) {
                    VCamLog("Slot %d first frame pushed hr=0x%08lX bytes=%lu", slot_, hr, bytesNeeded);
                } else if (tick == 30) {
                    VCamLog("Slot %d reached 30 frames (last hr=0x%08lX)", slot_, hr);
                }

                if (hr == S_FALSE) {
                    // DirectShow allows S_FALSE during cueing/state transitions; keep streaming!
                    consecutiveFailures = 0;
                    if (!loggedSFalse) {
                        VCamLog("Slot %d Receive returned S_FALSE (tick=%llu) — continuing", slot_,
                                static_cast<unsigned long long>(tick));
                        loggedSFalse = true;
                    }
                } else if (FAILED(hr)) {
                    ++consecutiveFailures;
                    VCamLog("Slot %d Receive FAILED hr=0x%08lX (tick=%llu fail=%d)", slot_, hr,
                            static_cast<unsigned long long>(tick), consecutiveFailures);
                    if (!running_.load() || consecutiveFailures >= 5) {
                        pSample->Release();
                        break;
                    }
                    Sleep(10);
                } else {
                    consecutiveFailures = 0;
                }
            } else if (!loggedSizeErr) {
                VCamLog("Slot %d Sample invalid ptrHr=0x%08lX sampleSize=%ld need=%lu",
                        slot_, ptrHr, sampleSize, bytesNeeded);
                loggedSizeErr = true;
            }
            pSample->Release();
            ++tick;
            const DWORD elapsed = GetTickCount() - t0;
            if (elapsed < frameMs) Sleep(frameMs - elapsed);
        }

        if (pClock) pClock->Release();
        pAlloc->Release();
        pMemIn->Release();
        if (SUCCEEDED(coHr)) CoUninitialize();
    }

    std::atomic<long> ref_;
    GendevCameraFilter* filter_;
    int slot_;
    SharedFrameReader reader_;
    std::recursive_mutex mu_;
    IPin* connectedPin_ = nullptr;
    IMemInputPin* memInputPin_ = nullptr;
    IMemAllocator* allocator_ = nullptr;
    IReferenceClock* streamClock_ = nullptr;
    REFERENCE_TIME tStart_ = 0;
    REFERENCE_TIME streamOffset_ = 0;
    AM_MEDIA_TYPE currentMt_{};
    ALLOCATOR_PROPERTIES suggestedAllocProps_{};
    bool hasSuggestedAllocProps_ = false;
    ALLOCATOR_PROPERTIES negotiatedAllocProps_{};
    GUID seenPinGuids_[24]{};
    int seenPinGuidCount_ = 0;
    uint32_t width_ = 1280;
    uint32_t height_ = 720;
    uint32_t fps_ = 30;
    PixFmt pixFmt_ = PixFmt::YUY2;
    bool topDownRgb_ = false;
    std::atomic<bool> running_{false};
    std::thread streamThread_;
};

// --- DirectShow Filter (IBaseFilter + IAMFilterMiscFlags) ---
class GendevCameraFilter final : public IBaseFilter, public IAMFilterMiscFlags {
public:
    explicit GendevCameraFilter(int slot)
        : ref_(1), slot_(slot), clsid_(kSlotClsids[slot - 1]), state_(State_Stopped) {
        g_dllRefCount++;
        pin_ = new GendevCapturePin(this, slot);
        VCamLog("[VCam v3-zoom] Created Filter instance for slot %d host=%ls bits=%zu",
                slot, GetHostProcessExe().c_str(), sizeof(void*) * 8);
    }
    ~GendevCameraFilter() {
        if (pin_) { pin_->StopStreaming(); pin_->Release(); pin_ = nullptr; }
        if (graph_) { graph_->Release(); graph_ = nullptr; }
        if (clock_) { clock_->Release(); clock_ = nullptr; }
        g_dllRefCount--;
    }

    // IUnknown
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == IID_IPersist ||
            riid == IID_IMediaFilter || riid == IID_IBaseFilter) {
            *ppv = static_cast<IBaseFilter*>(this);
        } else if (riid == IID_IAMFilterMiscFlags) {
            *ppv = static_cast<IAMFilterMiscFlags*>(this);
        } else {
            if (RecordSeenGuid(seenFilterGuids_, seenFilterGuidCount_, 24, riid)) {
                VCamLog("Slot %d Filter QueryInterface E_NOINTERFACE %ls", slot_, GuidToWString(riid).c_str());
            }
            *ppv = nullptr;
            return E_NOINTERFACE;
        }
        AddRef();
        return S_OK;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return static_cast<ULONG>(++ref_); }
    ULONG STDMETHODCALLTYPE Release() override {
        long r = --ref_;
        if (r == 0) delete this;
        return static_cast<ULONG>(r);
    }

    // IAMFilterMiscFlags — CRITICAL for Zoom/OBS to treat this as a live capture source
    ULONG STDMETHODCALLTYPE GetMiscFlags() override {
        return AM_FILTER_MISC_FLAGS_IS_SOURCE;
    }

    // IPersist
    HRESULT STDMETHODCALLTYPE GetClassID(CLSID* pClsID) override {
        if (!pClsID) return E_POINTER;
        *pClsID = clsid_;
        return S_OK;
    }

    // IMediaFilter
    HRESULT STDMETHODCALLTYPE Stop() override {
        VCamLog("Slot %d Filter::Stop()", slot_);
        state_ = State_Stopped;
        if (pin_) pin_->StopStreaming();
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE Pause() override {
        VCamLog("Slot %d Filter::Pause()", slot_);
        state_ = State_Paused;
        if (pin_) pin_->PrepareAllocator();
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE Run(REFERENCE_TIME tStart) override {
        VCamLog("Slot %d Filter::Run(tStart=%lld)", slot_, static_cast<long long>(tStart));
        state_ = State_Running;
        IReferenceClock* c = nullptr;
        {
            std::lock_guard<std::recursive_mutex> lock(mu_);
            c = clock_;
            if (c) c->AddRef();
        }
        if (pin_) pin_->StartStreaming(tStart, c);
        if (c) c->Release();
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetState(DWORD, FILTER_STATE* State) override {
        if (!State) return E_POINTER;
        *State = state_;
        // Live capture filters MUST return VFW_S_CANT_CUE while paused
        return (state_ == State_Paused) ? VFW_S_CANT_CUE : S_OK;
    }
    HRESULT STDMETHODCALLTYPE SetSyncSource(IReferenceClock* pClock) override {
        std::lock_guard<std::recursive_mutex> lock(mu_);
        if (clock_) clock_->Release();
        clock_ = pClock;
        if (clock_) clock_->AddRef();
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetSyncSource(IReferenceClock** pClock) override {
        if (!pClock) return E_POINTER;
        std::lock_guard<std::recursive_mutex> lock(mu_);
        *pClock = clock_;
        if (clock_) clock_->AddRef();
        return S_OK;
    }

    // IBaseFilter
    HRESULT STDMETHODCALLTYPE EnumPins(IEnumPins** ppEnum) override {
        if (!ppEnum) return E_POINTER;
        *ppEnum = new GendevEnumPins(pin_);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE FindPin(LPCWSTR Id, IPin** ppPin) override {
        if (!ppPin || !Id) return E_POINTER;
        if (wcscmp(Id, L"Capture") == 0 && pin_) {
            *ppPin = pin_;
            pin_->AddRef();
            return S_OK;
        }
        *ppPin = nullptr;
        return VFW_E_NOT_FOUND;
    }
    HRESULT STDMETHODCALLTYPE QueryFilterInfo(FILTER_INFO* pInfo) override {
        if (!pInfo) return E_POINTER;
        std::lock_guard<std::recursive_mutex> lock(mu_);
        wcscpy_s(pInfo->achName, 128, filterName_.c_str());
        pInfo->pGraph = graph_;
        if (graph_) graph_->AddRef();
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE JoinFilterGraph(IFilterGraph* pGraph, LPCWSTR pName) override {
        std::lock_guard<std::recursive_mutex> lock(mu_);
        if (graph_) graph_->Release();
        graph_ = pGraph;
        if (graph_) graph_->AddRef();
        filterName_ = pName ? pName : SlotName(slot_);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE QueryVendorInfo(LPWSTR* pVendorInfo) override {
        if (!pVendorInfo) return E_POINTER;
        const wchar_t* vendor = L"Gendev Webcam Open Source";
        const size_t bytes = (wcslen(vendor) + 1) * sizeof(wchar_t);
        *pVendorInfo = reinterpret_cast<LPWSTR>(CoTaskMemAlloc(bytes));
        if (!*pVendorInfo) return E_OUTOFMEMORY;
        wcscpy_s(*pVendorInfo, wcslen(vendor) + 1, vendor);
        return S_OK;
    }

private:
    std::atomic<long> ref_;
    int slot_;
    CLSID clsid_;
    FILTER_STATE state_;
    std::recursive_mutex mu_;
    IFilterGraph* graph_ = nullptr;
    IReferenceClock* clock_ = nullptr;
    GendevCapturePin* pin_ = nullptr;
    std::wstring filterName_;
    GUID seenFilterGuids_[24]{};
    int seenFilterGuidCount_ = 0;
};

HRESULT STDMETHODCALLTYPE GendevCapturePin::QueryPinInfo(PIN_INFO* pInfo) {
    if (!pInfo) return E_POINTER;
    pInfo->pFilter = filter_;
    if (filter_) filter_->AddRef();
    pInfo->dir = PINDIR_OUTPUT;
    wcscpy_s(pInfo->achName, 128, L"Capture");
    return S_OK;
}

// --- IClassFactory ---
class GendevClassFactory final : public IClassFactory {
public:
    explicit GendevClassFactory(int slot) : ref_(1), slot_(slot) { g_dllRefCount++; }
    ~GendevClassFactory() { g_dllRefCount--; }

    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == IID_IClassFactory) {
            *ppv = static_cast<IClassFactory*>(this);
            AddRef();
            return S_OK;
        }
        *ppv = nullptr;
        return E_NOINTERFACE;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return static_cast<ULONG>(++ref_); }
    ULONG STDMETHODCALLTYPE Release() override {
        long r = --ref_;
        if (r == 0) delete this;
        return static_cast<ULONG>(r);
    }
    HRESULT STDMETHODCALLTYPE CreateInstance(IUnknown* pUnkOuter, REFIID riid, void** ppv) override {
        if (pUnkOuter) return CLASS_E_NOAGGREGATION;
        if (!ppv) return E_POINTER;
        auto* filter = new GendevCameraFilter(slot_);
        HRESULT hr = filter->QueryInterface(riid, ppv);
        filter->Release();
        return hr;
    }
    HRESULT STDMETHODCALLTYPE LockServer(BOOL fLock) override {
        if (fLock) g_dllRefCount++; else g_dllRefCount--;
        return S_OK;
    }

private:
    std::atomic<long> ref_;
    int slot_;
};

bool WriteRegString(HKEY root, const std::wstring& subKey, const wchar_t* valueName, const std::wstring& data) {
    HKEY hKey = nullptr;
    if (RegCreateKeyExW(root, subKey.c_str(), 0, nullptr, 0, KEY_WRITE, nullptr, &hKey, nullptr) != ERROR_SUCCESS)
        return false;
    const DWORD bytes = static_cast<DWORD>((data.size() + 1) * sizeof(wchar_t));
    const LSTATUS st = RegSetValueExW(hKey, valueName, 0, REG_SZ, reinterpret_cast<const BYTE*>(data.c_str()), bytes);
    RegCloseKey(hKey);
    return st == ERROR_SUCCESS;
}

HRESULT RegisterSingleSlot(int slot, const std::wstring& dllPath) {
    const std::wstring clsidStr = GuidToWString(kSlotClsids[slot - 1]);
    const std::wstring friendly = SlotName(slot);
    const std::wstring clsidKey = L"CLSID\\" + clsidStr;
    const std::wstring inprocKey = clsidKey + L"\\InprocServer32";

    if (!WriteRegString(HKEY_CLASSES_ROOT, clsidKey, nullptr, friendly)) return SELFREG_E_CLASS;
    if (!WriteRegString(HKEY_CLASSES_ROOT, inprocKey, nullptr, dllPath)) return SELFREG_E_CLASS;
    WriteRegString(HKEY_CLASSES_ROOT, inprocKey, L"ThreadingModel", L"Both");

    IFilterMapper2* mapper = nullptr;
    HRESULT hr = CoCreateInstance(CLSID_FilterMapper2, nullptr, CLSCTX_INPROC_SERVER,
                                  IID_IFilterMapper2, reinterpret_cast<void**>(&mapper));
    if (SUCCEEDED(hr) && mapper) {
        const REGPINTYPES pinTypes[] = {
            { &MEDIATYPE_Video, &MEDIASUBTYPE_YUY2 },
            { &MEDIATYPE_Video, &GENDEV_MEDIASUBTYPE_NV12 },
            { &MEDIATYPE_Video, &MEDIASUBTYPE_RGB24 },
            { &MEDIATYPE_Video, &MEDIASUBTYPE_RGB32 },
        };
        const REGFILTERPINS2 pinDesc = {
            REG_PINFLAG_B_OUTPUT, 1, 4, pinTypes, 0, nullptr, &PIN_CATEGORY_CAPTURE
        };
        REGFILTER2 rf2{};
        rf2.dwVersion = 2;
        rf2.dwMerit = MERIT_DO_NOT_USE;
        rf2.cPins2 = 1;
        rf2.rgPins2 = &pinDesc;

        // Clear any stale FilterData blob before registering fresh capabilities
        mapper->UnregisterFilter(&CLSID_VideoInputDeviceCategory, friendly.c_str(), kSlotClsids[slot - 1]);

        IMoniker* pMoniker = nullptr;
        hr = mapper->RegisterFilter(
            kSlotClsids[slot - 1],
            friendly.c_str(),
            &pMoniker,
            &CLSID_VideoInputDeviceCategory,
            friendly.c_str(),
            &rf2);

        // Write distinct DevicePath, FriendlyName & Description into PropertyBag (critical for Zoom/Chromium/Meet)
        if (SUCCEEDED(hr) && pMoniker) {
            IPropertyBag* pBag = nullptr;
            if (SUCCEEDED(pMoniker->BindToStorage(nullptr, nullptr, IID_IPropertyBag, reinterpret_cast<void**>(&pBag))) && pBag) {
                VARIANT var{};
                var.vt = VT_BSTR;
                std::wstring devPath = L"gendevcam://slot/" + std::to_wstring(slot);
                var.bstrVal = SysAllocString(devPath.c_str());
                pBag->Write(L"DevicePath", &var);
                SysFreeString(var.bstrVal);

                var.bstrVal = SysAllocString(friendly.c_str());
                pBag->Write(L"FriendlyName", &var);
                pBag->Write(L"Description", &var);
                SysFreeString(var.bstrVal);
                pBag->Release();
            }
            pMoniker->Release();
        }
        mapper->Release();
    }
    VCamLog("RegisterSingleSlot(%d) hr=0x%08lX", slot, hr);
    return hr;
}

void UnregisterSingleSlot(int slot) {
    IFilterMapper2* mapper = nullptr;
    if (SUCCEEDED(CoCreateInstance(CLSID_FilterMapper2, nullptr, CLSCTX_INPROC_SERVER,
                                   IID_IFilterMapper2, reinterpret_cast<void**>(&mapper))) && mapper) {
        mapper->UnregisterFilter(&CLSID_VideoInputDeviceCategory, SlotName(slot).c_str(), kSlotClsids[slot - 1]);
        mapper->Release();
    }
    const std::wstring clsidStr = GuidToWString(kSlotClsids[slot - 1]);
    RegDeleteTreeW(HKEY_CLASSES_ROOT, (L"CLSID\\" + clsidStr).c_str());
}

} // namespace

BOOL APIENTRY DllMain(HMODULE hModule, DWORD ul_reason_for_call, LPVOID) {
    if (ul_reason_for_call == DLL_PROCESS_ATTACH) {
        g_hInstance = hModule;
        DisableThreadLibraryCalls(hModule);
    }
    return TRUE;
}

extern "C" HRESULT STDAPICALLTYPE DllCanUnloadNow() {
    return g_dllRefCount.load() == 0 ? S_OK : S_FALSE;
}

extern "C" HRESULT STDAPICALLTYPE DllGetClassObject(REFCLSID rclsid, REFIID riid, LPVOID* ppv) {
    if (!ppv) return E_POINTER;
    *ppv = nullptr;
    for (int slot = 1; slot <= 8; ++slot) {
        if (rclsid == kSlotClsids[slot - 1]) {
            auto* factory = new GendevClassFactory(slot);
            HRESULT hr = factory->QueryInterface(riid, ppv);
            factory->Release();
            return hr;
        }
    }
    return CLASS_E_CLASSNOTAVAILABLE;
}

extern "C" HRESULT STDAPICALLTYPE DllRegisterServer() {
    wchar_t pathBuf[MAX_PATH]{};
    GetModuleFileNameW(g_hInstance, pathBuf, MAX_PATH);
    std::wstring dllPath(pathBuf);
    VCamLog("[VCam v3-zoom] DllRegisterServer path=%ls bits=%zu", dllPath.c_str(), sizeof(void*) * 8);

    HRESULT coHr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    HRESULT lastHr = S_OK;
    for (int slot = 1; slot <= kSlotCount; ++slot) {
        HRESULT hr = RegisterSingleSlot(slot, dllPath);
        if (FAILED(hr)) lastHr = hr;
    }
    if (SUCCEEDED(coHr)) CoUninitialize();
    return lastHr;
}

extern "C" HRESULT STDAPICALLTYPE DllUnregisterServer() {
    HRESULT coHr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    for (int slot = 1; slot <= 8; ++slot) {
        UnregisterSingleSlot(slot);
    }
    if (SUCCEEDED(coHr)) CoUninitialize();
    return S_OK;
}

#endif // _WIN32
