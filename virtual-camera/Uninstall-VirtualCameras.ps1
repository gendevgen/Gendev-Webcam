# Removes registered Gendev Webcam virtual camera DLL (auto-elevates via UAC)
$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $isAdmin) {
    Start-Process powershell -Verb RunAs -ArgumentList "-ExecutionPolicy Bypass -File `"$PSCommandPath`""
    exit 0
}

$candidates = @(
    (Join-Path $PSScriptRoot "GendevVirtualCamera.dll"),
    (Join-Path $PSScriptRoot "build\Release\GendevVirtualCamera.dll"),
    (Join-Path $PSScriptRoot "..\GendevVirtualCamera.dll")
)
$dllPath = $candidates | Where-Object { Test-Path $_ } | Select-Object -First 1
if ($dllPath) {
    regsvr32 /u /s "$dllPath"
    Write-Host "Unregistered $dllPath."
} else {
    Write-Host "No GendevVirtualCamera.dll found."
}
