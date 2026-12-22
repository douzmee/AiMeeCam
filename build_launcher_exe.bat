@echo off
setlocal enabledelayedexpansion
title Build OmniCam Desktop Launcher (.exe)
cd /d "%~dp0"

if not exist ".venv\Scripts\python.exe" (
    echo [ERROR] Virtual environment .venv not found. Run start_hub.bat once first.
    pause
    exit /b 1
)

call ".venv\Scripts\activate.bat"

echo [1/2] Ensuring customtkinter and PyInstaller are installed ...
".venv\Scripts\python.exe" -m pip install --quiet customtkinter pyinstaller
if errorlevel 1 (
    echo [ERROR] Failed to install customtkinter / pyinstaller.
    pause
    exit /b 1
)

echo [2/2] Packaging OmniCam_Launcher.exe (standalone no-console GUI) ...
".venv\Scripts\python.exe" -m PyInstaller --noconfirm --onefile --windowed --name "OmniCam_Launcher" ^
    --collect-all customtkinter ^
    desktop_launcher.py

if errorlevel 1 (
    echo [ERROR] PyInstaller build failed.
    pause
    exit /b 1
)

echo.
echo ============================================================
echo   BUILD COMPLETE: dist\OmniCam_Launcher.exe
echo   Place or run it from e:\AiMeeCam\ (or keep inside dist\)
echo ============================================================
pause
endlocal
