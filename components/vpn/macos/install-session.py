#!/usr/bin/python3 -I
"""Install the runtime-session update with a local, autonomous rollback."""
import argparse
import json
import os
import plistlib
import pwd
import shutil
import signal
import stat
import subprocess
import time
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
BASE = Path('/opt/glassvpn')
DAEMON = Path('/Library/LaunchDaemons/local.glassvpn.cleanup.plist')
SUDOERS = Path('/etc/sudoers.d/glassvpn')
PF_CONF = Path('/etc/pf.conf')
PF_ANCHOR = Path('/etc/pf.anchors/glassvpn.session')
LOG = BASE / 'session-install.log'


def log(message):
    line = datetime.now().isoformat() + ' ' + message
    with LOG.open('a') as stream:
        stream.write(line + '\n')
    print(line, flush=True)


def run(args, *, check=True, timeout=45, env=None):
    result = subprocess.run(args, capture_output=True, text=True, timeout=timeout, env=env)
    if check and result.returncode:
        raise RuntimeError(f'{Path(args[0]).name} exited with {result.returncode}')
    return result


def atomic(path, data, mode=0o644, uid=0, gid=0):
    path.parent.mkdir(parents=True, exist_ok=True)
    temp = path.with_name(path.name + '.install-new')
    if temp.exists() or temp.is_symlink():
        temp.unlink()
    fd = os.open(temp, os.O_CREAT | os.O_EXCL | os.O_WRONLY, mode)
    with os.fdopen(fd, 'wb') as stream:
        stream.write(data if isinstance(data, bytes) else data.encode())
        stream.flush()
        os.fsync(stream.fileno())
    os.chown(temp, uid, gid)
    os.chmod(temp, mode)
    os.replace(temp, path)


def tray_pids(account):
    executable = Path(account.pw_dir) / 'Applications/Glass VPN.app/Contents/MacOS/Glass VPN'
    result = run(['/bin/ps', '-axo', 'uid=,pid=,comm='])
    pids = []
    for line in result.stdout.splitlines():
        fields = line.strip().split(None, 2)
        if len(fields) == 3 and fields[0] == str(account.pw_uid) and fields[2] == str(executable):
            pids.append(int(fields[1]))
    return pids


def stop_tray(account):
    for pid in tray_pids(account):
        os.kill(pid, signal.SIGTERM)
    for _ in range(450):
        if not tray_pids(account):
            return
        time.sleep(0.1)
    raise RuntimeError('Glass VPN did not exit')


def open_tray(account):
    app = Path(account.pw_dir) / 'Applications/Glass VPN.app'
    run(['/bin/launchctl', 'asuser', str(account.pw_uid), '/usr/bin/sudo', '-u',
         account.pw_name, '/usr/bin/open', '-a', str(app)])
    for _ in range(900):
        if tray_pids(account):
            return
        time.sleep(0.1)
    raise RuntimeError('Glass VPN did not start')


def stop_cores():
    helper = BASE / 'glassvpn-helper'
    if helper.exists():
        run([str(helper), 'session-stop'], check=False, timeout=60)
        run([str(helper), 'stop'], check=False, timeout=60)


def install(account, sudoers_text):
    atomic(BASE / 'glassvpn-helper', (HERE / 'glassvpn-helper').read_bytes(), 0o755)
    client = Path(account.pw_dir) / 'Library/Application Support/GlassVPN/glassvpn.py'
    atomic(client, (HERE.parent / 'glassvpn.py').read_bytes(), 0o755, account.pw_uid, account.pw_gid)
    portable = client.with_name('portable.py')
    atomic(portable, (HERE.parent / 'portable.py').read_bytes(), 0o600, account.pw_uid, account.pw_gid)
    candidate = BASE / 'run/install-sudoers'
    atomic(candidate, sudoers_text, 0o440)
    run(['/usr/sbin/visudo', '-cf', str(candidate)])
    atomic(SUDOERS, sudoers_text, 0o440)
    candidate.unlink(missing_ok=True)
    plist = plistlib.loads((HERE / 'local.glassvpn.cleanup.plist').read_bytes())
    if plist.get('ProgramArguments') != [str(BASE / 'glassvpn-helper'), 'session-watch'] or not plist.get('KeepAlive'):
        raise RuntimeError('unexpected watchdog plist')
    atomic(DAEMON, plistlib.dumps(plist), 0o644)
    run(['/bin/launchctl', 'bootout', 'system', str(DAEMON)], check=False)
    run(['/bin/launchctl', 'bootstrap', 'system', str(DAEMON)])


