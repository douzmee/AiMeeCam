@echo off
setlocal enabledelayedexpansion
title OmniCam Hub — 4K Multi-Camera Broadcast Receiver

cd /d "%~dp0"

echo ============================================================
echo   OmniCam Hub (Phase 1) — Auto-Detect Hardware Receiver
echo   Decoders: NVDEC / Intel QSV / D3D11VA / VideoToolbox / CPU
echo ============================================================
echo.

where python >nul 2>nul
if errorlevel 1 (
    echo [ERROR] Python 3.11+ was not found on PATH.
    echo Install Python from https://www.python.org/downloads/ or run:
    echo   winget install Python.Python.3.12
    pause
    exit /b 1
)

if not exist ".venv\Scripts\python.exe" (
    echo [1/3] Creating virtual environment in .venv ...
    python -m venv --system-site-packages .venv
    if errorlevel 1 (
        echo [ERROR] Failed to create .venv.
        pause
        exit /b 1
    )
)

call ".venv\Scripts\activate.bat"

echo [2/3] Ensuring Python dependencies are installed ...
python -m pip install --upgrade pip >nul 2>nul
pip install -r requirements.txt
if errorlevel 1 (
    echo [ERROR] Dependency installation failed.
    pause
    exit /b 1
)

echo [3/3] Starting OmniCam Hub (auto-checking port 8765 for conflicts) ...
echo       Press Ctrl+C to stop the server.
echo       Tip: Run "python pc_hub\test_simulator.py --cams 4 --demo-events" in a second terminal to test!
echo.

python -m pc_hub.launcher

endlocal
