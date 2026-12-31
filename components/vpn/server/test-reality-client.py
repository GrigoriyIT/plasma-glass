#!/usr/bin/env python3
import json
import os
import socket
import subprocess
import sys
import time
import urllib.parse
from pathlib import Path

XRAY = '/opt/glassvpn/xray'
EXPECTED_IP = '135.126.99.191'
CONFIG_DIR = Path.home() / 'Library/Application Support/GlassVPN'
LINKS_FILE = CONFIG_DIR / 'oblako-client-links.txt'
LOG_FILE = Path.home() / 'Library/Logs/GlassVPN/oblako-client-test.log'


def parse_link(link):
    url = urllib.parse.urlsplit(link)
    query = urllib.parse.parse_qs(url.query)
    return {
        'name': url.fragment,
        'uuid': url.username,
        'host': url.hostname,
        'port': url.port,
        'flow': query.get('flow', [''])[0],
        'security': query.get('security', ['none'])[0],
        'sni': query.get('sni', [url.hostname])[0],
        'fp': query.get('fp', ['chrome'])[0],
        'pbk': query.get('pbk', [''])[0],
        'sid': query.get('sid', [''])[0],
        'type': query.get('type', ['tcp'])[0],
        'path': query.get('path', ['/'])[0],
        'mode': query.get('mode', ['auto'])[0],
        'alpn': query.get('alpn', [''])[0],
    }


def config_for(server, port):
    user = {'id': server['uuid'], 'encryption': 'none'}
    if server['flow']:
        user['flow'] = server['flow']
    stream = {
        'network': server['type'],
        'security': server['security'],
        'realitySettings': {
            'serverName': server['sni'],
            'fingerprint': server['fp'],
            'publicKey': server['pbk'],
            'shortId': server['sid'],
            'spiderX': '',
        },
    }
    if server['type'] == 'xhttp':
        stream['xhttpSettings'] = {'path': server['path'], 'host': '', 'mode': server['mode']}
    return {
        'log': {'loglevel': 'warning', 'error': str(LOG_FILE), 'access': 'none'},
        'inbounds': [{
            'tag': 'socks',
            'listen': '127.0.0.1',
            'port': port,
            'protocol': 'socks',
            'settings': {'udp': True, 'auth': 'noauth'},
        }],
        'outbounds': [
            {
                'protocol': 'vless',
                'tag': 'proxy',
                'settings': {'vnext': [{'address': server['host'], 'port': server['port'], 'users': [user]}]},
                'streamSettings': stream,
            },
            {'protocol': 'freedom', 'tag': 'direct'},
        ],
        'routing': {
            'domainStrategy': 'AsIs',
            'rules': [{'type': 'field', 'inboundTag': ['socks'], 'outboundTag': 'proxy'}],
        },
    }


def free_port():
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        return sock.getsockname()[1]


def wait_port(port, process):
    for _ in range(60):
        if process.poll() is not None:
            raise RuntimeError(f'xray exited with code {process.returncode}')
        try:
            with socket.create_connection(('127.0.0.1', port), timeout=0.5):
                return
        except OSError:
            time.sleep(0.25)
    raise RuntimeError('xray did not open the local SOCKS port')


def test_profile(server):
    port = free_port()
    config_path = CONFIG_DIR / f'test-{server["name"]}.json'
    config_path.write_text(json.dumps(config_for(server, port)))
    config_path.chmod(0o600)
    process = subprocess.Popen([XRAY, 'run', '-c', str(config_path)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        wait_port(port, process)
        result = subprocess.run(
            [
                'curl', '--socks5-hostname', f'127.0.0.1:{port}', '--max-time', '25',
                '-fsS', 'https://api.ipify.org',
            ],
            text=True,
            capture_output=True,
            timeout=30,
        )
        if result.returncode:
            raise RuntimeError(f'curl failed with code {result.returncode}')
        actual_ip = result.stdout.strip()
        if actual_ip != EXPECTED_IP:
            raise RuntimeError(f'unexpected external IP {actual_ip}')
    finally:
        process.terminate()
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=5)
        config_path.unlink(missing_ok=True)


def main():
    LOG_FILE.parent.mkdir(parents=True, exist_ok=True)
    LOG_FILE.touch()
    LOG_FILE.chmod(0o600)
    servers = [parse_link(line.strip()) for line in LINKS_FILE.read_text().splitlines() if line.strip()]
    failed = []
    for server in servers:
        try:
            test_profile(server)
            print(f'{server["name"]}: OK')
        except Exception as error:
            failed.append(server['name'])
            print(f'{server["name"]}: FAIL ({error})')
    return 1 if failed else 0


if __name__ == '__main__':
    sys.exit(main())
