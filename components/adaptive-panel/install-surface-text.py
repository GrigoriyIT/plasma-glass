#!/usr/bin/env python3
"""Install white text for Plasma tooltips and the system-monitor line chart.

Everything is installed under ~/.local: the QML module override for
org.kde.plasma.core (with the resource-priority line removed from the copied
plugin), the linechart sensorface override and the plasmashell systemd
environment override. Originals are backed up; --restore reverts all changes.
"""
import argparse
import os
import shutil
import subprocess
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
HOME = Path.home()
CORE_SYSTEM = Path("/usr/lib/x86_64-linux-gnu/qt6/qml/org/kde/plasma/core")
CORE_LOCAL = HOME / ".local/lib/qml/org/kde/plasma/core"
SENSORFACE_SYSTEM = Path("/usr/share/ksysguard/sensorfaces/org.kde.ksysguard.linechart")
SENSORFACE_LOCAL = HOME / ".local/share/ksysguard/sensorfaces/org.kde.ksysguard.linechart"
SERVICE_OVERRIDE = HOME / ".config/systemd/user/plasma-plasmashell.service.d/plasma-glass-qml.conf"
BACKUP = HOME / ".config/plasma-glass-backups/surface-text"
PREFER = b"prefer :/qt/qml/org/kde/plasma/core/\n"


def env():
    return dict(os.environ, XDG_RUNTIME_DIR="/run/user/1000",
                DBUS_SESSION_BUS_ADDRESS="unix:path=/run/user/1000/bus",
                DISPLAY=":0", WAYLAND_DISPLAY="wayland-0")


def run(command, timeout=40):
    return subprocess.run(command, env=env(), text=True, capture_output=True, timeout=timeout)


def patch_plugin(source: Path, target: Path):
    data = source.read_bytes()
    if PREFER not in data:
        raise RuntimeError(f"Unexpected plugin layout: {source}")
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes(data.replace(PREFER, b"#" + b" " * (len(PREFER) - 2) + b"\n"))
    target.chmod(0o755)


def patch_linechart(path: Path):
    text = path.read_text()
    if 'Kirigami.Theme.textColor: "#ffffff"' in text:
        return
    replacements = [
        ("Faces.SensorFace {\n    id: root\n",
         'Faces.SensorFace {\n    id: root\n\n    Kirigami.Theme.inherit: false\n'
         '    Kirigami.Theme.textColor: "#ffffff"\n'),
        ("            level: 2\n", '            level: 2\n            color: "#ffffff"\n'),
        ("                    opacity: 0.75\n",
         '                    color: "#ffffff"\n                    opacity: 0.95\n'),
    ]
    for old, new in replacements:
        if old not in text:
            raise RuntimeError(f"Unexpected linechart layout: {old!r}")
        text = text.replace(old, new, 1)
    path.write_text(text)


def restart_plasma():
    run(["systemctl", "--user", "daemon-reload"])
    result = run(["systemctl", "--user", "restart", "plasma-plasmashell.service"], timeout=45)
    if result.returncode:
        raise RuntimeError(result.stderr.strip())
    time.sleep(10)
    if run(["systemctl", "--user", "is-active", "plasma-plasmashell.service"]).stdout.strip() != "active":
        raise RuntimeError("plasmashell is not active")


def install():
    BACKUP.mkdir(parents=True, exist_ok=True)
    if not (BACKUP / "linechart-FullRepresentation.qml").exists():
        shutil.copy2(SENSORFACE_SYSTEM / "contents/ui/FullRepresentation.qml",
                     BACKUP / "linechart-FullRepresentation.qml")
    CORE_LOCAL.mkdir(parents=True, exist_ok=True)
    for name in ("DefaultToolTip.qml", "DialogBackground.qml", "qmldir"):
        shutil.copy2(HERE / "qml/org/kde/plasma/core" / name, CORE_LOCAL / name)
    qmltypes = CORE_LOCAL / "corebindingsplugin.qmltypes"
    if not qmltypes.exists():
        shutil.copy2(CORE_SYSTEM / "corebindingsplugin.qmltypes", qmltypes)
    patch_plugin(CORE_SYSTEM / "libcorebindingsplugin.so", CORE_LOCAL / "libcorebindingsplugin.so")
    if not SENSORFACE_LOCAL.exists():
        SENSORFACE_LOCAL.parent.mkdir(parents=True, exist_ok=True)
        shutil.copytree(SENSORFACE_SYSTEM, SENSORFACE_LOCAL)
    patch_linechart(SENSORFACE_LOCAL / "contents/ui/FullRepresentation.qml")
    SERVICE_OVERRIDE.parent.mkdir(parents=True, exist_ok=True)
    SERVICE_OVERRIDE.write_text(
        "[Service]\nEnvironment=QML_DISABLE_DISK_CACHE=1\n"
        "Environment=QML2_IMPORT_PATH=%h/.local/lib/qml\n")
    restart_plasma()
    print("Installed white tooltip and system-monitor text; Plasma active")


def restore():
    shutil.rmtree(CORE_LOCAL, ignore_errors=True)
    shutil.rmtree(SENSORFACE_LOCAL, ignore_errors=True)
    shutil.rmtree(SENSORFACE_LOCAL.parent, ignore_errors=True)
    SERVICE_OVERRIDE.unlink(missing_ok=True)
    restart_plasma()
    print("Restored stock tooltip and system-monitor text; Plasma active")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--restore", action="store_true")
    args = parser.parse_args()
    restore() if args.restore else install()
