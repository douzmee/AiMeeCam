; OmniCam Hub Studio v1.4.0 — Windows Standalone Setup Installer (Inno Setup 6)
; Zero Python / Zero external dependencies required on target PC or Notebook!

#define MyAppName "OmniCam Hub Studio"
#define MyAppVersion "1.4.0"
#define MyAppPublisher "OmniCam Studio"
#define MyAppExeName "OmniCamHubStudio.exe"

[Setup]
AppId={{B9A8C7D6-4E3F-4A2B-9C1D-8E7F6A5B4C3D}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppPublisher={#MyAppPublisher}
DefaultDirName={autopf}\{#MyAppName}
DefaultGroupName={#MyAppName}
AllowNoIcons=yes
OutputDir=..\dist
OutputBaseFilename=OmniCam_Hub_Studio_v{#MyAppVersion}_Setup
Compression=lzma2/fast
SolidCompression=yes
WizardStyle=modern
PrivilegesRequired=admin
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
UninstallDisplayIcon={app}\{#MyAppExeName}

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"
Name: "firewall"; Description: "Add Windows Firewall rules (Ports 8765, 9101-9104, mDNS 5353) for iPhone & Android cameras"; GroupDescription: "Network & Firewall"

[Files]
Source: "..\dist\OmniCamHubStudio\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"
Name: "{group}\Uninstall {#MyAppName}"; Filename: "{uninstallexe}"
Name: "{autodesktop}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; Tasks: desktopicon

[Run]
; Open Windows Firewall ports so iPhone & Android connect immediately on the Notebook
Filename: "netsh"; Parameters: "advfirewall firewall delete rule name=""OmniCam Hub Studio (Control 8765)"""; Flags: runhidden; Tasks: firewall
Filename: "netsh"; Parameters: "advfirewall firewall add rule name=""OmniCam Hub Studio (Control 8765)"" dir=in action=allow protocol=TCP localport=8765 profile=private,domain"; Flags: runhidden; Tasks: firewall
Filename: "netsh"; Parameters: "advfirewall firewall delete rule name=""OmniCam Hub Studio (Media 9101-9104)"""; Flags: runhidden; Tasks: firewall
Filename: "netsh"; Parameters: "advfirewall firewall add rule name=""OmniCam Hub Studio (Media 9101-9104)"" dir=in action=allow protocol=TCP localport=9101-9104 profile=private,domain"; Flags: runhidden; Tasks: firewall
Filename: "netsh"; Parameters: "advfirewall firewall delete rule name=""OmniCam Hub Studio (mDNS 5353)"""; Flags: runhidden; Tasks: firewall
Filename: "netsh"; Parameters: "advfirewall firewall add rule name=""OmniCam Hub Studio (mDNS 5353)"" dir=in action=allow protocol=UDP localport=5353 profile=private,domain"; Flags: runhidden; Tasks: firewall
Filename: "{app}\{#MyAppExeName}"; Description: "{cm:LaunchProgram,{#StringChange(MyAppName, '&', '&&')}}"; Flags: nowait postinstall skipifsilent

[UninstallRun]
Filename: "netsh"; Parameters: "advfirewall firewall delete rule name=""OmniCam Hub Studio (Control 8765)"""; Flags: runhidden
Filename: "netsh"; Parameters: "advfirewall firewall delete rule name=""OmniCam Hub Studio (Media 9101-9104)"""; Flags: runhidden
Filename: "netsh"; Parameters: "advfirewall firewall delete rule name=""OmniCam Hub Studio (mDNS 5353)"""; Flags: runhidden
