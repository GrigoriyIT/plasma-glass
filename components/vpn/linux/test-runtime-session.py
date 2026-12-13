#!/usr/bin/python3 -I
"""Autonomous Linux runtime tests for Glass VPN. Requires root."""
import json
import os
import signal
import subprocess
import time
from datetime import datetime, timezone
from pathlib import Path

BASE = Path('/usr/local/lib/glassvpn')
HELPER = BASE / 'glassvpn-helper'
REPORT = Path('/var/log/glassvpn/runtime-test.json')
TEST_DOMAIN = 'one.one.one.one'
TEST_IP = '1.1.1.1'


def run(args, *, check=True, timeout=45, env=None):
    result = subprocess.run(args, capture_output=True, text=True, timeout=timeout, env=env)
    if check and result.returncode:
        raise RuntimeError(f'{args[0]} exited {result.returncode}: {result.stderr[-300:]}')
    return result


def log(message):
    print(datetime.now(timezone.utc).isoformat() + ' ' + message, flush=True)


def app_pids():
    result = run(['/usr/bin/pgrep', '-f', '^python3 /home/hangman/.local/bin/glassvpn$'], check=False)
    return [int(line) for line in result.stdout.splitlines() if line.strip()]


def cores(name):
    result = run(['/usr/bin/ps', '-axo', 'pid=,args='])
    pids = []
    for line in result.stdout.splitlines():
        fields = line.strip().split(None, 1)
        if len(fields) == 2 and fields[1].split(None, 1)[0] == f'/usr/local/bin/{name}':
            pids.append(int(fields[0]))
    return pids


def wait_for(predicate, seconds=30, description='condition'):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if predicate():
            return
        time.sleep(0.2)
    raise RuntimeError('timeout: ' + description)


def active():
    result = run([str(HELPER), 'session-status'], check=False)
    try:
        data = json.loads(result.stdout)
        return data.get('active') is True and data.get('nft') is True
    except ValueError:
        return False


def open_app():
    run(['/usr/bin/systemctl', 'stop', 'glassvpn-client'], check=False)
    run(['/usr/bin/systemd-run', '--system', '--unit=glassvpn-client', '--collect', '--uid=1000',
         '--setenv=DISPLAY=:0', '--setenv=WAYLAND_DISPLAY=wayland-0',
         '--setenv=DBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/1000/bus',
         '--setenv=XDG_RUNTIME_DIR=/run/user/1000', '/home/hangman/.local/bin/glassvpn'])
    wait_for(lambda: app_pids() and active(), 60, 'active session')


def stop_app(hard=False):
    for pid in app_pids():
        os.kill(pid, signal.SIGKILL if hard else signal.SIGTERM)
    run(['/usr/bin/systemctl', 'stop', 'glassvpn-client'], check=False)
    wait_for(lambda: not app_pids(), 45, 'client exit')


def physical_interface():
    result = run(['/sbin/ip', 'route', 'show', 'default']).stdout
    for line in result.splitlines():
        parts = line.split()
        if 'dev' in parts:
            interface = parts[parts.index('dev') + 1]
            if interface != 'glassvpn0':
                return interface
    raise RuntimeError('no physical default interface')


def probe(interface='', host=TEST_IP, http_host=TEST_DOMAIN, timeout=4):
    code = r'''import socket,sys
host,http_host,iface,timeout=sys.argv[1:]
s=socket.socket(socket.AF_INET,socket.SOCK_STREAM)
s.settimeout(float(timeout))
try:
 if iface: s.setsockopt(socket.SOL_SOCKET,25,iface.encode()+b'\0')
 s.connect((host,80))
 s.sendall(('HEAD / HTTP/1.1\r\nHost: '+http_host+'\r\nConnection: close\r\n\r\n').encode())
 print('HTTP' if s.recv(32).startswith(b'HTTP/') else 'NOHTTP')
except OSError as e:
 print(type(e).__name__)
finally:
 s.close()
'''
    args = ['/usr/bin/python3', '-c', code, host, http_host, interface, str(timeout)]
    if interface:
        args = ['/usr/bin/setpriv', '--reuid=1000', '--regid=1000', '--clear-groups',
                '--ambient-caps=+net_raw'] + args
    else:
        args = ['/usr/sbin/runuser', '-u', 'hangman', '--'] + args
    return run(args, timeout=timeout + 8).stdout.strip()


