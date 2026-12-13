#!/usr/bin/python3 -I
"""Autonomous macOS runtime fault tests. Requires root and a configured Glass VPN."""
import json
import os
import pwd
import shutil
import signal
import subprocess
import time
from datetime import datetime, timezone
from pathlib import Path

BASE = Path('/opt/glassvpn')
HELPER = BASE / 'glassvpn-helper'
REPORT = Path('/var/log/glassvpn/runtime-test.json')
LOG = Path('/var/log/glassvpn/runtime-test.log')
TEST_DOMAIN = 'one.one.one.one'
TEST_IP = '1.1.1.1'


def log(message):
    line = datetime.now(timezone.utc).isoformat() + ' ' + message
    with LOG.open('a') as stream:
        stream.write(line + '\n')
    print(line, flush=True)


def run(args, *, check=True, timeout=45, env=None):
    result = subprocess.run(args, capture_output=True, text=True, timeout=timeout, env=env)
    if check and result.returncode:
        raise RuntimeError(f'{Path(args[0]).name} exited with {result.returncode}: {result.stderr[-200:]}')
    return result


def atomic(path, data, uid, gid):
    temp = path.with_name(path.name + '.runtime-test-new')
    temp.write_text(data)
    os.chown(temp, uid, gid)
    os.chmod(temp, 0o600)
    os.replace(temp, path)


def app_pids(account):
    executable = Path(account.pw_dir) / 'Applications/Glass VPN.app/Contents/MacOS/Glass VPN'
    result = run(['/bin/ps', '-axo', 'uid=,pid=,comm='])
    pids = []
    for line in result.stdout.splitlines():
        fields = line.strip().split(None, 2)
        if len(fields) == 3 and fields[0] == str(account.pw_uid) and fields[2] == str(executable):
            pids.append(int(fields[1]))
    return pids


def core_pids(name):
    executable = str(BASE / name)
    result = run(['/bin/ps', '-axo', 'pid=,comm='])
    return [int(line.strip().split(None, 1)[0]) for line in result.stdout.splitlines()
            if len(line.strip().split(None, 1)) == 2 and line.strip().split(None, 1)[1] == executable]


def wait_for(predicate, seconds=30, description='condition'):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if predicate():
            return True
        time.sleep(0.2)
    raise RuntimeError('timeout waiting for ' + description)


def session_active():
    result = run([str(HELPER), 'session-status'], check=False)
    try:
        data = json.loads(result.stdout)
        return data.get('active') is True and data.get('pf') is True
    except ValueError:
        return False


def open_app(account):
    app = Path(account.pw_dir) / 'Applications/Glass VPN.app'
    run(['/bin/launchctl', 'asuser', str(account.pw_uid), '/usr/bin/sudo', '-u',
         account.pw_name, '/usr/bin/open', '-a', str(app)])
    wait_for(lambda: app_pids(account) and session_active(), 60, 'active client session')


def stop_app(account, hard=False):
    pids = app_pids(account)
    for pid in pids:
        os.kill(pid, signal.SIGKILL if hard else signal.SIGTERM)
    wait_for(lambda: not app_pids(account), 60, 'client exit')


def physical_interface():
    route = run(['/sbin/route', '-n', 'get', 'default']).stdout
    interface = next((line.split(':', 1)[1].strip() for line in route.splitlines()
                      if line.strip().startswith('interface:')), '')
    if not interface or interface.startswith('utun'):
        raise RuntimeError('no physical default interface')
    return interface


def user_probe(account, interface, host=TEST_IP, http_host=TEST_DOMAIN, timeout=3):
    code = r'''import socket,sys
host,http_host,iface,timeout=sys.argv[1:]
s=socket.socket(socket.AF_INET,socket.SOCK_STREAM)
s.settimeout(float(timeout))
try:
 if iface:
  index=socket.if_nametoindex(iface)
  s.setsockopt(socket.IPPROTO_IP,25,index)
  assert s.getsockopt(socket.IPPROTO_IP,25)==index
 s.connect((host,80))
 s.sendall(('HEAD / HTTP/1.1\r\nHost: '+http_host+'\r\nConnection: close\r\n\r\n').encode())
 print('HTTP' if s.recv(32).startswith(b'HTTP/') else 'NOHTTP')
except OSError as e:
 print(type(e).__name__)
finally:
 s.close()
'''
    result = run(['/usr/bin/sudo', '-u', account.pw_name, '/usr/bin/python3', '-c', code,
                  host, http_host, interface or '', str(timeout)], timeout=timeout + 5)
    return result.stdout.strip()


