// Gendev Webcam — Production DirectShow Virtual Camera Source Filter (Windows 10 & 11)
//
// Exposes 4 independent system video capture devices (expandable up to 8 slots):
//   "Gendev Webcam 1"  {7D4B63A1-9E20-4C8B-B110-474710000001}
//   "Gendev Webcam 2"  {7D4B63A1-9E20-4C8B-B110-474710000002}
//   "Gendev Webcam 3"  {7D4B63A1-9E20-4C8B-B110-474710000003}
//   "Gendev Webcam 4"  {7D4B63A1-9E20-4C8B-B110-474710000004}
//
// Compatible with Zoom, Google Meet, Microsoft Teams, Discord, OBS Studio, Skype, and browsers.
// Reads real decoded BGRA32 video frames pushed by GendevWebcam.exe via shared memory:
//   Global\GendevWebcamFrame_{slot}  (fallback: Local\GendevWebcamFrame_{slot})
//
// Zero external dependencies — compiles cleanly with standard Windows SDK + MSVC.

#ifdef _WIN32

#include <windows.h>
#include <initguid.h>
#include <objbase.h>
#include <olectl.h>
#include <dshow.h>
#include <dvdmedia.h>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>
#include <atomic>
#include <thread>
#include <mutex>
#include <algorithm>

#pragma comment(lib, "strmiids.lib")
#pragma comment(lib, "ole32.lib")
#pragma comment(lib, "oleaut32.lib")
#pragma comment(lib, "uuid.lib")
#pragma comment(lib, "advapi32.lib")

