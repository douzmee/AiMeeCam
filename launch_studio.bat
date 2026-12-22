@echo off
setlocal enabledelayedexpansion
cd /d "%~dp0"

if not exist ".venv\Scripts\python.exe" (
    echo [ERROR] Virtual environment .venv not found. Run start_hub.bat once to initialize .venv.
    pause
    exit /b 1
)

".venv\Scripts\python.exe" -c "import customtkinter" >nul 2>nul
if errorlevel 1 (
    echo Installing customtkinter UI library into .venv ...
    ".venv\Scripts\python.exe" -m pip install --quiet customtkinter
)

if exist ".venv\Scripts\pythonw.exe" (
    start "" ".venv\Scripts\pythonw.exe" "desktop_launcher.py"
) else (
    start "" ".venv\Scripts\python.exe" "desktop_launcher.py"
)
endlocal
