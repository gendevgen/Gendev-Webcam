param(
    [ValidateRange(1, 8)]
    [int]$Count = 4
)

# Self-elevate to Administrator if needed
$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $isAdmin) {
    Start-Process powershell -Verb RunAs -ArgumentList "-ExecutionPolicy Bypass -File `"$PSCommandPath`" -Count $Count"
    exit 0
}

$build = [System.Environment]::OSVersion.Version.Build
if ($build -lt 22000) {
    Write-Warning "Windows 10 (build $build) detected. Native IMFVirtualCamera requires Windows 11 (22000+)."
    Write-Host "Fallback: install the MIT-licensed UnityCapture DirectShow filter and route frames from GendevWebcam.exe."
    Pause
    exit 0
}

# Locate prebuilt DLL in release package first, then local CMake build output
$candidates = @(
    (Join-Path $PSScriptRoot "GendevVirtualCamera.dll"),
    (Join-Path $PSScriptRoot "build\Release\GendevVirtualCamera.dll"),
    (Join-Path $PSScriptRoot "..\GendevVirtualCamera.dll")
)
$dllPath = $candidates | Where-Object { Test-Path $_ } | Select-Object -First 1

if (-not $dllPath) {
    Write-Error "GendevVirtualCamera.dll not found. Download the official release zip from GitHub Releases or build via CMake."
    Pause
    exit 1
}

Write-Host "Registering $Count Gendev Webcam virtual camera device(s) from $dllPath..."
regsvr32 /s "$dllPath"
if ($LASTEXITCODE -eq 0) {
    Write-Host "SUCCESS: Gendev Webcam 1..$Count registered. Restart Zoom / OBS / Meet if currently open."
} else {
    Write-Warning "regsvr32 returned exit code $LASTEXITCODE."
}
