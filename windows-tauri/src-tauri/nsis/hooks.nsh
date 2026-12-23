!include "x64.nsh"

!macro NSIS_HOOK_POSTINSTALL
  DetailPrint "Registering Gendev Webcam virtual cameras (x64 & x86)..."

  ${If} ${RunningX64}
    ${DisableX64FSRedirection}
    ${If} ${FileExists} "$INSTDIR\virtual-camera\GendevVirtualCamera64.dll"
      nsExec::ExecToLog '"$SYSDIR\regsvr32.exe" /s "$INSTDIR\virtual-camera\GendevVirtualCamera64.dll"'
    ${EndIf}
    ${EnableX64FSRedirection}

    ${If} ${FileExists} "$INSTDIR\virtual-camera\GendevVirtualCamera32.dll"
      nsExec::ExecToLog '"$WINDIR\SysWOW64\regsvr32.exe" /s "$INSTDIR\virtual-camera\GendevVirtualCamera32.dll"'
    ${EndIf}
  ${Else}
    ${If} ${FileExists} "$INSTDIR\virtual-camera\GendevVirtualCamera32.dll"
      nsExec::ExecToLog '"$SYSDIR\regsvr32.exe" /s "$INSTDIR\virtual-camera\GendevVirtualCamera32.dll"'
    ${EndIf}
  ${EndIf}

  DetailPrint "Configuring Windows Firewall rules for instant LAN auto-connect..."
  ${If} ${RunningX64}
    ${DisableX64FSRedirection}
  ${EndIf}
  nsExec::ExecToLog '"$SYSDIR\netsh.exe" advfirewall firewall delete rule name="Gendev Webcam App"'
  nsExec::ExecToLog '"$SYSDIR\netsh.exe" advfirewall firewall delete rule name="Gendev Webcam Discovery UDP 47470"'
  nsExec::ExecToLog '"$SYSDIR\netsh.exe" advfirewall firewall delete rule name="Gendev Webcam Stream TCP 47471"'
  nsExec::ExecToLog '"$SYSDIR\netsh.exe" advfirewall firewall delete rule name="Gendev Webcam MJPEG TCP 47472"'

  nsExec::ExecToLog '"$SYSDIR\netsh.exe" advfirewall firewall add rule name="Gendev Webcam App" dir=in action=allow program="$INSTDIR\${MAINBINARYNAME}.exe" profile=any enable=yes'
  nsExec::ExecToLog '"$SYSDIR\netsh.exe" advfirewall firewall add rule name="Gendev Webcam Discovery UDP 47470" dir=in action=allow protocol=UDP localport=47470 profile=any enable=yes'
  nsExec::ExecToLog '"$SYSDIR\netsh.exe" advfirewall firewall add rule name="Gendev Webcam Stream TCP 47471" dir=in action=allow protocol=TCP localport=47471 profile=any enable=yes'
  nsExec::ExecToLog '"$SYSDIR\netsh.exe" advfirewall firewall add rule name="Gendev Webcam MJPEG TCP 47472" dir=in action=allow protocol=TCP localport=47472 profile=any enable=yes'
  ${If} ${RunningX64}
    ${EnableX64FSRedirection}
  ${EndIf}
!macroend

!macro NSIS_HOOK_PREUNINSTALL
  DetailPrint "Unregistering Gendev Webcam virtual cameras..."

  ${If} ${RunningX64}
    ${DisableX64FSRedirection}
    ${If} ${FileExists} "$INSTDIR\virtual-camera\GendevVirtualCamera64.dll"
      nsExec::ExecToLog '"$SYSDIR\regsvr32.exe" /u /s "$INSTDIR\virtual-camera\GendevVirtualCamera64.dll"'
    ${EndIf}
    ${EnableX64FSRedirection}

    ${If} ${FileExists} "$INSTDIR\virtual-camera\GendevVirtualCamera32.dll"
      nsExec::ExecToLog '"$WINDIR\SysWOW64\regsvr32.exe" /u /s "$INSTDIR\virtual-camera\GendevVirtualCamera32.dll"'
    ${EndIf}
  ${Else}
    ${If} ${FileExists} "$INSTDIR\virtual-camera\GendevVirtualCamera32.dll"
      nsExec::ExecToLog '"$SYSDIR\regsvr32.exe" /u /s "$INSTDIR\virtual-camera\GendevVirtualCamera32.dll"'
    ${EndIf}
  ${EndIf}

  ${If} ${RunningX64}
    ${DisableX64FSRedirection}
  ${EndIf}
  nsExec::ExecToLog '"$SYSDIR\netsh.exe" advfirewall firewall delete rule name="Gendev Webcam App"'
  nsExec::ExecToLog '"$SYSDIR\netsh.exe" advfirewall firewall delete rule name="Gendev Webcam Discovery UDP 47470"'
  nsExec::ExecToLog '"$SYSDIR\netsh.exe" advfirewall firewall delete rule name="Gendev Webcam Stream TCP 47471"'
  nsExec::ExecToLog '"$SYSDIR\netsh.exe" advfirewall firewall delete rule name="Gendev Webcam MJPEG TCP 47472"'
  ${If} ${RunningX64}
    ${EnableX64FSRedirection}
  ${EndIf}
!macroend
