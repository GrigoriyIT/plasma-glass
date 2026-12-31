#!/bin/bash
set -Eeuo pipefail

DOMAIN=yagrbo.forum
LOG=/var/log/oblako-reality-config.log
STATUS=/root/oblako-reality-config.status
BACKUP=/root/oblako-reality-backup
umask 077

mkdir -p "$BACKUP" /var/log
: >"$LOG"
chmod 600 "$LOG"
printf 'running\n' >"$STATUS"

log() {
    printf '%s %s\n' "$(date -Is)" "$*" >>"$LOG"
}

rollback() {
    rc=$?
    if [[ $rc -eq 0 ]]; then
        return 0
    fi
    log "Configuration failed rc=$rc; rollback started"
    systemctl stop x-ui 2>/dev/null || true
    if [[ -f "$BACKUP/x-ui.db" ]]; then
        cp -a "$BACKUP/x-ui.db" /etc/x-ui/x-ui.db
    fi
    rm -f /etc/nginx/sites-enabled/site /etc/nginx/sites-available/site
    if [[ -e "$BACKUP/default-site" ]]; then
        cp -a "$BACKUP/default-site" /etc/nginx/sites-enabled/default
    fi
    if [[ ! -d "$BACKUP/certificate-existed" ]]; then
        rm -rf "/etc/letsencrypt/live/$DOMAIN" "/etc/letsencrypt/archive/$DOMAIN" "/etc/letsencrypt/renewal/$DOMAIN.conf"
    fi
    ufw delete allow 9443/tcp >>"$LOG" 2>&1 || true
    systemctl start x-ui 2>/dev/null || true
    systemctl reload nginx 2>/dev/null || true
    printf 'failed rc=%s\n' "$rc" >"$STATUS"
    log "Rollback finished"
    exit "$rc"
}
trap rollback EXIT

[[ $EUID -eq 0 ]]
systemctl is-active --quiet x-ui
[[ -f /etc/x-ui/install-result.env ]]
[[ -f /etc/x-ui/x-ui.db ]]
[[ "$(getent ahostsv4 "$DOMAIN" | awk 'NR==1{print $1}')" == 135.126.99.191 ]]

sqlite3 /etc/x-ui/x-ui.db ".backup '$BACKUP/x-ui.db'"
ufw status verbose >"$BACKUP/ufw.txt"
[[ ! -e /etc/nginx/sites-enabled/default ]] || cp -a /etc/nginx/sites-enabled/default "$BACKUP/default-site"
[[ ! -d "/etc/letsencrypt/live/$DOMAIN" ]] || mkdir -p "$BACKUP/certificate-existed"
log "Initial state saved"

export DEBIAN_FRONTEND=noninteractive
apt-get update >>"$LOG" 2>&1
apt-get install -y nginx certbot >>"$LOG" 2>&1
log "nginx and certbot installed"