def continuous_probe(interface, seconds):
    code = r'''import socket,sys,time
iface,seconds=sys.argv[1],float(sys.argv[2])
end=time.monotonic()+seconds
while time.monotonic()<end:
 s=socket.socket(socket.AF_INET,socket.SOCK_STREAM)
 s.settimeout(1)
 try:
  s.setsockopt(socket.SOL_SOCKET,25,iface.encode()+b'\0')
  s.connect(('1.1.1.1',80))
  s.sendall(b'HEAD / HTTP/1.1\r\nHost: one.one.one.one\r\nConnection: close\r\n\r\n')
  if s.recv(32).startswith(b'HTTP/'):
   print('ESCAPED',flush=True)
 except OSError:
  pass
 finally:
  s.close()
 time.sleep(.05)
'''
    return subprocess.Popen(['/usr/bin/setpriv', '--reuid=1000', '--regid=1000', '--clear-groups',
                             '--ambient-caps=+net_raw', '/usr/bin/python3', '-c', code, interface, str(seconds)],
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)


def stop_capture(process):
    if process.poll() is None:
        process.kill()
    process.wait(timeout=5)
    process._output.close()


def main():
    if os.geteuid() != 0:
        raise RuntimeError('root required')
    settings = Path('/home/hangman/.config/glassvpn/settings.json')
    original = settings.read_bytes()
    original_running = bool(app_pids())
    interface = physical_interface()
    desktop = Path('/home/hangman/.local/state/glassvpn/sing-box.json')
    xray = Path('/home/hangman/.local/state/glassvpn/xray.json')
    endpoint = json.loads(xray.read_text())['outbounds'][0]['settings']['vnext'][0]['address']
    normal_path = Path('/run/glassvpn/runtime-normal.json')
    guard_path = Path('/run/glassvpn/runtime-guard.json')
    xray_test = Path('/run/glassvpn/xray.json')
    report = {'interface': interface, 'tests': {}}
    original_xray = xray.read_bytes()
    original_servers = None
    capture = worker = None
    suspended = []
    try:
        data = json.loads(original)
        data['vpn_only'] = list(dict.fromkeys(data.get('vpn_only', []) + [TEST_DOMAIN]))
        data['fallback_direct'] = True
        settings.write_text(json.dumps(data, ensure_ascii=False, indent=2))
        if original_running:
            stop_app()
        open_app()
        normal = json.loads(desktop.read_text())
        guard = json.loads(desktop.read_text())
        for rule in guard['route']['rules']:
            if rule.get('outbound') == 'vpn-only':
                rule.pop('outbound', None)
                rule['action'] = 'reject'
        guard['route']['final'] = 'direct'
        guard['dns']['final'] = 'local'
        for path, config in ((normal_path, normal), (guard_path, guard)):
            path.write_text(json.dumps(config))
            os.chown(path, 1000, 1000)
            os.chmod(path, 0o600)
        xray_test.write_bytes(xray.read_bytes())
        os.chown(xray_test, 1000, 1000)
        result = probe(interface)
        if result == 'HTTP':
            raise RuntimeError('physical probe escaped at startup')
        report['tests']['startup'] = result
        log('startup barrier passed')

        capture_path = Path('/run/glassvpn/runtime-capture.log')
        capture_log = capture_path.open('w')
        capture = subprocess.Popen(['/usr/bin/tcpdump', '-i', interface, '-n', '-q', '-l', '-s', '64',
                                    'host', TEST_IP], stdout=capture_log, stderr=subprocess.DEVNULL, text=True)
        capture._output = capture_log
        time.sleep(1)
        for pid in app_pids():
            os.kill(pid, signal.SIGSTOP)
            suspended.append(pid)
        worker = continuous_probe(interface, 20)
        started = time.monotonic()
        cycles = 0
        env = dict(os.environ, SUDO_UID='1000')
        while time.monotonic() - started < 18:
            run([str(HELPER), 'start', str(guard_path)], env=env)
            run([str(HELPER), 'start', str(normal_path)], env=env)
            cycles += 1
        for pid in suspended:
            os.kill(pid, signal.SIGCONT)
        suspended.clear()
        output = worker.communicate(timeout=10)[0]
        worker = None
        stop_capture(capture)
        capture = None
        packets = sum(TEST_IP in line for line in capture_path.read_text().splitlines())
        if 'ESCAPED' in output or packets:
            raise RuntimeError(f'physical leak: packets={packets}')
        report['tests']['tun_cycles'] = cycles
        log(f'TUN replacement passed: {cycles} cycles')

        servers_path = Path('/home/hangman/.config/glassvpn/servers.json')
        original_servers = servers_path.read_bytes()
        broken = json.loads(original_servers)
        selected = json.loads(settings.read_text()).get('selected')
        for server in broken:
            server['port'] = 1
        servers_path.write_text(json.dumps(broken, ensure_ascii=False, indent=2))
        stop_app()
        open_app()
        wait_for(lambda: json.loads(desktop.read_text())['route']['final'] == 'direct', 60, 'fallback')
        blocked = probe()
        direct = probe(host=TEST_IP, http_host='cloudflare.com', timeout=8)
        if blocked == 'HTTP' or direct != 'HTTP':
            raise RuntimeError(f'fallback failed: blocked={blocked}, direct={direct}')
        report['tests']['fallback'] = {'blocked': blocked, 'direct': direct}
        servers_path.write_bytes(original_servers)
        stop_app()
        open_app()
        wait_for(lambda: json.loads(desktop.read_text())['route']['final'] == 'proxy', 90, 'recovery')
        log('server failure and recovery passed')
        time.sleep(5)

        old_xray = cores('xray')
        if old_xray:
            os.kill(old_xray[-1], signal.SIGKILL)
            wait_for(lambda: cores('xray') and old_xray[-1] not in cores('xray'), 30, 'Xray restart')
        old_sb = cores('sing-box')
        if old_sb:
            os.kill(old_sb[-1], signal.SIGKILL)
            wait_for(lambda: cores('sing-box') and old_sb[-1] not in cores('sing-box'), 60, 'sing-box restart')
        if not active() or probe(interface) == 'HTTP':
            raise RuntimeError('barrier lost during core recovery')
        report['tests']['core_crashes'] = True
        log('core crash recovery passed')

        stop_app(hard=True)
        wait_for(lambda: not active() and not cores('xray') and not cores('sing-box'), 30, 'crash cleanup')
        direct = probe(host=TEST_IP, http_host='cloudflare.com', timeout=8)
        if direct != 'HTTP':
            raise RuntimeError('direct networking failed after client crash')
        report['tests']['client_crash'] = direct
        open_app()
        stop_app()
        wait_for(lambda: not cores('xray') and not cores('sing-box'), 30, 'clean exit cores')
        if active():
            raise RuntimeError('session remains after clean exit')
        direct = probe(host=TEST_IP, http_host='cloudflare.com', timeout=8)
        if direct != 'HTTP':
            raise RuntimeError('direct networking failed after clean exit')
        report['tests']['clean_exit'] = direct
        report['success'] = True
        log('client crash and clean exit passed')
    except Exception as exc:
        report['success'] = False
        report['error'] = type(exc).__name__ + ': ' + str(exc)
        log(report['error'])
        raise
    finally:
        for pid in suspended:
            try:
                os.kill(pid, signal.SIGCONT)
            except ProcessLookupError:
                pass
        if worker and worker.poll() is None:
            worker.kill()
            worker.wait(timeout=5)
        if capture:
            try:
                stop_capture(capture)
            except Exception:
                pass
        if original_servers is not None:
            servers_path.write_bytes(original_servers)
        xray.write_bytes(original_xray)
        restored = json.loads(original)
        restored['vpn_only'] = [entry for entry in restored.get('vpn_only', []) if entry != TEST_DOMAIN]
        settings.write_text(json.dumps(restored, ensure_ascii=False, indent=2))
        for path in (normal_path, guard_path, xray_test):
            path.unlink(missing_ok=True)
        if original_running:
            try:
                if app_pids():
                    stop_app()
                open_app()
                report['client_restored'] = True
            except Exception as exc:
                report['client_restored'] = False
                log('client restore failed: ' + type(exc).__name__)
        elif app_pids():
            stop_app()
            report['client_restored'] = True
        REPORT.write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
        os.chmod(REPORT, 0o600)
        log('runtime test finished; settings and routes restored')


if __name__ == '__main__':
    main()
