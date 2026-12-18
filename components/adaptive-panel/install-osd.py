#!/usr/bin/env python3
"""Install the macOS-style Plasma OSD as a user-local QML module override.

Everything lives under ~/.local; system files are never modified. The copied
plugin has the resource-priority line removed from its embedded qmldir, so
Qt loads Osd.qml/OsdItem.qml from this module instead of the built-in copies.
Use --restore to remove the override and restart Plasma.
"""
import argparse
import os
import shutil
import subprocess
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
HOME = Path.home()
SYSTEM = Path("/usr/lib/x86_64-linux-gnu/qt6/qml/org/kde/plasma/workspace/osd")
LOCAL = HOME / ".local/lib/qml/org/kde/plasma/workspace/osd"
PREFER = b"prefer :/qt/qml/org/kde/plasma/workspace/osd/\n"


def env():
    return dict(os.environ, XDG_RUNTIME_DIR="/run/user/1000",
                DBUS_SESSION_BUS_ADDRESS="unix:path=/run/user/1000/bus",
                DISPLAY=":0", WAYLAND_DISPLAY="wayland-0")


def run(command, timeout=45):
    return subprocess.run(command, env=env(), text=True, capture_output=True, timeout=timeout)


def restart_plasma():
    result = run(["systemctl", "--user", "restart", "plasma-plasmashell.service"], timeout=45)
    if result.returncode:
        raise RuntimeError(result.stderr.strip())
    time.sleep(10)
    if run(["systemctl", "--user", "is-active", "plasma-plasmashell.service"]).stdout.strip() != "active":
        raise RuntimeError("plasmashell is not active")


def install():
    LOCAL.mkdir(parents=True, exist_ok=True)
    for name in ("Osd.qml", "OsdItem.qml", "qmldir"):
        shutil.copy2(HERE / "qml/org/kde/plasma/workspace/osd" / name, LOCAL / name)
    shutil.copy2(SYSTEM / "plasmashell_osd.qmltypes", LOCAL / "plasmashell_osd.qmltypes")
    plugin = (SYSTEM / "libplasmashell_osd.so").read_bytes()
    if PREFER not in plugin:
        raise RuntimeError("Unexpected libplasmashell_osd.so layout")
    patched = LOCAL / "libplasmashell_osd.so"
    patched.write_bytes(plugin.replace(PREFER, b"#" + b" " * (len(PREFER) - 2) + b"\n"))
    patched.chmod(0o755)
    restart_plasma()
    print("Installed macOS-style OSD override; Plasma active")


def restore():
    shutil.rmtree(LOCAL, ignore_errors=True)
    restart_plasma()
    print("Removed OSD override; stock Plasma OSD active")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--restore", action="store_true")
    args = parser.parse_args()
    restore() if args.restore else install()