def continuous_probe(account, interface, seconds):
    code = r'''import socket,sys,time
iface,seconds=sys.argv[1],float(sys.argv[2])
end=time.monotonic()+seconds
attempts=0
while time.monotonic()<end:
 attempts+=1
 s=socket.socket(socket.AF_INET,socket.SOCK_STREAM)
 s.settimeout(1)
 try:
  index=socket.if_nametoindex(iface)
  s.setsockopt(socket.IPPROTO_IP,25,index)
  assert s.getsockopt(socket.IPPROTO_IP,25)==index
  s.connect(('1.1.1.1',80))
  s.sendall(b'HEAD / HTTP/1.1\r\nHost: one.one.one.one\r\nConnection: close\r\n\r\n')
  if s.recv(32).startswith(b'HTTP/'):
   print('ESCAPED',flush=True)
 except OSError:
  pass
 finally:
  s.close()
 time.sleep(.05)
print('ATTEMPTS',attempts,flush=True)
'''
    return subprocess.Popen(['/usr/bin/sudo', '-u', account.pw_name, '/usr/bin/python3', '-c', code,
                             interface, str(seconds)], stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)


def stop_capture(capture):
    if capture.poll() is None:
        capture.kill()
    try:
        capture.wait(timeout=5)
    finally:
        capture._output_stream.close()


def stop_stale_captures():
    result = run(['/bin/ps', '-axo', 'pid=,command='])
    for line in result.stdout.splitlines():
        fields = line.strip().split(None, 1)
        if len(fields) == 2 and fields[1].startswith('/usr/sbin/tcpdump ') and 'host 1.1.1.1' in fields[1]:
            os.kill(int(fields[0]), signal.SIGKILL)


def guard_config(source):
    config = json.loads(source.read_text())
    route = config['route']
    for rule in route['rules']:
        if rule.get('outbound') == 'vpn-only':
            rule.pop('outbound', None)
            rule['action'] = 'reject'
    route['final'] = 'direct'
    config['dns']['final'] = 'local'
    return config


def add_blackhole(endpoint):
    route = run(['/sbin/route', '-n', 'get', endpoint]).stdout
    if 'lo0' in route:
        raise RuntimeError('VPN endpoint is already blackholed')
    run(['/sbin/route', 'add', '-host', endpoint, '127.0.0.1'])


def remove_blackhole(endpoint):
    subprocess.run(['/sbin/route', 'delete', '-host', endpoint], capture_output=True, timeout=15)


