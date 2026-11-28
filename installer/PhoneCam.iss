; Windows installer (Inno Setup 6). Built by .github/workflows/build.yml
#define AppVersion GetEnv("APP_VERSION")
#if AppVersion == ""
  #define AppVersion "1.0.0"
#endif

[Setup]
AppId={{6C1C2B7E-6F0B-4E5C-9C59-0000000000A1}
AppName=PhoneCam
AppVersion={#AppVersion}
AppPublisher=PhoneCam
DefaultDirName={autopf}\PhoneCam
DefaultGroupName=PhoneCam
OutputDir=..\dist-installer
OutputBaseFilename=PhoneCam-Setup-Windows
AppVerName=PhoneCam {#AppVersion}
Compression=lzma2
SolidCompression=yes
WizardStyle=modern
PrivilegesRequired=admin

[Tasks]
Name: "desktopicon"; Description: "Create a desktop shortcut"; Flags: unchecked
Name: "autostart"; Description: "Start PhoneCam when Windows starts (camera ready as soon as you plug in the phone)"; Flags: unchecked

[Files]
Source: "..\dist\PhoneCam\*"; DestDir: "{app}"; Flags: recursesubdirs ignoreversion

[Icons]
Name: "{group}\PhoneCam"; Filename: "{app}\PhoneCam.exe"
Name: "{autodesktop}\PhoneCam"; Filename: "{app}\PhoneCam.exe"; Tasks: desktopicon
Name: "{userstartup}\PhoneCam"; Filename: "{app}\PhoneCam.exe"; Tasks: autostart

[Setup]
CloseApplications=yes
RestartApplications=no

[Run]
Filename: "{app}\PhoneCam.exe"; Description: "Launch PhoneCam"; Flags: nowait postinstall skipifsilent
; after an automatic update (silent install) start the new version again
Filename: "{app}\PhoneCam.exe"; Flags: nowait; Check: WizardSilent
