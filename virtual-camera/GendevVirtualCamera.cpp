// Gendev Webcam — Windows Media Foundation Virtual Camera Bridge
// Exposes independent virtual cameras: "Gendev Webcam 1" .. "Gendev Webcam 8"
// Reads lock-free H.264/PCM shared-memory rings published by GendevWebcam.exe:
//   Local\GendevWebcamSlot{slot}
//
// Requires Windows 11 SDK (10.0.22000.0+) for IMFVirtualCamera / MFCreateVirtualCamera.
// For Windows 10 compatibility, route decoded NV12 frames via an open-source DirectShow sink
// (e.g., MIT-licensed UnityCapture) documented in Register-VirtualCameras.ps1.

#ifdef _WIN32
#include <windows.h>
#include <mfapi.h>
#include <mfvirtualcamera.h>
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

// Deterministic CLSID generator prefix for slots 1..8
// {7D4B63A1-9E20-4C8B-B110-47471000000X}
extern "C" __declspec(dllexport) HRESULT RegisterGendevVirtualCamera(uint32_t slot) {
    if (slot < 1 || slot > 8) return E_INVALIDARG;

    HRESULT hr = MFStartup(MF_VERSION);
    if (FAILED(hr)) return hr;

    std::wstring friendlyName = L"Gendev Webcam " + std::to_wstring(slot);
    std::wstring clsidStr = L"{7D4B63A1-9E20-4C8B-B110-47471000000" + std::to_wstring(slot) + L"}";

    IMFVirtualCamera* pVCam = nullptr;
    hr = MFCreateVirtualCamera(
        MFVirtualCameraType_SoftwareCameraSource,
        MFVirtualCameraLifetime_System,
        MFVirtualCameraAccess_AllUsers,
        friendlyName.c_str(),
        clsidStr.c_str(),
        nullptr,
        0,
        &pVCam);

    if (SUCCEEDED(hr) && pVCam) {
        hr = pVCam->Start(nullptr);
        pVCam->Release();
    }
    return hr;
}

extern "C" __declspec(dllexport) HRESULT UnregisterGendevVirtualCamera(uint32_t slot) {
    if (slot < 1 || slot > 8) return E_INVALIDARG;
    std::wstring friendlyName = L"Gendev Webcam " + std::to_wstring(slot);
    std::wstring clsidStr = L"{7D4B63A1-9E20-4C8B-B110-47471000000" + std::to_wstring(slot) + L"}";

    IMFVirtualCamera* pVCam = nullptr;
    HRESULT hr = MFCreateVirtualCamera(
        MFVirtualCameraType_SoftwareCameraSource,
        MFVirtualCameraLifetime_System,
        MFVirtualCameraAccess_AllUsers,
        friendlyName.c_str(),
        clsidStr.c_str(),
        nullptr,
        0,
        &pVCam);

    if (SUCCEEDED(hr) && pVCam) {
        hr = pVCam->Remove();
        pVCam->Release();
    }
    return hr;
}
#endif
