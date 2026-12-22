# -*- mode: python ; coding: utf-8 -*-
"""PyInstaller specification for OmniCam Hub Studio (Standalone Windows App: Launcher + PC Hub + PyAV + Spout2)."""

from pathlib import Path
from PyInstaller.utils.hooks import collect_all, collect_submodules

ROOT = Path(SPECPATH).resolve().parent

datas = [
    (str(ROOT / "pc_hub" / "static"), "pc_hub/static"),
    (str(ROOT / "profiles"), "profiles"),
]
binaries = []
hiddenimports = [
    "pc_hub",
    "pc_hub.launcher",
    "pc_hub.server",
    "pc_hub.config",
    "pc_hub.models",
    "pc_hub.protocol",
    "pc_hub.stream_manager",
    "pc_hub.obs_output",
    "pc_hub.switcher",
    "pc_hub.audio_router",
    "pc_hub.profile_manager",
    "pc_hub.transport_manager",
    "uvicorn.logging",
    "uvicorn.loops",
    "uvicorn.loops.auto",
    "uvicorn.loops.asyncio",
    "uvicorn.protocols",
    "uvicorn.protocols.http",
    "uvicorn.protocols.http.auto",
    "uvicorn.protocols.http.h11_impl",
    "uvicorn.protocols.http.httptools_impl",
    "uvicorn.protocols.websockets",
    "uvicorn.protocols.websockets.auto",
    "uvicorn.protocols.websockets.websockets_impl",
    "uvicorn.protocols.websockets.wsproto_impl",
    "uvicorn.lifespan",
    "uvicorn.lifespan.on",
    "uvicorn.lifespan.off",
    "websockets",
    "websockets.legacy",
    "websockets.legacy.server",
    "h11",
    "anyio",
    "anyio._backends._asyncio",
    "starlette",
    "fastapi",
    "pydantic",
    "PIL",
    "numpy",
    "OpenGL.GL",
    "OpenGL.platform.win32",
    "zeroconf",
    "zeroconf._utils.ipaddress",
    "zeroconf._handlers.answers",
]

for pkg in ("customtkinter", "av", "SpoutGL", "zeroconf"):
    try:
        p_datas, p_bins, p_hidden = collect_all(pkg)
        datas += p_datas
        binaries += p_bins
        hiddenimports += p_hidden
    except Exception:
        pass

for subpkg in ("uvicorn", "fastapi", "starlette", "websockets", "OpenGL"):
    try:
        hiddenimports += collect_submodules(subpkg)
    except Exception:
        pass

block_cipher = None

a = Analysis(
    [str(ROOT / "desktop_launcher.py")],
    pathex=[str(ROOT)],
    binaries=binaries,
    datas=datas,
    hiddenimports=list(dict.fromkeys(hiddenimports)),
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=["pytest", "IPython", "matplotlib", "scipy", "pandas", "torch", "tensorflow"],
    win_no_prefer_redirects=False,
    win_private_assemblies=False,
    cipher=block_cipher,
    noarchive=False,
)

pyz = PYZ(a.pure, a.zipped_data, cipher=block_cipher)

exe = EXE(
    pyz,
    a.scripts,
    [],
    exclude_binaries=True,
    name="OmniCamHubStudio",
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=False,
    console=False,
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
)

coll = COLLECT(
    exe,
    a.binaries,
    a.zipfiles,
    a.datas,
    strip=False,
    upx=False,
    upx_exclude=[],
    name="OmniCamHubStudio",
)
