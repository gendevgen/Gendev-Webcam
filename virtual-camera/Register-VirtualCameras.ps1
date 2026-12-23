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

$dll64Candidates = @(
    (Join-Path $PSScriptRoot "GendevVirtualCamera64.dll"),
    (Join-Path $PSScriptRoot "GendevVirtualCamera.dll"),
    (Join-Path $PSScriptRoot "build64\Release\GendevVirtualCamera.dll"),
    (Join-Path $PSScriptRoot "build\Release\GendevVirtualCamera.dll"),
    (Join-Path $PSScriptRoot "..\GendevVirtualCamera64.dll")
)
$dll32Candidates = @(
    (Join-Path $PSScriptRoot "GendevVirtualCamera32.dll"),
    (Join-Path $PSScriptRoot "build32\Release\GendevVirtualCamera.dll"),
    (Join-Path $PSScriptRoot "..\GendevVirtualCamera32.dll")
)
$dll64 = $dll64Candidates | Where-Object { Test-Path $_ } | Select-Object -First 1
$dll32 = $dll32Candidates | Where-Object { Test-Path $_ } | Select-Object -First 1

if (-not $dll64 -and -not $dll32) {
    Write-Error "GendevVirtualCamera64.dll not found. Install using GendevWebcam-Setup-v1.0.0.exe from GitHub Releases or build via CMake."
    Pause
    exit 1
}

Write-Host "Registering Gendev Webcam 1..$Count DirectShow Virtual Cameras (Win10/Win11)..."
$exitCode = 0
if ($dll64) {
    & "$env:SystemRoot\System32\regsvr32.exe" /s "$dll64"
    if ($LASTEXITCODE -ne 0) { $exitCode = $LASTEXITCODE }
}
if ($dll32 -and [Environment]::Is64BitOperatingSystem) {
    & "$env:SystemRoot\SysWOW64\regsvr32.exe" /s "$dll32"
    if ($LASTEXITCODE -ne 0) { $exitCode = $LASTEXITCODE }
}
if ($exitCode -eq 0) {
    Write-Host "SUCCESS: Gendev Webcam 1..$Count registered! Restart Zoom, Google Meet, Discord, or OBS to select them."
} else {
    Write-Warning "regsvr32 returned exit code $exitCode."
}
