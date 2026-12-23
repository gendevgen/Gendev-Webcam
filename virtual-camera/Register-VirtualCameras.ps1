param(
    [ValidateRange(1, 8)]
    [int]$Count = 4
)

# Works on BOTH Windows 10 and Windows 11 (DirectShow Virtual Camera)
$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $isAdmin) {
    Start-Process powershell -Verb RunAs -ArgumentList "-ExecutionPolicy Bypass -File `"$PSCommandPath`" -Count $Count"
    exit 0
}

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

Write-Host "Registering Gendev Webcam 1..$Count DirectShow Virtual Cameras (Win10/Win11)..."
regsvr32 /s "$dllPath"
if ($LASTEXITCODE -eq 0) {
    Write-Host "SUCCESS: Gendev Webcam 1..$Count registered! Restart Zoom, Google Meet, Discord, or OBS to select them."
} else {
    Write-Warning "regsvr32 returned exit code $LASTEXITCODE."
}
