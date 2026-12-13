#!/usr/bin/python3 -I
"""Install the Linux runtime session with an autonomous rollback."""
import json
import os
import shutil
import signal
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
BASE = Path('/usr/local/lib/glassvpn')
HELPER = BASE / 'glassvpn-helper'
SERVICE = Path('/etc/systemd/system/glassvpn-session.service')
SUDOERS = Path('/etc/sudoers.d/glassvpn')
CLIENT = Path('/home/hangman/.local/bin/glassvpn')
BACKUP_ROOT = Path('/var/lib/glassvpn/install-backup')
LOG = BASE / 'install.log'


def log(message):
    BASE.mkdir(parents=True, exist_ok=True)
    with LOG.open('a') as stream:
        stream.write(datetime.now().isoformat() + ' ' + message + '\n')
    print(message, flush=True)


def run(args, *, check=True, timeout=60, env=None):
    result = subprocess.run(args, capture_output=True, text=True, timeout=timeout, env=env)
    if check and result.returncode:
        raise RuntimeError(f'{Path(args[0]).name} exited with {result.returncode}: {result.stderr[-300:]}')
    return result


def atomic(path, data, mode=0o755):
    path.parent.mkdir(parents=True, exist_ok=True)
    temp = path.with_name(path.name + '.install-new')
    temp.write_bytes(data)
    os.chmod(temp, mode)
    os.replace(temp, path)


def app_pids():
    result = run(['/usr/bin/pgrep', '-f', '^python3 /home/hangman/.local/bin/glassvpn$'], check=False)
    return [int(line) for line in result.stdout.splitlines() if line.strip()]


def stop_app():
    for pid in app_pids():
        os.kill(pid, signal.SIGTERM)
    deadline = time.monotonic() + 45
    while app_pids() and time.monotonic() < deadline:
        time.sleep(0.2)
    if app_pids():
        raise RuntimeError('old Glass VPN client did not exit')


def start_app():
    env = dict(os.environ, DISPLAY=':0', WAYLAND_DISPLAY='wayland-0',
               DBUS_SESSION_BUS_ADDRESS='unix:path=/run/user/1000/bus',
               XDG_RUNTIME_DIR='/run/user/1000')
    run(['/usr/bin/systemd-run', '--system', '--unit=glassvpn-client', '--collect', '--uid=1000',
         '--setenv=DISPLAY=:0', '--setenv=WAYLAND_DISPLAY=wayland-0',
         '--setenv=DBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/1000/bus',
         '--setenv=XDG_RUNTIME_DIR=/run/user/1000', str(CLIENT)], env=env)


def stop_cores():
    if HELPER.exists():
        run([str(HELPER), 'session-stop'], check=False)
        run([str(HELPER), 'stop'], check=False)
    result = run(['/usr/bin/ps', '-axo', 'pid=,args='])
    for line in result.stdout.splitlines():
        fields = line.strip().split(None, 1)
        if len(fields) == 2 and fields[1].split(None, 1)[0] in ('/usr/local/bin/sing-box', '/usr/local/bin/xray'):
            os.kill(int(fields[0]), signal.SIGTERM)


def verify():
    result = run([str(HELPER), 'session-status'])
    data = json.loads(result.stdout)
    if not data.get('active') or not data.get('nft') or not data.get('sing_box'):
        raise RuntimeError('session did not become active')


def restore(snapshot, was_running):
    log('rollback started')
    stop_cores()
    paths = {'helper': HELPER, 'service': SERVICE, 'sudoers': SUDOERS, 'client': CLIENT,
             'polkit': Path('/etc/polkit-1/rules.d/50-glassvpn-resolved.rules')}
    for name, path in paths.items():
        saved = snapshot / name
        if saved.exists():
            atomic(path, saved.read_bytes(), 0o755 if path in (HELPER, CLIENT) else 0o644)
        elif path.exists():
            path.unlink()
    run(['/usr/bin/systemctl', 'daemon-reload'], check=False)
    if was_running:
        start_app()
    log('rollback complete')


def main():
    if os.geteuid() != 0:
        raise RuntimeError('root required')
    if os.environ.get('USER') != 'hangman':
        raise RuntimeError('run with USER=hangman')
    sudoers_text = ('hangman ALL=(root) NOPASSWD: /usr/local/lib/glassvpn/glassvpn-helper start *, '
                    '/usr/local/lib/glassvpn/glassvpn-helper stop, '
                    '/usr/local/lib/glassvpn/glassvpn-helper session-start *, '
                    '/usr/local/lib/glassvpn/glassvpn-helper session-stop, '
                    '/usr/local/lib/glassvpn/glassvpn-helper session-status\n')
    atomic(SUDOERS, sudoers_text.encode(), 0o440)
    run(['/usr/sbin/visudo', '-cf', str(SUDOERS)])
    snapshot = BACKUP_ROOT / datetime.now().strftime('%Y%m%d-%H%M%S')
    snapshot.mkdir(parents=True, mode=0o700)
    paths = {'helper': HELPER, 'service': SERVICE, 'sudoers': SUDOERS, 'client': CLIENT,
             'polkit': Path('/etc/polkit-1/rules.d/50-glassvpn-resolved.rules')}
    for name, path in paths.items():
        if path.exists():
            shutil.copy2(path, snapshot / name)
    was_running = bool(app_pids())
    try:
        if was_running:
            stop_app()
        stop_cores()
        run([str(HERE.parent / 'install.sh')], timeout=300,
            env=dict(os.environ, HOME='/home/hangman', USER='hangman'))
        start_app()
        deadline = time.monotonic() + 90
        while True:
            try:
                verify()
                break
            except (RuntimeError, ValueError, subprocess.SubprocessError):
                if time.monotonic() > deadline:
                    raise
                time.sleep(1)
        log('SUCCESS: runtime session active')
    except Exception as exc:
        log('installation failed: ' + type(exc).__name__ + ': ' + str(exc))
        restore(snapshot, was_running)
        raise
    finally:
        if was_running and not app_pids():
            start_app()


if __name__ == '__main__':
    main()
