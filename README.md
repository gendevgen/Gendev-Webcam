# Gendev Webcam

Open-source, zero-cloud, multi-device smartphone-to-PC webcam system built for **ultra-low latency** and **minimal CPU/RAM overhead**.

Turn up to **8 Android smartphones** into independent Windows virtual webcams (`Gendev Webcam 1` … `Gendev Webcam 8`) over local **Wi-Fi** or **USB (ADB)**.

## Repository Structure

| Path | Description |
|---|---|
| `app/` | Native Android transmitter app (Kotlin, Jetpack Compose, CameraX, hardware `MediaCodec` H.264, `AudioRecord`, NSD/UDP discovery, embedded HTTP MJPEG + TCP H.264 server, ZXing QR pairing) |
| `windows-app/` | Native Windows desktop controller (.NET 8 WPF, multi-device dashboard, LAN discovery, H.264 TCP receiver, virtual camera bridge) |
| `virtual-camera/` | Windows Media Foundation (`IMFVirtualCamera`) C++ source skeleton + PowerShell registration/uninstallation scripts |
| `webrtc-core/` | Shared wire protocol specification & binary frame header definitions |
| `signaling/` | Zero-dependency LAN discovery & test receiver (`signaling_server.py`) |
| `docs/` | Architecture & latency tuning documentation |
| `.github/workflows/` | Automated Android & Windows CI/CD release workflows |

## Key Features (Android App)

- **Live CameraX Pipeline**: Front & rear cameras, instant lens switching, zoom, exposure EV, autofocus/manual focus toggle, flashlight torch, 0°/90°/180°/270° rotation, mirror mode, brightness trim, privacy shutter, and fullscreen hide-HUD mode.
- **Hardware H.264 Encoding**: Real `MediaCodec` `video/avc` low-latency encoder (`KEY_LOW_LATENCY`, `KEY_PRIORITY = 0`, `BITRATE_MODE_CBR`, SPS/PPS caching, instant IDR keyframe recovery, adaptive bitrate control).
- **Dual Zero-Cloud LAN Server**:
  - **TCP `47471`**: Ultra-low-latency length-prefixed binary stream carrying SPS/PPS, H.264 Annex-B frames, 48 kHz mono PCM16 audio, and bidirectional JSON control commands. Also works directly over USB via `adb forward tcp:47471 tcp:47471`.
  - **HTTP `47472`**: Built-in MJPEG live stream (`/video`) and JSON telemetry endpoint (`/status`) viewable instantly in any browser, OBS Studio, or VLC.
- **Auto Discovery & QR Pairing**: UDP broadcast beacon on port `47470`, Android mDNS (`_gendevcam._tcp.`), manual IP, offline ZXing QR generation & scanning, trusted PCs, and optional pairing password.
- **Optional Audio Studio**: Real `AudioRecord` 48 kHz capture with live RMS dBFS meter, built-in/wired/USB/Bluetooth mic routing, gain scalar, A/V sync offset (-150 ms to +150 ms), mute toggle, and headphone monitor.
- **Performance Profiles**: Low Resource (`480p @ 24 FPS`), Balanced (`720p @ 30 FPS`), High Quality (`1080p @ 30–60 FPS` when hardware supports 60 FPS).
- **Diagnostics & Presets**: Real hardware codec report, live FPS/bitrate/RTT/encode-time/drop%/RAM/CPU/battery telemetry with sparkline charts, saved presets, Dark/Light/System themes, and Foreground Service privacy notification.

## Quick Start

1. Build and install the Android app (root Gradle project) on 1–4+ smartphones.
2. Connect phones and PC to the same Wi-Fi network (or plug in via USB with ADB forwarding).
3. On Android, tap **START CAMERA**.
4. Either:
   - Open `http://<phone-ip>:47472/video` directly in a browser / OBS Media Source, **or**
   - Run `python signaling/signaling_server.py` for instant LAN discovery & packet verification, **or**
   - Build and run `windows-app/` on Windows 10/11 to manage multiple devices and feed `Gendev Webcam 1..4`.

## License

Released under the [MIT License](LICENSE). See [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md) for dependencies.
