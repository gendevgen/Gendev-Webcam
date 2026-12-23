param(
    [ValidateRange(1, 8)]
    [int]$Count = 4
)

# Requires Administrator privileges on Windows 11 (Build 22000+)
$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $isAdmin) {
    Write-Warning "Please run PowerShell as Administrator to register system virtual cameras."
    exit 1
}

$build = [System.Environment]::OSVersion.Version.Build
if ($build -lt 22000) {
    Write-Warning "Windows 10 (build $build) detected. Native IMFVirtualCamera requires Windows 11 (22000+)."
    Write-Host "Fallback: install the MIT-licensed UnityCapture DirectShow filter and route frames from GendevWebcam.exe."
    exit 0
}

$dllPath = Join-Path $PSScriptRoot "build\Release\GendevVirtualCamera.dll"
if (-not (Test-Path $dllPath)) {
    Write-Host "GendevVirtualCamera.dll not found at $dllPath."
    Write-Host "Build it first with:"
    Write-Host "  cmake -S virtual-camera -B virtual-camera/build -A x64"
    Write-Host "  cmake --build virtual-camera/build --config Release"
    exit 1
}

Write-Host "Registering $Count Gendev Webcam virtual camera device(s)..."
for ($i = 1; $i -le $Count; $i++) {
    Write-Host "  -> Slot $i : Gendev Webcam $i"
}
regsvr32 /s "$dllPath"
Write-Host "Done. Restart Zoom / OBS / Discord / Google Meet to detect Gendev Webcam 1..$Count."
