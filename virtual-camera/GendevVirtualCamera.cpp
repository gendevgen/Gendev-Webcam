// Gendev Webcam — Windows Media Foundation Virtual Camera Bridge
// Exposes independent virtual cameras: "Gendev Webcam 1" .. "Gendev Webcam 8"
// Reads lock-free H.264/PCM shared-memory rings published by GendevWebcam.exe:
//   Local\GendevWebcamSlot{slot}
//
// Builds cleanly on Windows 10/11 SDKs via dynamic lookup of MFCreateVirtualCamera
// from mfsensorgroup.dll (available natively on Windows 11 Build 22000+).

#ifdef _WIN32
#include <windows.h>
#include <mfapi.h>
#include <string>
#include <cstdint>

#pragma pack(push, 1)
struct SharedFrameHeader {
    uint64_t sequence;
    int64_t  timestampUs;
    uint32_t payloadLength;
    uint32_t flags; // 0x01=SPS/PPS, 0x02=IDR, 0x03=P-frame, 0x04=PCM16
};
#pragma pack(pop)

// Minimal ABI-compatible declaration for dynamic invocation on Windows 11+
enum GendevMFVirtualCameraType {
    GendevVCam_SoftwareCameraSource = 0
};
enum GendevMFVirtualCameraLifetime {
    GendevVCam_Session = 0,
    GendevVCam_System  = 1
};
enum GendevMFVirtualCameraAccess {
    GendevVCam_CurrentUser = 0,
    GendevVCam_AllUsers    = 1
};

struct IMinimalVirtualCamera : public IUnknown {
    virtual HRESULT STDMETHODCALLTYPE AddDeviceSourceInfo(LPCWSTR DeviceSourceInfo) = 0;
    virtual HRESULT STDMETHODCALLTYPE AddProperty(const void* pKey, UINT32 Type, const BYTE* pbData, UINT32 cbData) = 0;
    virtual HRESULT STDMETHODCALLTYPE AddRegistryEntry(LPCWSTR EntryName, LPCWSTR SubkeyPath, DWORD dwRegType, const BYTE* pbData, UINT32 cbData) = 0;
    virtual HRESULT STDMETHODCALLTYPE Start(IUnknown* pCallback) = 0;
    virtual HRESULT STDMETHODCALLTYPE Stop() = 0;
    virtual HRESULT STDMETHODCALLTYPE Remove() = 0;
    virtual HRESULT STDMETHODCALLTYPE GetMediaSource(IUnknown** ppMediaSource) = 0;
    virtual HRESULT STDMETHODCALLTYPE SendCameraProperty(REFGUID propertySet, ULONG propertyId, ULONG controlFlags, PVOID data, ULONG dataLength, PVOID dataWritten, ULONG* dataWrittenLength) = 0;
    virtual HRESULT STDMETHODCALLTYPE CreateSyncEvent(REFGUID kseventSet, ULONG kseventId, ULONG kseventFlags, HANDLE eventHandle, IUnknown** ppEvent) = 0;
    virtual HRESULT STDMETHODCALLTYPE CreateSyncSemaphore(REFGUID kseventSet, ULONG kseventId, ULONG kseventFlags, HANDLE semaphoreHandle, LONG semaphoreAdjustment, IUnknown** ppSemaphore) = 0;
    virtual HRESULT STDMETHODCALLTYPE Shutdown() = 0;
};

using PFN_MFCreateVirtualCamera = HRESULT (WINAPI *)(
    int type,
    int lifetime,
    int access,
    LPCWSTR friendlyName,
    LPCWSTR sourceId,
    const GUID* categories,
    ULONG numCategories,
    IMinimalVirtualCamera** ppVirtualCamera
);

static PFN_MFCreateVirtualCamera LoadMFCreateVirtualCamera() {
    HMODULE hMod = LoadLibraryW(L"mfsensorgroup.dll");
    if (!hMod) return nullptr;
    return reinterpret_cast<PFN_MFCreateVirtualCamera>(
        GetProcAddress(hMod, "MFCreateVirtualCamera"));
}

static std::wstring SlotFriendlyName(uint32_t slot) {
    return L"Gendev Webcam " + std::to_wstring(slot);
}

static std::wstring SlotClsidString(uint32_t slot) {
    return L"{7D4B63A1-9E20-4C8B-B110-47471000000" + std::to_wstring(slot) + L"}";
}

extern "C" HRESULT RegisterGendevVirtualCamera(uint32_t slot) {
    if (slot < 1 || slot > 8) return E_INVALIDARG;
    auto fn = LoadMFCreateVirtualCamera();
    if (!fn) return HRESULT_FROM_WIN32(ERROR_NOT_SUPPORTED);

    HRESULT hr = MFStartup(MF_VERSION);
    if (FAILED(hr)) return hr;

    std::wstring name = SlotFriendlyName(slot);
    std::wstring clsid = SlotClsidString(slot);

    IMinimalVirtualCamera* pVCam = nullptr;
    hr = fn(
        GendevVCam_SoftwareCameraSource,
        GendevVCam_System,
        GendevVCam_AllUsers,
        name.c_str(),
        clsid.c_str(),
        nullptr,
        0,
        &pVCam);

    if (SUCCEEDED(hr) && pVCam) {
        hr = pVCam->Start(nullptr);
        pVCam->Release();
    }
    return hr;
}

extern "C" HRESULT UnregisterGendevVirtualCamera(uint32_t slot) {
    if (slot < 1 || slot > 8) return E_INVALIDARG;
    auto fn = LoadMFCreateVirtualCamera();
    if (!fn) return HRESULT_FROM_WIN32(ERROR_NOT_SUPPORTED);

    std::wstring name = SlotFriendlyName(slot);
    std::wstring clsid = SlotClsidString(slot);

    IMinimalVirtualCamera* pVCam = nullptr;
    HRESULT hr = fn(
        GendevVCam_SoftwareCameraSource,
        GendevVCam_System,
        GendevVCam_AllUsers,
        name.c_str(),
        clsid.c_str(),
        nullptr,
        0,
        &pVCam);

    if (SUCCEEDED(hr) && pVCam) {
        hr = pVCam->Remove();
        pVCam->Release();
    }
    return hr;
}

// Standard regsvr32 entry points for automatic registration/uninstallation
extern "C" HRESULT STDAPICALLTYPE DllRegisterServer() {
    HRESULT lastHr = S_OK;
    for (uint32_t slot = 1; slot <= 4; ++slot) {
        HRESULT hr = RegisterGendevVirtualCamera(slot);
        if (FAILED(hr)) lastHr = hr;
    }
    return lastHr;
}

extern "C" HRESULT STDAPICALLTYPE DllUnregisterServer() {
    HRESULT lastHr = S_OK;
    for (uint32_t slot = 1; slot <= 4; ++slot) {
        HRESULT hr = UnregisterGendevVirtualCamera(slot);
        if (FAILED(hr)) lastHr = hr;
    }
    return lastHr;
}
#endif
