"""OmniCam Hub launcher with Windows loopback port-conflict detection.

On Windows, binding 0.0.0.0:8765 can succeed even when another local application
(such as Tela, Ollama, or a local proxy) is already bound to 127.0.0.1:8765,
causing http://127.0.0.1:8765/ to hit the wrong service while LAN Wi-Fi hits OmniCam.

This launcher verifies 127.0.0.1:<port> is truly free before starting uvicorn,
automatically selects a clean fallback port if needed, updates OMNICAM_PORT for
mDNS/ADB reverse, and opens the exact live Dashboard URL in the browser.
"""

from __future__ import annotations

import os
import socket
import sys
import threading
import time
import webbrowser
from pathlib import Path

# Ensure repo root is importable
ROOT_DIR = Path(__file__).resolve().parent.parent
if str(ROOT_DIR) not in sys.path:
    sys.path.insert(0, str(ROOT_DIR))


def _is_port_free(port: int) -> bool:
    """Return True only if BOTH 127.0.0.1:<port> AND 0.0.0.0:<port> are unoccupied."""
    # 1. Active connect probe on 127.0.0.1 catches processes bound specifically to loopback on Windows
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=0.25):
            return False
    except OSError:
        pass

    # 2. Exclusive bind test on 0.0.0.0
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        if hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
            s.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        s.bind(("0.0.0.0", port))
        s.close()
        return True
    except OSError:
        return False


def pick_available_port(preferred: int = 8765, max_tries: int = 20) -> int:
    if _is_port_free(preferred):
        return preferred
    for candidate in range(preferred + 1, preferred + 1 + max_tries):
        if _is_port_free(candidate):
            return candidate
    return preferred


def main() -> None:
    requested_port = int(os.environ.get("OMNICAM_PORT", "8765"))
    port = pick_available_port(requested_port)
    if port != requested_port:
        print("=" * 64)
        print(f" [WARNING] Port {requested_port} is already occupied on 127.0.0.1 by another app!")
        print(f"           Auto-switching OmniCam Hub to free port {port} so")
        print(f"           http://127.0.0.1:{port}/ serves the OmniCam Dashboard cleanly.")
        print(f"           (mDNS & ADB reverse will automatically use port {port}.)")
        print("=" * 64)
        print()

    os.environ["OMNICAM_PORT"] = str(port)

    # Import after OMNICAM_PORT is finalized so config.HTTP_PORT matches
    import uvicorn
    from pc_hub.config import get_lan_ips
    from pc_hub.server import app as fastapi_app

    lan_ips = get_lan_ips()
    lan_url = f"http://{lan_ips[0]}:{port}" if lan_ips else f"http://127.0.0.1:{port}"
    print(f"  Dashboard (Local):  http://127.0.0.1:{port}/")
    print(f"  Dashboard (LAN):    {lan_url}/")
    print(f"  Swagger API Docs:   http://127.0.0.1:{port}/docs")
    print()

    if os.environ.get("OMNICAM_NO_BROWSER", "0") != "1":
        def _open_browser() -> None:
            time.sleep(1.2)
            try:
                webbrowser.open(f"http://127.0.0.1:{port}/")
            except Exception:
                pass

        threading.Thread(target=_open_browser, daemon=True).start()

    # Pass imported app object directly & disable ANSI colors so PyInstaller --windowed never crashes on isatty()
    uvicorn.run(fastapi_app, host="0.0.0.0", port=port, log_level="info", use_colors=False)


if __name__ == "__main__":
    main()