def main():
    if os.geteuid() != 0:
        raise RuntimeError('administrator authorization is required')
    uid = os.stat('/dev/console').st_uid
    account = pwd.getpwuid(uid)
    stop_stale_captures()
    settings = Path(account.pw_dir) / 'Library/Application Support/GlassVPN/settings.json'
    original = settings.read_bytes()
    original_running = bool(app_pids(account))
    interface = physical_interface()
    endpoint = json.loads((Path(account.pw_dir) / 'Library/Logs/GlassVPN/xray.json').read_text())['outbounds'][0]['settings']['vnext'][0]['address']
    desktop_config = Path(account.pw_dir) / 'Library/Logs/GlassVPN/sing-box.json'
    normal_path = BASE / 'run/runtime-normal.json'
    guard_path = BASE / 'run/runtime-guard.json'
    xray_test_path = BASE / 'run/xray.json'
    report = {'interface': interface, 'tests': {}, 'started_at': datetime.now(timezone.utc).isoformat()}
    capture = None
    worker = None
    suspended = []
    blackhole = False
    try:
        data = json.loads(original)
        data['vpn_only'] = list(dict.fromkeys(data.get('vpn_only', []) + [TEST_DOMAIN]))
        data['fallback_direct'] = True
        atomic(settings, json.dumps(data, ensure_ascii=False, indent=2) + '\n', uid, account.pw_gid)
        if original_running:
            stop_app(account)
        open_app(account)
        wait_for(session_active, 30, 'PF after test rule installation')
        normal = json.loads(desktop_config.read_text())
        guard = guard_config(desktop_config)
        for path, config in ((normal_path, normal), (guard_path, guard)):
            path.write_text(json.dumps(config))
            os.chown(path, uid, account.pw_gid)
            os.chmod(path, 0o600)
        shutil.copy2(Path(account.pw_dir) / 'Library/Logs/GlassVPN/xray.json', xray_test_path)
        os.chown(xray_test_path, uid, account.pw_gid)
        result = user_probe(account, interface)
        if result == 'HTTP':
            raise RuntimeError('direct physical probe escaped at session start')
        report['tests']['startup_barrier'] = {'direct_probe': result}
        log('startup barrier passed')

        capture_path = BASE / 'run/runtime-capture.pcap'
        capture_log = capture_path.open('w')
        capture = subprocess.Popen(['/usr/sbin/tcpdump', '-i', interface, '-n', '-q', '-l', '-s', '64',
                                    'ip', 'host', TEST_IP], stdout=capture_log, stderr=subprocess.DEVNULL,
                                   text=True)
        capture._output_stream = capture_log
        time.sleep(1)
        for pid in app_pids(account):
            os.kill(pid, signal.SIGSTOP)
            suspended.append(pid)
        seconds = 20
        worker = continuous_probe(account, interface, seconds)
        started = time.monotonic()
        cycles = 0
        env = dict(os.environ, SUDO_UID=str(uid))
        while time.monotonic() - started < seconds - 2:
            run([str(HELPER), 'start', str(guard_path)], timeout=45, env=env)
            run([str(HELPER), 'start', str(normal_path)], timeout=45, env=env)
            cycles += 1
        for pid in suspended:
            os.kill(pid, signal.SIGCONT)
        suspended.clear()
        output = worker.communicate(timeout=10)[0]
        worker = None
        stop_capture(capture)
        capture = None
        packets = sum(1 for line in capture_path.read_text().splitlines() if TEST_IP in line)
        if 'ESCAPED' in output or packets:
            raise RuntimeError(f'physical leak: packets={packets}, probe={output[-200:]}')
        report['tests']['tun_replacement'] = {'cycles': cycles, 'physical_packets': packets}
        log(f'TUN replacement passed: {cycles} cycles')

        add_blackhole(endpoint)
        blackhole = True
        for pid in core_pids('xray'):
            os.kill(pid, signal.SIGTERM)
        wait_for(lambda: json.loads(desktop_config.read_text())['route']['final'] == 'direct',
                 60, 'direct fallback')
        blocked = user_probe(account, '', timeout=4)
        direct = user_probe(account, '', host='www.cbr-xml-daily.ru', http_host='www.cbr-xml-daily.ru', timeout=8)
        if blocked == 'HTTP' or direct != 'HTTP':
            raise RuntimeError(f'fallback routing failed: vpn_only={blocked}, other={direct}')
        report['tests']['server_failure'] = {'vpn_only': blocked, 'other_traffic': direct}
        remove_blackhole(endpoint)
        blackhole = False
        wait_for(lambda: json.loads(desktop_config.read_text())['route']['final'] == 'proxy',
                 90, 'VPN recovery')
        report['tests']['server_recovery'] = True
        log('server failure and recovery passed')

        old_xray = core_pids('xray')
        if old_xray:
            os.kill(old_xray[-1], signal.SIGKILL)
            wait_for(lambda: core_pids('xray') and old_xray[-1] not in core_pids('xray'), 30,
                     'Xray restart')
        old_sb = core_pids('sing-box')
        if old_sb:
            os.kill(old_sb[-1], signal.SIGKILL)
            wait_for(lambda: core_pids('sing-box') and old_sb[-1] not in core_pids('sing-box'), 60,
                     'sing-box restart')
        if not session_active() or user_probe(account, interface) == 'HTTP':
            raise RuntimeError('barrier lost during core recovery')
        report['tests']['core_crashes'] = True
        log('core crash recovery passed')

        stop_app(account, hard=True)
        wait_for(lambda: session_active() is False and not core_pids('xray') and not core_pids('sing-box'),
                 30, 'watchdog crash cleanup')
        direct = user_probe(account, '', host='www.cbr-xml-daily.ru', http_host='www.cbr-xml-daily.ru', timeout=8)
        if direct != 'HTTP':
            raise RuntimeError('direct networking did not recover after client crash')
        report['tests']['client_crash_cleanup'] = {'direct': direct}
        open_app(account)
        stop_app(account)
        wait_for(lambda: not core_pids('xray') and not core_pids('sing-box'), 30, 'clean exit cores')
        if session_active():
            raise RuntimeError('PF remains active after clean exit')
        direct = user_probe(account, '', host='www.cbr-xml-daily.ru', http_host='www.cbr-xml-daily.ru', timeout=8)
        if direct != 'HTTP':
            raise RuntimeError('direct networking failed after clean exit')
        report['tests']['clean_exit'] = {'direct': direct}
        log('client crash and clean exit passed')
        report['success'] = True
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
            try:
                worker.kill()
                worker.wait(timeout=5)
            except Exception as exc:
                log('probe cleanup: ' + type(exc).__name__)
        if capture:
            try:
                stop_capture(capture)
            except Exception as exc:
                log('capture cleanup: ' + type(exc).__name__)
        if blackhole:
            remove_blackhole(endpoint)
        restored = json.loads(original)
        restored['vpn_only'] = [entry for entry in restored.get('vpn_only', []) if entry != TEST_DOMAIN]
        atomic(settings, json.dumps(restored, ensure_ascii=False, indent=2) + '\n', uid, account.pw_gid)
        for path in (normal_path, guard_path, xray_test_path):
            path.unlink(missing_ok=True)
        if original_running:
            try:
                if app_pids(account):
                    stop_app(account)
                open_app(account)
                wait_for(session_active, 45, 'final client restoration')
                report['client_restored'] = True
            except Exception as exc:
                report['client_restored'] = False
                log('failed to restore client: ' + type(exc).__name__)
        elif app_pids(account):
            stop_app(account)
            report['client_restored'] = True
        REPORT.write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
        os.chmod(REPORT, 0o600)
        log('runtime test finished; settings and routes restored')


if __name__ == '__main__':
    main()
