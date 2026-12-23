# Gendev Webcam Architecture

## End-to-End Pipeline

```text
Android Smartphone (1..8)
  CameraX Sensor (YUV_420_888, KEEP_ONLY_LATEST)
      ├── Hardware MediaCodec H.264 Encoder (CBR, KEY_LOW_LATENCY, SPS/PPS cache)
      │       └── TCP 47471 (13-byte header + Annex-B NALUs)
      ├── On-Demand JPEG Compressor (active only when HTTP clients exist)
      │       └── HTTP 47472 (/video MJPEG, /status JSON)
      └── AudioRecord (48 kHz mono PCM16, optional)
              └── TCP 47471 (type 0x04, PTS synced)
                        │
          Local Wi-Fi LAN  OR  USB (adb forward tcp:47471)
                        │
Windows Desktop Controller (windows-app/)
  LanDiscoveryService (UDP 47470)
  DeviceStreamReceiver x N (1 independent task & socket per slot)
  VirtualCameraBridge (Lock-free shared memory Local\GendevWebcamSlot{1..8})
                        │
Windows Virtual Camera (virtual-camera/)
  IMFVirtualCamera ("Gendev Webcam 1" .. "Gendev Webcam 8")
  Zoom / Google Meet / OBS Studio / Discord
```

## Multi-Device Isolation
- Each phone carries its own `slot` (1–8), `deviceName`, TCP socket, decoder queue, and shared-memory ring buffer.
- Disconnecting or stalling Phone 2 never interrupts Phones 1, 3, or 4.
- All queues drop oldest frames rather than growing unboundedly so latency stays strictly low.

## Port Allocation
| Port | Protocol | Purpose |
|---:|---|---|
| `47470` | UDP | Automatic LAN discovery beacon (PC & Phone) |
| `47471` | TCP | Framed H.264 Annex-B + PCM16 audio + JSON control (also USB ADB target) |
| `47472` | HTTP | Zero-install MJPEG live stream (`/video`) & telemetry (`/status`) |
