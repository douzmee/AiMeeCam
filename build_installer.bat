@echo off
setlocal enabledelayedexpansion
title Build OmniCam Hub Studio v1.3.1 Installer (Standalone)
cd /d "%~dp0"

if not exist ".venv\Scripts\python.exe" (
    echo [ERROR] .venv not found. Run start_hub.bat first.
    pause
    exit /b 1
)

echo [1/4] Building standalone OmniCamHubStudio bundle via PyInstaller ...
".venv\Scripts\python.exe" -m PyInstaller --noconfirm --clean "installer\OmniCamHubStudio.spec"
if errorlevel 1 (
    echo [ERROR] PyInstaller build failed!
    pause
    exit /b 1
)

echo [2/4] Bundling latest Android v1.3.1 APK for built-in LAN OTA updates ...
if not exist "dist\OmniCamHubStudio\updates" mkdir "dist\OmniCamHubStudio\updates"
if exist "mobile_android\app\build\outputs\apk\debug\app-debug.apk" (
    copy /Y "mobile_android\app\build\outputs\apk\debug\app-debug.apk" "dist\OmniCamHubStudio\updates\omnicam-v1.3.1-b6.apk" >nul
)

echo [3/4] Creating Portable ZIP archive ...
powershell -NoProfile -Command "if (Test-Path 'dist\OmniCam_Hub_Studio_v1.3.1_Portable.zip') { Remove-Item 'dist\OmniCam_Hub_Studio_v1.3.1_Portable.zip' -Force }; Compress-Archive -Path 'dist\OmniCamHubStudio' -DestinationPath 'dist\OmniCam_Hub_Studio_v1.3.1_Portable.zip'"

echo [4/4] Compiling Windows Setup Installer via Inno Setup 6 ...
set "ISCC="
for %%P in (
    "%ProgramFiles(x86)%\Inno Setup 6\ISCC.exe"
    "%ProgramFiles%\Inno Setup 6\ISCC.exe"
    "%LOCALAPPDATA%\Programs\Inno Setup 6\ISCC.exe"
) do (
    if exist %%~P set "ISCC=%%~P"
)

if defined ISCC (
    "%ISCC%" "installer\OmniCamHubStudio.iss"
    if errorlevel 1 (
        echo [ERROR] Inno Setup compilation failed!
        pause
        exit /b 1
    )
    echo.
    echo ====================================================================
    echo   SUCCESS! Installers ready in dist\:
    echo     1. dist\OmniCam_Hub_Studio_v1.3.1_Setup.exe     (Windows Installer)
    echo     2. dist\OmniCam_Hub_Studio_v1.3.1_Portable.zip  (No-Install Portable)
    echo ====================================================================
) else (
    echo [WARN] Inno Setup 6 (ISCC.exe) not found. Portable ZIP created at dist\OmniCam_Hub_Studio_v1.3.1_Portable.zip
)
pause
endlocal