def verify_session():
    result = run([str(BASE / 'glassvpn-helper'), 'session-status'])
    data = json.loads(result.stdout)
    if not data.get('active') or not data.get('pf'):
        raise RuntimeError('session did not become active')


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--uid', type=int)
    args = parser.parse_args()
    if os.geteuid() != 0:
        raise RuntimeError('administrator authorization is required')
    uid = args.uid if args.uid is not None else os.stat('/dev/console').st_uid
    account = pwd.getpwuid(uid)
    if uid <= 0:
        raise RuntimeError('no desktop user')
    BASE.mkdir(mode=0o755, exist_ok=True)
    snapshot = BASE / 'session-install-backup' / datetime.now().strftime('%Y%m%d-%H%M%S')
    snapshot.mkdir(parents=True, mode=0o700)
    client = Path(account.pw_dir) / 'Library/Application Support/GlassVPN/glassvpn.py'
    portable = client.with_name('portable.py')
    paths = [BASE / 'glassvpn-helper', client, portable, SUDOERS, DAEMON, PF_CONF]
    for path in paths:
        if path.exists():
            shutil.copy2(path, snapshot / path.name)
    anchor_existed = PF_ANCHOR.exists()
    if anchor_existed:
        shutil.copy2(PF_ANCHOR, snapshot / PF_ANCHOR.name)
    (snapshot / 'anchor-absent').write_text(str(not anchor_existed))
    os.chmod(snapshot, 0o700)
    was_running = bool(tray_pids(account))
    username = account.pw_name
    sudoers = (f'{username} ALL=(root) NOPASSWD: {BASE}/glassvpn-helper start *, '
               f'{BASE}/glassvpn-helper stop, {BASE}/glassvpn-helper session-start *, '
               f'{BASE}/glassvpn-helper session-stop, {BASE}/glassvpn-helper session-status\n')
    log('update started')
    try:
        if was_running:
            stop_tray(account)
        stop_cores()
        install(account, sudoers)
        open_tray(account)
        for _ in range(90):
            try:
                verify_session()
                break
            except (RuntimeError, subprocess.SubprocessError, ValueError):
                time.sleep(1)
        else:
            raise RuntimeError('session verification timed out')
        log('SUCCESS: runtime session active')
    except Exception as exc:
        log('update failed: ' + type(exc).__name__ + '; restoring previous version')
        try:
            stop_tray(account)
        except Exception:
            pass
        stop_cores()
        for path in paths:
            saved = snapshot / path.name
            if saved.exists():
                atomic(path, saved.read_bytes(), stat.S_IMODE(saved.stat().st_mode),
                       account.pw_uid if path in (client, portable) else 0,
                       account.pw_gid if path in (client, portable) else 0)
        if not anchor_existed:
            PF_ANCHOR.unlink(missing_ok=True)
        run(['/sbin/pfctl', '-f', str(PF_CONF)], check=False)
        run(['/bin/launchctl', 'bootout', 'system', str(DAEMON)], check=False)
        run(['/bin/launchctl', 'bootstrap', 'system', str(DAEMON)], check=False)
        if was_running:
            open_tray(account)
        log('ROLLBACK COMPLETE')
        raise
    finally:
        if was_running and not tray_pids(account):
            open_tray(account)


if __name__ == '__main__':
    main()
