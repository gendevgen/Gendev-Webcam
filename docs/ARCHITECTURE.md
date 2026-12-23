# Gendev Webcam Architecture

## End-to-End Pipeline (Real Moving Video in Zoom / Meet / Discord / OBS)

```text
Android Smartphone (1..4+)
  CameraX Sensor (YUV_420_888, KEEP_ONLY_LATEST)
      ├── Hardware MediaCodec H.264 Encoder (CBR, KEY_LOW_LATENCY, SPS/PPS cache)
      │       └── TCP 47471 (13-byte header + Annex-B NALUs + PCM16 audio + JSON control)
      └── On-Demand JPEG Stream (quality 78, active when Windows receiver or browser connects)
              └── HTTP 47472 (/video MJPEG, /status JSON)
                        │
          Local Wi-Fi LAN  OR  USB (adb forward 47471 & 47472)
                        │
Windows Desktop Controller (windows-app/)
  LanDiscoveryService (UDP 47470)
  DeviceStreamReceiver x 4 (1 independent task, socket, decoder & preview per slot)
  VirtualCameraBridge (Lock-free BGRA32 shared memory Global/Local\GendevWebcamFrame_{1..4})
                        │
Windows Virtual Camera DLL (virtual-camera/GendevVirtualCamera.dll)
  Self-contained DirectShow COM Source Filter (IBaseFilter, IPin, IAMStreamConfig, IKsPropertySet)
  Registers 4 independent devices on Windows 10 & Windows 11:
    • Gendev Webcam 1  {7D4B63A1-9E20-4C8B-B110-474710000001}
    • Gendev Webcam 2  {7D4B63A1-9E20-4C8B-B110-474710000002}
    • Gendev Webcam 3  {7D4B63A1-9E20-4C8B-B110-474710000003}
    • Gendev Webcam 4  {7D4B63A1-9E20-4C8B-B110-474710000004}
  Instant camera switching in Zoom, Google Meet, Microsoft Teams, Discord & OBS
```

## Multi-Device Isolation
- Every phone keeps its own `slot` (1–4, CLSIDs reserved through 8), TCP/HTTP connection, pixel buffer, shared-memory ring, and DirectShow output thread.
- Switching from **Gendev Webcam 1** to **Gendev Webcam 4** inside Zoom leaves all other phones live and connected.
- Unconnected slots display a clean animated obsidian/cyan standby card so Zoom never hangs or shows a broken driver error.

## Port Allocation
| Port | Protocol | Purpose |
|---:|---|---|
| `47470` | UDP | Automatic LAN discovery beacon (PC & Phone) |
| `47471` | TCP | Framed H.264 Annex-B + PCM16 audio + JSON control (also USB ADB target) |
| `47472` | HTTP | Real-time MJPEG live stream (`/video`) feeding WPF previews, DirectShow virtual cams, OBS & browsers |
