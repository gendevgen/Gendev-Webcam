# Removes registered Gendev Webcam virtual camera DLL (auto-elevates via UAC)
$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $isAdmin) {
    Start-Process powershell -Verb RunAs -ArgumentList "-ExecutionPolicy Bypass -File `"$PSCommandPath`""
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
    Write-Host "No GendevVirtualCamera DLL found."
    exit 0
}
if ($dll64) {
    & "$env:SystemRoot\System32\regsvr32.exe" /u /s "$dll64"
    Write-Host "Unregistered $dll64."
}
if ($dll32 -and [Environment]::Is64BitOperatingSystem) {
    & "$env:SystemRoot\SysWOW64\regsvr32.exe" /u /s "$dll32"
    Write-Host "Unregistered $dll32."
} elseif ($dll32) {
    & "$env:SystemRoot\System32\regsvr32.exe" /u /s "$dll32"
    Write-Host "Unregistered $dll32."
}
