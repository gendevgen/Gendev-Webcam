; Gendev Webcam Windows Installer (Inno Setup 6)
; Produces: release-artifacts\GendevWebcam-Setup-v1.0.0.exe
;
; Automatically:
;   1. Installs self-contained GendevWebcam.exe (.NET 8 win-x64)
;   2. Installs & registers BOTH 64-bit and 32-bit DirectShow virtual cameras (Slots 1-4)
;   3. Adds Windows Firewall inbound rules (App + UDP 47470 + TCP 47471 + TCP 47472)
;   4. Launches GendevWebcam.exe as the normal interactive user (runasoriginaluser)
;      so shared-memory frames match Zoom / Google Meet / Discord / OBS integrity level.

#define MyAppName "Gendev Webcam"
#define MyAppVersion "1.0.0"
#define MyAppPublisher "Gendev Webcam Open Source"
#define MyAppExeName "GendevWebcam.exe"

[Setup]
AppId={{7D4B63A1-9E20-4C8B-B110-4747100000FF}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppPublisher={#MyAppPublisher}
DefaultDirName={autopf}\{#MyAppName}
DefaultGroupName={#MyAppName}
AllowNoIcons=yes
OutputDir=..\..\release-artifacts
OutputBaseFilename=GendevWebcam-Setup-v{#MyAppVersion}
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
PrivilegesRequired=admin
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
CloseApplications=yes
UninstallDisplayIcon={app}\{#MyAppExeName}

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"

[Files]
; Self-contained Windows Desktop app (win-x64)
Source: "..\..\dist\windows\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs
; DirectShow Virtual Camera DLLs (both 64-bit and 32-bit for Zoom/OBS/Meet/Discord)
Source: "..\..\virtual-camera\build64\Release\GendevVirtualCamera.dll"; DestDir: "{app}\virtual-camera"; DestName: "GendevVirtualCamera64.dll"; Flags: ignoreversion
Source: "..\..\virtual-camera\build32\Release\GendevVirtualCamera.dll"; DestDir: "{app}\virtual-camera"; DestName: "GendevVirtualCamera32.dll"; Flags: ignoreversion
; Helper PowerShell scripts
Source: "..\..\virtual-camera\Register-VirtualCameras.ps1"; DestDir: "{app}\virtual-camera"; Flags: ignoreversion
Source: "..\..\virtual-camera\Uninstall-VirtualCameras.ps1"; DestDir: "{app}\virtual-camera"; Flags: ignoreversion
; Optional local signaling server
Source: "..\..\signaling\*"; DestDir: "{app}\signaling"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"
Name: "{group}\Uninstall {#MyAppName}"; Filename: "{uninstallexe}"
Name: "{autodesktop}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; Tasks: desktopicon

[Run]
; Register 64-bit DirectShow Virtual Camera (Gendev Webcam 1-4)
Filename: "{sys}\regsvr32.exe"; Parameters: "/s ""{app}\virtual-camera\GendevVirtualCamera64.dll"""; Flags: runhidden waituntilterminated; StatusMsg: "Registering 64-bit Gendev Webcam virtual cameras..."
; Register 32-bit DirectShow Virtual Camera (for 32-bit apps/Zoom components)
Filename: "{syswow64}\regsvr32.exe"; Parameters: "/s ""{app}\virtual-camera\GendevVirtualCamera32.dll"""; Flags: runhidden waituntilterminated; Check: IsWin64; StatusMsg: "Registering 32-bit Gendev Webcam virtual cameras..."

; Refresh Windows Firewall rules cleanly so phones can connect instantly without "failed to connect"
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=""Gendev Webcam App"""; Flags: runhidden waituntilterminated
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=""Gendev Webcam Discovery UDP 47470"""; Flags: runhidden waituntilterminated
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=""Gendev Webcam Stream TCP 47471"""; Flags: runhidden waituntilterminated
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=""Gendev Webcam MJPEG TCP 47472"""; Flags: runhidden waituntilterminated

Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall add rule name=""Gendev Webcam App"" dir=in action=allow program=""{app}\{#MyAppExeName}"" profile=any enable=yes"; Flags: runhidden waituntilterminated; StatusMsg: "Configuring Windows Firewall rules..."
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall add rule name=""Gendev Webcam Discovery UDP 47470"" dir=in action=allow protocol=UDP localport=47470 profile=any enable=yes"; Flags: runhidden waituntilterminated
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall add rule name=""Gendev Webcam Stream TCP 47471"" dir=in action=allow protocol=TCP localport=47471 profile=any enable=yes"; Flags: runhidden waituntilterminated
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall add rule name=""Gendev Webcam MJPEG TCP 47472"" dir=in action=allow protocol=TCP localport=47472 profile=any enable=yes"; Flags: runhidden waituntilterminated

; Launch desktop app as normal non-elevated user so shared memory matches Zoom/Meet/OBS
Filename: "{app}\{#MyAppExeName}"; Description: "{cm:LaunchProgram,{#StringChange(MyAppName, '&', '&&')}}"; Flags: nowait postinstall skipifsilent runasoriginaluser

[UninstallRun]
Filename: "{sys}\regsvr32.exe"; Parameters: "/u /s ""{app}\virtual-camera\GendevVirtualCamera64.dll"""; Flags: runhidden waituntilterminated; RunOnceId: "UnregVCam64"
Filename: "{syswow64}\regsvr32.exe"; Parameters: "/u /s ""{app}\virtual-camera\GendevVirtualCamera32.dll"""; Flags: runhidden waituntilterminated; Check: IsWin64; RunOnceId: "UnregVCam32"
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=""Gendev Webcam App"""; Flags: runhidden waituntilterminated; RunOnceId: "DelFwApp"
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=""Gendev Webcam Discovery UDP 47470"""; Flags: runhidden waituntilterminated; RunOnceId: "DelFwUdp47470"
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=""Gendev Webcam Stream TCP 47471"""; Flags: runhidden waituntilterminated; RunOnceId: "DelFwTcp47471"
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=""Gendev Webcam MJPEG TCP 47472"""; Flags: runhidden waituntilterminated; RunOnceId: "DelFwTcp47472"
