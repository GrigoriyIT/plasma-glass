#!/bin/bash
set -Eeuo pipefail

LOG=/var/log/oblako-3x-ui-install.log
STATUS=/root/oblako-3x-ui-install.status
BACKUP=/root/oblako-3x-ui-backup
PANEL_PORT=2053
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
    log "Installation failed rc=$rc; rollback started"
    systemctl stop x-ui 2>/dev/null || true
    if [[ -d "$BACKUP/etc/x-ui" ]]; then
        rm -rf /etc/x-ui
        cp -a "$BACKUP/etc/x-ui" /etc/x-ui
    else
        rm -rf /etc/x-ui
    fi
    if [[ -d "$BACKUP/usr/local/x-ui" ]]; then
        rm -rf /usr/local/x-ui
        cp -a "$BACKUP/usr/local/x-ui" /usr/local/x-ui
    else
        rm -rf /usr/local/x-ui
    fi
    if [[ -f "$BACKUP/x-ui.service" ]]; then
        cp -a "$BACKUP/x-ui.service" /etc/systemd/system/x-ui.service
    else
        rm -f /etc/systemd/system/x-ui.service
    fi
    systemctl daemon-reload
    if [[ "$(cat "$BACKUP/ufw-state")" == inactive ]]; then
        ufw --force disable
    fi
    printf 'failed rc=%s\n' "$rc" >"$STATUS"
    log "Rollback finished"
    exit "$rc"
}
trap rollback EXIT

[[ $EUID -eq 0 ]]
[[ ! -e /etc/x-ui && ! -e /usr/local/x-ui && ! -e /etc/systemd/system/x-ui.service ]] || {
    log "Existing x-ui installation detected; refusing to overwrite"
    exit 20
}

ufw status | awk 'NR==1{print $2}' >"$BACKUP/ufw-state"
ss -lntup >"$BACKUP/listening.txt"
dpkg --get-selections >"$BACKUP/packages.txt"
[[ ! -d /etc/x-ui ]] || cp -a /etc/x-ui "$BACKUP/etc/x-ui"
[[ ! -d /usr/local/x-ui ]] || cp -a /usr/local/x-ui "$BACKUP/usr/local/x-ui"
[[ ! -f /etc/systemd/system/x-ui.service ]] || cp -a /etc/systemd/system/x-ui.service "$BACKUP/x-ui.service"
log "Initial state saved"

export DEBIAN_FRONTEND=noninteractive
apt-get update >>"$LOG" 2>&1
apt-get install -y ca-certificates curl sqlite3 ufw >>"$LOG" 2>&1
log "Dependencies installed"

ufw allow 22/tcp >>"$LOG" 2>&1
ufw allow 80/tcp >>"$LOG" 2>&1
ufw allow 443/tcp >>"$LOG" 2>&1
ufw allow 8443/tcp >>"$LOG" 2>&1
ufw --force enable >>"$LOG" 2>&1
log "Firewall enabled"

curl -fsSL --max-time 45 "https://raw.githubusercontent.com/MHSanaei/3x-ui/v3.13.5/install.sh" -o /root/3x-ui-install.sh
chmod 700 /root/3x-ui-install.sh
sha256sum /root/3x-ui-install.sh >"$BACKUP/installer.sha256"
log "Official installer downloaded"

PANEL_USER=$(openssl rand -hex 12)
PANEL_PASS=$(openssl rand -hex 24)
printf 'PANEL_USER=%q\nPANEL_PASS=%q\n' "$PANEL_USER" "$PANEL_PASS" >/root/oblako-panel-credentials.env
chmod 600 /root/oblako-panel-credentials.env
export XUI_NONINTERACTIVE=1 XUI_DB_TYPE=sqlite XUI_SSL_MODE=none
export XUI_PANEL_PORT="$PANEL_PORT" XUI_USERNAME="$PANEL_USER" XUI_PASSWORD="$PANEL_PASS"
bash /root/3x-ui-install.sh >>"$LOG" 2>&1
log "3x-ui installer completed"

systemctl stop x-ui
/usr/local/x-ui/x-ui setting -listenIP 127.0.0.1 >>"$LOG" 2>&1
systemctl enable x-ui >>"$LOG" 2>&1
systemctl start x-ui
sleep 3
systemctl is-active --quiet x-ui
ss -lntup >"$BACKUP/listening-after.txt"
http_code=$(curl -sS --max-time 10 -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PANEL_PORT/")
[[ "$http_code" =~ ^(200|301|302|303|307|308|404)$ ]]
printf 'success\n' >"$STATUS"
log "Installation and verification succeeded"
