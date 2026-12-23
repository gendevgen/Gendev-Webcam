# Removes registered Gendev Webcam virtual camera DLL (Run as Administrator)
$dllPath = Join-Path $PSScriptRoot "build\Release\GendevVirtualCamera.dll"
if (Test-Path $dllPath) {
    regsvr32 /u /s "$dllPath"
    Write-Host "Unregistered GendevVirtualCamera.dll."
} else {
    Write-Host "No built virtual camera DLL found at $dllPath."
}