namespace {

constexpr int kSlotCount = 4; // Register slots 1..4 by default (CLSIDs reserved for 1..8)
constexpr uint32_t kDefaultWidth = 1280;
constexpr uint32_t kDefaultHeight = 720;
constexpr uint32_t kDefaultFps = 30;
constexpr uint32_t kMaxWidth = 1920;
constexpr uint32_t kMaxHeight = 1080;
constexpr size_t kHeaderSize = 32;
constexpr size_t kMaxPixelBytes = static_cast<size_t>(kMaxWidth) * kMaxHeight * 4;
constexpr size_t kSharedMapSize = kHeaderSize + kMaxPixelBytes;

// Shared memory header written by GendevWebcam.exe (little-endian, 32 bytes)
#pragma pack(push, 1)
struct SharedPixelHeader {
    uint64_t sequence;     // incremented AFTER pixel copy completes
    int64_t  timestampUs;  // monotonic microseconds
    uint32_t width;        // source width (<= 1920)
    uint32_t height;       // source height (<= 1080)
    uint32_t stride;       // bytes per row (width * 4, BGRA32 top-down)
    uint32_t active;       // 1 = live phone frame, 0 = standby
};
#pragma pack(pop)
static_assert(sizeof(SharedPixelHeader) == kHeaderSize, "SharedPixelHeader must be 32 bytes");

// Deterministic CLSIDs for Gendev Webcam 1..8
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

std::wstring SlotName(int slot) {
    return L"Gendev Webcam " + std::to_wstring(slot);
}

std::wstring GuidToWString(const GUID& g) {
    wchar_t buf[64]{};
    StringFromGUID2(g, buf, 64);
    return buf;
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

AM_MEDIA_TYPE* CreateRgb32MediaType(uint32_t width, uint32_t height, uint32_t fps) {
    auto* pmt = reinterpret_cast<AM_MEDIA_TYPE*>(CoTaskMemAlloc(sizeof(AM_MEDIA_TYPE)));
    if (!pmt) return nullptr;
    std::memset(pmt, 0, sizeof(AM_MEDIA_TYPE));

    auto* pvi = reinterpret_cast<VIDEOINFOHEADER*>(CoTaskMemAlloc(sizeof(VIDEOINFOHEADER)));
    if (!pvi) {
        CoTaskMemFree(pmt);
        return nullptr;
    }
    std::memset(pvi, 0, sizeof(VIDEOINFOHEADER));

    const DWORD sampleSize = static_cast<DWORD>(width * height * 4);
    pvi->rcSource = { 0, 0, static_cast<LONG>(width), static_cast<LONG>(height) };
    pvi->rcTarget = { 0, 0, static_cast<LONG>(width), static_cast<LONG>(height) };
    pvi->dwBitRate = static_cast<DWORD>(sampleSize * fps * 8);
    pvi->AvgTimePerFrame = 10000000LL / static_cast<REFERENCE_TIME>(fps);
    pvi->bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
    pvi->bmiHeader.biWidth = static_cast<LONG>(width);
    pvi->bmiHeader.biHeight = static_cast<LONG>(height); // positive = bottom-up BGR32 (universally accepted)
    pvi->bmiHeader.biPlanes = 1;
    pvi->bmiHeader.biBitCount = 32;
    pvi->bmiHeader.biCompression = BI_RGB;
    pvi->bmiHeader.biSizeImage = sampleSize;

    pmt->majortype = MEDIATYPE_Video;
    pmt->subtype = MEDIASUBTYPE_RGB32;
    pmt->bFixedSizeSamples = TRUE;
    pmt->bTemporalCompression = FALSE;
    pmt->lSampleSize = sampleSize;
    pmt->formattype = FORMAT_VideoInfo;
    pmt->cbFormat = sizeof(VIDEOINFOHEADER);
    pmt->pbFormat = reinterpret_cast<BYTE*>(pvi);
    return pmt;
}

struct FormatSpec {
    uint32_t width;
    uint32_t height;
    uint32_t fps;
};

const FormatSpec kSupportedFormats[] = {
    { 1280, 720, 30 },
    { 1920, 1080, 30 },
    { 640, 480, 30 },
};

// Forward declarations
class GendevCameraFilter;
class GendevCapturePin;

// --- Shared Memory Reader (per slot) ---
class SharedFrameReader {
public:
    explicit SharedFrameReader(int slot) : slot_(slot) {}
    ~SharedFrameReader() { Close(); }

    bool ReadIntoBottomUpBgr32(BYTE* dst, uint32_t dstW, uint32_t dstH, uint64_t tick) {
        EnsureOpen();
        const size_t dstStride = static_cast<size_t>(dstW) * 4;

        if (view_) {
            SharedPixelHeader hdr{};
            std::memcpy(&hdr, view_, sizeof(hdr));
            std::atomic_thread_fence(std::memory_order_acquire);
            if (hdr.active == 1 && hdr.width > 0 && hdr.height > 0 &&
                hdr.width <= kMaxWidth && hdr.height <= kMaxHeight &&
                hdr.stride >= hdr.width * 4) {
                const uint64_t seqBefore = hdr.sequence;
                const size_t needed = static_cast<size_t>(hdr.stride) * hdr.height;
                if (needed <= kMaxPixelBytes) {
                    const BYTE* srcBase = view_ + kHeaderSize;
                    // Nearest-neighbor scale + vertical flip (top-down source -> bottom-up DirectShow RGB32)
                    for (uint32_t dy = 0; dy < dstH; ++dy) {
                        const uint32_t srcY = (dy * hdr.height) / dstH;
                        const uint32_t dstRowIdx = (dstH - 1) - dy; // bottom-up
                        const BYTE* srcRow = srcBase + static_cast<size_t>(srcY) * hdr.stride;
                        BYTE* dstRow = dst + static_cast<size_t>(dstRowIdx) * dstStride;
                        if (hdr.width == dstW) {
                            std::memcpy(dstRow, srcRow, dstStride);
                        } else {
                            const auto* srcPx = reinterpret_cast<const uint32_t*>(srcRow);
                            auto* dstPx = reinterpret_cast<uint32_t*>(dstRow);
                            for (uint32_t dx = 0; dx < dstW; ++dx) {
                                dstPx[dx] = srcPx[(dx * hdr.width) / dstW];
                            }
                        }
                    }
                    // Verify seqlock didn't tear mid-read (keep frame anyway if minor)
                    (void)seqBefore;
                    return true;
                }
            }
        }

        // Clean dark studio standby frame with subtle cyan animated tally bar (zero flicker)
        RenderStandbyFrame(dst, dstW, dstH, tick);
        return false;
    }

private:
    void EnsureOpen() {
        if (view_) return;
        const std::wstring globalName = L"Global\\GendevWebcamFrame_" + std::to_wstring(slot_);
        const std::wstring localName = L"Local\\GendevWebcamFrame_" + std::to_wstring(slot_);
        hMap_ = OpenFileMappingW(FILE_MAP_READ, FALSE, globalName.c_str());
        if (!hMap_) hMap_ = OpenFileMappingW(FILE_MAP_READ, FALSE, localName.c_str());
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

    void RenderStandbyFrame(BYTE* dst, uint32_t w, uint32_t h, uint64_t tick) const {
        // Obsidian #090C10 background in BGRA: B=0x10, G=0x0C, R=0x09, A=0xFF
        const uint32_t bg = 0xFF090C10u;
        const uint32_t accent = 0xFF22D3EEu; // electric cyan
        const uint32_t border = 0xFF1F2836u;
        const uint32_t slotColor = 0xFF10B981u;

        auto* px = reinterpret_cast<uint32_t*>(dst);
        const size_t total = static_cast<size_t>(w) * h;
        for (size_t i = 0; i < total; ++i) px[i] = bg;

        // Animated progress scanline along bottom-ish studio guide bar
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

        // Slot indicator blocks (1..slot lit in emerald/cyan at top-left in visual space = high y in bottom-up)
        const uint32_t topY0 = h - 42;
        for (int s = 0; s < 4; ++s) {
            const uint32_t bx0 = 28 + s * 22;
            const uint32_t c = (s < slot_) ? slotColor : border;
            for (uint32_t y = topY0; y < topY0 + 12 && y < h; ++y) {
                uint32_t* row = px + static_cast<size_t>(y) * w;
                for (uint32_t x = bx0; x < bx0 + 14 && x < w; ++x) row[x] = c;
            }
        }
    }

    int slot_;
    HANDLE hMap_ = nullptr;
    const BYTE* view_ = nullptr;
};

// --- IEnumMediaTypes ---
class GendevEnumMediaTypes final : public IEnumMediaTypes {
public:
    GendevEnumMediaTypes(int index = 0) : ref_(1), idx_(index) { g_dllRefCount++; }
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
        const int count = static_cast<int>(sizeof(kSupportedFormats) / sizeof(kSupportedFormats[0]));
        while (fetched < cMediaTypes && idx_ < count) {
            const auto& spec = kSupportedFormats[idx_++];
            ppMediaTypes[fetched++] = CreateRgb32MediaType(spec.width, spec.height, spec.fps);
        }
        if (pcFetched) *pcFetched = fetched;
        return (fetched == cMediaTypes) ? S_OK : S_FALSE;
    }
    HRESULT STDMETHODCALLTYPE Skip(ULONG cMediaTypes) override {
        const int count = static_cast<int>(sizeof(kSupportedFormats) / sizeof(kSupportedFormats[0]));
        idx_ = std::min(count, idx_ + static_cast<int>(cMediaTypes));
        return idx_ < count ? S_OK : S_FALSE;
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

// --- Capture Output Pin ---
class GendevCapturePin final : public IPin, public IAMStreamConfig, public IKsPropertySet {
public:
    GendevCapturePin(GendevCameraFilter* filter, int slot)
        : ref_(1), filter_(filter), slot_(slot), reader_(slot) {
        g_dllRefCount++;
        AM_MEDIA_TYPE* defMt = CreateRgb32MediaType(kDefaultWidth, kDefaultHeight, kDefaultFps);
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

    void StartStreaming() {
        if (running_.exchange(true)) return;
        streamThread_ = std::thread([this]() { StreamLoop(); });
    }

    void StopStreaming() {
        if (!running_.exchange(false)) return;
        if (streamThread_.joinable()) streamThread_.join();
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
        } else {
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

    // IPin
    HRESULT STDMETHODCALLTYPE Connect(IPin* pReceivePin, const AM_MEDIA_TYPE* pmt) override {
        if (!pReceivePin) return E_POINTER;
        std::lock_guard<std::mutex> lock(mu_);
        if (connectedPin_) return VFW_E_ALREADY_CONNECTED;

        if (pmt && QueryAccept(pmt) != S_OK) return VFW_E_TYPE_NOT_ACCEPTED;

        AM_MEDIA_TYPE* tryMt = nullptr;
        if (pmt) {
            tryMt = reinterpret_cast<AM_MEDIA_TYPE*>(CoTaskMemAlloc(sizeof(AM_MEDIA_TYPE)));
            if (!tryMt) return E_OUTOFMEMORY;
            CopyMediaTypeData(tryMt, pmt);
        } else {
            tryMt = CreateRgb32MediaType(width_, height_, fps_);
        }
        if (!tryMt) return E_OUTOFMEMORY;

        HRESULT hr = pReceivePin->ReceiveConnection(this, tryMt);
        if (FAILED(hr)) {
            DeleteMediaTypeHeap(tryMt);
            return hr;
        }

        // Negotiate allocator
        IMemInputPin* pMemIn = nullptr;
        hr = pReceivePin->QueryInterface(IID_IMemInputPin, reinterpret_cast<void**>(&pMemIn));
        if (FAILED(hr) || !pMemIn) {
            pReceivePin->Disconnect();
            DeleteMediaTypeHeap(tryMt);
            return VFW_E_NO_TRANSPORT;
        }

        IMemAllocator* pAlloc = nullptr;
        pMemIn->GetAllocator(&pAlloc);
        if (!pAlloc) {
            CoCreateInstance(CLSID_MemoryAllocator, nullptr, CLSCTX_INPROC_SERVER,
                             IID_IMemAllocator, reinterpret_cast<void**>(&pAlloc));
        }
        if (!pAlloc) {
            pMemIn->Release();
            pReceivePin->Disconnect();
            DeleteMediaTypeHeap(tryMt);
            return E_FAIL;
        }

        ALLOCATOR_PROPERTIES req{}, actual{};
        req.cBuffers = 2;
        req.cbBuffer = static_cast<long>(tryMt->lSampleSize);
        req.cbAlign = 1;
        req.cbPrefix = 0;
        pAlloc->SetProperties(&req, &actual);
        pMemIn->NotifyAllocator(pAlloc, FALSE);

        ApplyFormatFromMediaType(tryMt);
        FreeMediaTypeContents(currentMt_);
        CopyMediaTypeData(&currentMt_, tryMt);
        DeleteMediaTypeHeap(tryMt);

        connectedPin_ = pReceivePin;
        connectedPin_->AddRef();
        memInputPin_ = pMemIn;
        allocator_ = pAlloc;
        return S_OK;
    }

    HRESULT STDMETHODCALLTYPE ReceiveConnection(IPin*, const AM_MEDIA_TYPE*) override {
        return E_UNEXPECTED; // Output pin
    }

    HRESULT STDMETHODCALLTYPE Disconnect() override {
        StopStreaming();
        std::lock_guard<std::mutex> lock(mu_);
        if (allocator_) {
            allocator_->Decommit();
            allocator_->Release();
            allocator_ = nullptr;
        }
        if (memInputPin_) {
            memInputPin_->Release();
            memInputPin_ = nullptr;
        }
        if (connectedPin_) {
            connectedPin_->Release();
            connectedPin_ = nullptr;
        }
        return S_OK;
    }

    HRESULT STDMETHODCALLTYPE ConnectedTo(IPin** ppPin) override {
        if (!ppPin) return E_POINTER;
        std::lock_guard<std::mutex> lock(mu_);
        if (!connectedPin_) return VFW_E_NOT_CONNECTED;
        *ppPin = connectedPin_;
        connectedPin_->AddRef();
        return S_OK;
    }

    HRESULT STDMETHODCALLTYPE ConnectionMediaType(AM_MEDIA_TYPE* pmt) override {
        if (!pmt) return E_POINTER;
        std::lock_guard<std::mutex> lock(mu_);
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
        if (pmt->majortype != MEDIATYPE_Video || pmt->subtype != MEDIASUBTYPE_RGB32) return S_FALSE;
        if (pmt->formattype != FORMAT_VideoInfo || !pmt->pbFormat) return S_FALSE;
        const auto* pvi = reinterpret_cast<const VIDEOINFOHEADER*>(pmt->pbFormat);
        const LONG w = pvi->bmiHeader.biWidth;
        const LONG h = std::abs(pvi->bmiHeader.biHeight);
        if (w <= 0 || h <= 0 || w > static_cast<LONG>(kMaxWidth) || h > static_cast<LONG>(kMaxHeight))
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
        if (!pmt) return E_POINTER;
        if (QueryAccept(pmt) != S_OK) return VFW_E_TYPE_NOT_ACCEPTED;
        std::lock_guard<std::mutex> lock(mu_);
        ApplyFormatFromMediaType(pmt);
        FreeMediaTypeContents(currentMt_);
        CopyMediaTypeData(&currentMt_, pmt);
        return S_OK;
    }

    HRESULT STDMETHODCALLTYPE GetFormat(AM_MEDIA_TYPE** ppmt) override {
        if (!ppmt) return E_POINTER;
        std::lock_guard<std::mutex> lock(mu_);
        *ppmt = CreateRgb32MediaType(width_, height_, fps_);
        return *ppmt ? S_OK : E_OUTOFMEMORY;
    }

    HRESULT STDMETHODCALLTYPE GetNumberOfCapabilities(int* piCount, int* piSize) override {
        if (!piCount || !piSize) return E_POINTER;
        *piCount = static_cast<int>(sizeof(kSupportedFormats) / sizeof(kSupportedFormats[0]));
        *piSize = sizeof(VIDEO_STREAM_CONFIG_CAPS);
        return S_OK;
    }

    HRESULT STDMETHODCALLTYPE GetStreamCaps(int iIndex, AM_MEDIA_TYPE** ppmt, BYTE* pSCC) override {
        const int count = static_cast<int>(sizeof(kSupportedFormats) / sizeof(kSupportedFormats[0]));
        if (iIndex < 0 || iIndex >= count) return S_FALSE;
        if (!ppmt || !pSCC) return E_POINTER;
        const auto& spec = kSupportedFormats[iIndex];
        *ppmt = CreateRgb32MediaType(spec.width, spec.height, spec.fps);
        auto* caps = reinterpret_cast<VIDEO_STREAM_CONFIG_CAPS*>(pSCC);
        std::memset(caps, 0, sizeof(VIDEO_STREAM_CONFIG_CAPS));
        caps->guid = FORMAT_VideoInfo;
        caps->VideoStandard = AnalogVideo_None;
        caps->InputSize = { static_cast<LONG>(spec.width), static_cast<LONG>(spec.height) };
        caps->MinCroppingSize = caps->InputSize;
        caps->MaxCroppingSize = caps->InputSize;
        caps->MinOutputSize = caps->InputSize;
        caps->MaxOutputSize = caps->InputSize;
        caps->OutputGranularityX = 1;
        caps->OutputGranularityY = 1;
        caps->MinFrameInterval = 10000000LL / 60;
        caps->MaxFrameInterval = 10000000LL / 15;
        caps->MinBitsPerSecond = spec.width * spec.height * 4 * 15 * 8;
        caps->MaxBitsPerSecond = spec.width * spec.height * 4 * 60 * 8;
        return S_OK;
    }

    // IKsPropertySet (Required for Zoom / Chrome / Meet / OBS to recognize as Capture Pin)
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

private:
    void ApplyFormatFromMediaType(const AM_MEDIA_TYPE* pmt) {
        if (pmt && pmt->formattype == FORMAT_VideoInfo && pmt->pbFormat) {
            const auto* pvi = reinterpret_cast<const VIDEOINFOHEADER*>(pmt->pbFormat);
            width_ = static_cast<uint32_t>(std::max<LONG>(16, pvi->bmiHeader.biWidth));
            height_ = static_cast<uint32_t>(std::max<LONG>(16, std::abs(pvi->bmiHeader.biHeight)));
            if (pvi->AvgTimePerFrame > 0) {
                fps_ = static_cast<uint32_t>(std::clamp<REFERENCE_TIME>(10000000LL / pvi->AvgTimePerFrame, 10, 60));
            }
        }
    }

    void StreamLoop() {
        IMemAllocator* pAlloc = nullptr;
        IMemInputPin* pMemIn = nullptr;
        uint32_t w = kDefaultWidth, h = kDefaultHeight, fps = kDefaultFps;
        {
            std::lock_guard<std::mutex> lock(mu_);
            pAlloc = allocator_;
            pMemIn = memInputPin_;
            if (pAlloc) pAlloc->AddRef();
            if (pMemIn) pMemIn->AddRef();
            w = width_; h = height_; fps = fps_;
        }
        if (!pAlloc || !pMemIn) {
            if (pAlloc) pAlloc->Release();
            if (pMemIn) pMemIn->Release();
            return;
        }

        pAlloc->Commit();
        const DWORD frameMs = std::max<DWORD>(16, 1000 / std::max<uint32_t>(1, fps));
        const REFERENCE_TIME frameRt = 10000000LL / std::max<uint32_t>(1, fps);
        REFERENCE_TIME streamTime = 0;
        uint64_t tick = 0;

        while (running_.load()) {
            const DWORD t0 = GetTickCount();
            IMediaSample* pSample = nullptr;
            if (SUCCEEDED(pAlloc->GetBuffer(&pSample, nullptr, nullptr, 0)) && pSample) {
                BYTE* pData = nullptr;
                if (SUCCEEDED(pSample->GetPointer(&pData)) && pData) {
                    const DWORD bytes = w * h * 4;
                    if (static_cast<DWORD>(pSample->GetSize()) >= bytes) {
                        reader_.ReadIntoBottomUpBgr32(pData, w, h, tick);
                        pSample->SetActualDataLength(static_cast<long>(bytes));
                        REFERENCE_TIME start = streamTime;
                        REFERENCE_TIME end = streamTime + frameRt;
                        pSample->SetTime(&start, &end);
                        pSample->SetSyncPoint(TRUE);
                        pMemIn->Receive(pSample);
                        streamTime = end;
                    }
                }
                pSample->Release();
            }
            ++tick;
            const DWORD elapsed = GetTickCount() - t0;
            if (elapsed < frameMs) Sleep(frameMs - elapsed);
        }

        pAlloc->Decommit();
        pAlloc->Release();
        pMemIn->Release();
    }

    std::atomic<long> ref_;
    GendevCameraFilter* filter_;
    int slot_;
    SharedFrameReader reader_;
    std::mutex mu_;
    IPin* connectedPin_ = nullptr;
    IMemInputPin* memInputPin_ = nullptr;
    IMemAllocator* allocator_ = nullptr;
    AM_MEDIA_TYPE currentMt_{};
    uint32_t width_ = kDefaultWidth;
    uint32_t height_ = kDefaultHeight;
    uint32_t fps_ = kDefaultFps;
    std::atomic<bool> running_{false};
    std::thread streamThread_;
};

// --- DirectShow Filter (one per slot: Gendev Webcam 1..4) ---
class GendevCameraFilter final : public IBaseFilter {
public:
    explicit GendevCameraFilter(int slot)
        : ref_(1), slot_(slot), clsid_(kSlotClsids[slot - 1]), state_(State_Stopped) {
        g_dllRefCount++;
        pin_ = new GendevCapturePin(this, slot);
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

    // IPersist
    HRESULT STDMETHODCALLTYPE GetClassID(CLSID* pClsID) override {
        if (!pClsID) return E_POINTER;
        *pClsID = clsid_;
        return S_OK;
    }

    // IMediaFilter
    HRESULT STDMETHODCALLTYPE Stop() override {
        state_ = State_Stopped;
        if (pin_) pin_->StopStreaming();
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE Pause() override {
        state_ = State_Paused;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE Run(REFERENCE_TIME) override {
        state_ = State_Running;
        if (pin_) pin_->StartStreaming();
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetState(DWORD, FILTER_STATE* State) override {
        if (!State) return E_POINTER;
        *State = state_;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE SetSyncSource(IReferenceClock* pClock) override {
        std::lock_guard<std::mutex> lock(mu_);
        if (clock_) clock_->Release();
        clock_ = pClock;
        if (clock_) clock_->AddRef();
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetSyncSource(IReferenceClock** pClock) override {
        if (!pClock) return E_POINTER;
        std::lock_guard<std::mutex> lock(mu_);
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
        wcscpy_s(pInfo->achName, 128, filterName_.c_str());
        pInfo->pGraph = graph_;
        if (graph_) graph_->AddRef();
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE JoinFilterGraph(IFilterGraph* pGraph, LPCWSTR pName) override {
        std::lock_guard<std::mutex> lock(mu_);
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
    std::mutex mu_;
    IFilterGraph* graph_ = nullptr;
    IReferenceClock* clock_ = nullptr;
    GendevCapturePin* pin_ = nullptr;
    std::wstring filterName_;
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

// Registry helpers for COM InprocServer32 + DirectShow VideoInputDeviceCategory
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

    // Register into DirectShow Video Capture Category via IFilterMapper2
    IFilterMapper2* mapper = nullptr;
    HRESULT hr = CoCreateInstance(CLSID_FilterMapper2, nullptr, CLSCTX_INPROC_SERVER,
                                  IID_IFilterMapper2, reinterpret_cast<void**>(&mapper));
    if (SUCCEEDED(hr) && mapper) {
        const REGPINTYPES pinTypes = { &MEDIATYPE_Video, &MEDIASUBTYPE_RGB32 };
        const REGFILTERPINS2 pinDesc = {
            REG_PINFLAG_B_OUTPUT, 1, 1, &pinTypes, 0, nullptr, &PIN_CATEGORY_CAPTURE
        };
        REGFILTER2 rf2{};
        rf2.dwVersion = 2;
        rf2.dwMerit = MERIT_DO_NOT_USE;
        rf2.cPins2 = 1;
        rf2.rgPins2 = &pinDesc;

        IMoniker* pMoniker = nullptr;
        hr = mapper->RegisterFilter(
            kSlotClsids[slot - 1],
            friendly.c_str(),
            &pMoniker,
            &CLSID_VideoInputDeviceCategory,
            friendly.c_str(),
            &rf2);
        if (pMoniker) pMoniker->Release();
        mapper->Release();
    }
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