mkdir -p /var/www/site
cat >/var/www/site/index.html <<'HTML'
<!doctype html>
<html lang="en">
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Notes & photographs</title>
<style>
body{max-width:680px;margin:70px auto;padding:0 24px;font:18px/1.65 -apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif;color:#283038;background:#f7f8f5}h1{font-size:32px}p{color:#58616a}
</style>
<h1>Notes & photographs</h1>
<p>A small collection of everyday notes, travel photographs, and useful links. Updates appear here from time to time.</p>
HTML
chmod 755 /var/www/site
chmod 644 /var/www/site/index.html

if [[ ! -d "/etc/letsencrypt/live/$DOMAIN" ]]; then
    certbot certonly --webroot -w /var/www/html -d "$DOMAIN" --non-interactive --agree-tos --register-unsafely-without-email --deploy-hook "systemctl reload nginx" >>"$LOG" 2>&1
fi
log "Certificate ready"

rm -f /etc/nginx/sites-enabled/default
cat >/etc/nginx/sites-available/site <<NGINX
server {
    listen 80;
    server_name $DOMAIN;

    location /.well-known/acme-challenge/ {
        root /var/www/html;
    }

    location / {
        return 301 https://\$host\$request_uri;
    }
}

server {
    listen 127.0.0.1:8443 ssl http2;
    server_name $DOMAIN;

    ssl_certificate /etc/letsencrypt/live/$DOMAIN/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/$DOMAIN/privkey.pem;
    ssl_protocols TLSv1.2 TLSv1.3;

    root /var/www/site;
    index index.html;
}
NGINX
ln -s /etc/nginx/sites-available/site /etc/nginx/sites-enabled/site
nginx -t >>"$LOG" 2>&1
systemctl enable nginx >>"$LOG" 2>&1
systemctl restart nginx
curl -sk --max-time 10 -H "Host: $DOMAIN" https://127.0.0.1:8443/ -o /dev/null
ufw allow 9443/tcp >>"$LOG" 2>&1
log "Local masking site verified"

export DOMAIN LOG
python3 - <<'PY'
import json, os, re, subprocess, urllib.request, urllib.error, urllib.parse

DOMAIN = os.environ['DOMAIN']
LOG = os.environ['LOG']
BASE = 'http://127.0.0.1:2053'
XRAY = '/usr/local/x-ui/bin/xray-linux-amd64'

def log(message):
    with open(LOG, 'a') as f:
        f.write(message + '\n')

def call_api(path, method='GET', payload=None):
    with open('/etc/x-ui/install-result.env') as f:
        values = dict(line.rstrip('\n').split('=', 1) for line in f if '=' in line)
    url = f"{BASE}/{values['XUI_WEB_BASE_PATH']}/{path}"
    data = json.dumps(payload).encode() if payload is not None else None
    request = urllib.request.Request(url, data=data, method=method)
    request.add_header('Authorization', 'Bearer ' + values['XUI_API_TOKEN'])
    if data is not None:
        request.add_header('Content-Type', 'application/json')
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            result = json.load(response)
    except urllib.error.HTTPError as error:
        detail = error.read().decode(errors='replace')[:400]
        raise RuntimeError(f'API {path} returned {error.code}: {detail}') from error
    if isinstance(result, dict) and result.get('success') is False:
        raise RuntimeError(f'API {path} failed: {result.get("msg", "unknown error")}')
    return result.get('obj', result)

def keypair():
    output = subprocess.check_output([XRAY, 'x25519'], text=True)
    private = re.search(r'PrivateKey:\s*(\S+)', output).group(1)
    public = re.search(r'Password \(PublicKey\):\s*(\S+)', output).group(1)
    return private, public

def client(email, flow=None):
    result = {
        'id': subprocess.check_output([XRAY, 'uuid'], text=True).strip(),
        'email': email,
        'enable': True,
        'limitIp': 0,
        'totalGB': 0,
        'expiryTime': 0,
        'reset': 0,
        'subId': os.urandom(8).hex(),
    }
    if flow:
        result['flow'] = flow
    return result

def add_inbound(remark, port, network, private_key, short_id, user, extra_settings):
    settings = {
        'clients': [user],
        'decryption': 'none',
        'fallbacks': [],
    }
    stream = {
        'network': network,
        'security': 'reality',
        'realitySettings': {
            'show': False,
            'dest': '127.0.0.1:8443',
            'xver': 0,
            'serverNames': [DOMAIN],
            'privateKey': private_key,
            'shortIds': [short_id],
            'fingerprint': 'chrome',
        },
    }
    stream.update(extra_settings)
    payload = {
        'up': 0,
        'down': 0,
        'total': 0,
        'remark': remark,
        'enable': True,
        'expiryTime': 0,
        'listen': '0.0.0.0',
        'port': port,
        'protocol': 'vless',
        'settings': settings,
        'streamSettings': stream,
        'sniffing': {'enabled': True, 'destOverride': ['http', 'tls', 'quic']},
        'tag': f'inbound-{port}',
    }
    call_api('panel/api/inbounds/add', 'POST', payload)

main_private, main_public = keypair()
main_sid = os.urandom(8).hex()
main_user = client('grigoriy-main', 'xtls-rprx-vision')
add_inbound('main-vision', 443, 'tcp', main_private, main_sid, main_user, {})
log('Main inbound created')

reserve_private, reserve_public = keypair()
reserve_sid = os.urandom(8).hex()
xhttp_path = '/' + os.urandom(8).hex() + '/'
reserve_user = client('grigoriy-reserve')
add_inbound('reserve-xhttp', 9443, 'xhttp', reserve_private, reserve_sid, reserve_user, {'xhttpSettings': {'path': xhttp_path}})
log('Reserve inbound created')

main_query = urllib.parse.urlencode({
    'encryption': 'none',
    'flow': 'xtls-rprx-vision',
    'security': 'reality',
    'sni': DOMAIN,
    'fp': 'chrome',
    'pbk': main_public,
    'sid': main_sid,
    'type': 'tcp',
})
reserve_query = urllib.parse.urlencode({
    'encryption': 'none',
    'security': 'reality',
    'sni': DOMAIN,
    'fp': 'chrome',
    'pbk': reserve_public,
    'sid': reserve_sid,
    'type': 'xhttp',
    'path': xhttp_path,
    'mode': 'stream-one',
    'alpn': 'h2',
})
links = [
    f"vless://{main_user['id']}@{DOMAIN}:443?{main_query}#main-vision",
    f"vless://{reserve_user['id']}@{DOMAIN}:9443?{reserve_query}#reserve-xhttp",
]
with open('/root/oblako-client-links.txt', 'w') as f:
    f.write('\n'.join(links) + '\n')
os.chmod('/root/oblako-client-links.txt', 0o600)

settings = call_api('panel/api/setting/all', 'POST')
settings['subEnable'] = False
call_api('panel/api/setting/update', 'POST', settings)
log('Client links exported and public subscription disabled')
PY
log "Reality profiles created"

systemctl is-active --quiet x-ui
ss -lnt | grep -q ':443 '
ss -lnt | grep -q ':9443 '
http_code=$(curl -sS --max-time 15 -o /dev/null -w '%{http_code}' "https://$DOMAIN/")
[[ "$http_code" =~ ^(200|301|302|303|307|308|403)$ ]]
log "External masking HTTP status: $http_code"
ufw delete allow 8443/tcp >>"$LOG" 2>&1
printf 'success\n' >"$STATUS"
log "External masking and profile checks succeeded"
