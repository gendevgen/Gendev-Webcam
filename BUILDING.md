# Building Gendev Webcam

## Android App (Root Gradle Project)

### Prerequisites
- JDK 21 (Temurin recommended)
- Android SDK with API 37 (preinstalled on GitHub Actions `ubuntu-latest`)

### Build
```bash
./gradlew :app:assembleDebug
```
Output APK: `app/build/outputs/apk/debug/app-debug.apk`.

## Windows Desktop Controller

### Prerequisites
- Windows 10/11 x64
- .NET 8 SDK

### Build
```powershell
cd windows-app
dotnet publish GendevWebcam.Windows.csproj -c Release -r win-x64 --self-contained true -o ..\dist\windows
```

## Windows Virtual Camera Module

### Prerequisites
- Visual Studio 2022 with Desktop Development with C++
- Windows 11 SDK (10.0.22000.0 or newer) for `IMFVirtualCamera`

### Build & Register
```powershell
cmake -S virtual-camera -B virtual-camera/build -A x64
cmake --build virtual-camera/build --config Release
# Run as Administrator:
.\virtual-camera\Register-VirtualCameras.ps1 -Count 4
```

To remove virtual cameras:
```powershell
.\virtual-camera\Uninstall-VirtualCameras.ps1
```

> **Windows 10 Fallback:** `IMFVirtualCamera` requires Windows 11 (Build 22000+). On Windows 10, pair `H264StreamReceiver` with an open-source DirectShow virtual camera sink (such as the MIT-licensed `UnityCapture` or `OBS Virtual Camera` output bridge). See `virtual-camera/Register-VirtualCameras.ps1` for details.
