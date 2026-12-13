#!/bin/bash
# Install Glass VPN: Xray-core (VLESS) + sing-box (TUN, with capabilities) + the tray client.
set -e
HERE=$(cd "$(dirname "$0")" && pwd)

if ! command -v sing-box >/dev/null; then
    TAG=$(curl -fsSL https://api.github.com/repos/SagerNet/sing-box/releases/latest |
          python3 -c "import sys,json;print(json.load(sys.stdin)['tag_name'])")
    V=${TAG#v}
    TMP=$(mktemp -d)
    curl -fsSL -o "$TMP/sb.tgz" "https://github.com/SagerNet/sing-box/releases/download/$TAG/sing-box-$V-linux-amd64.tar.gz"
    tar xzf "$TMP/sb.tgz" -C "$TMP"
    sudo install -m 755 "$TMP/sing-box-$V-linux-amd64/sing-box" /usr/local/bin/sing-box
    rm -rf "$TMP"
fi
if ! command -v xray >/dev/null; then
    TAG=$(curl -fsSL https://api.github.com/repos/XTLS/Xray-core/releases/latest |
          python3 -c "import sys,json;print(json.load(sys.stdin)['tag_name'])")
    TMP=$(mktemp -d)
    curl -fsSL -o "$TMP/xray.zip" "https://github.com/XTLS/Xray-core/releases/download/$TAG/Xray-linux-64.zip"
    python3 -c "import zipfile,sys; zipfile.ZipFile(sys.argv[1]).extract('xray', sys.argv[2])" "$TMP/xray.zip" "$TMP"
    sudo install -m 755 "$TMP/xray" /usr/local/bin/xray
    rm -rf "$TMP"
fi
# TUN capability is retained for compatibility; an active session runs sing-box through the helper.
sudo setcap cap_net_admin,cap_net_bind_service,cap_net_raw=+ep "$(command -v sing-box)"

# Runtime nftables session, root broker and crash watchdog. No rules are loaded at boot.
sudo install -Dm 755 "$HERE/linux/glassvpn-helper" /usr/local/lib/glassvpn/glassvpn-helper
sudo install -Dm 644 "$HERE/linux/glassvpn-session.service" /etc/systemd/system/glassvpn-session.service
SUDOERS=$(mktemp)
echo "$USER ALL=(root) NOPASSWD: /usr/local/lib/glassvpn/glassvpn-helper start *, /usr/local/lib/glassvpn/glassvpn-helper stop, /usr/local/lib/glassvpn/glassvpn-helper session-start *, /usr/local/lib/glassvpn/glassvpn-helper session-stop, /usr/local/lib/glassvpn/glassvpn-helper session-status" > "$SUDOERS"
sudo visudo -cf "$SUDOERS" >/dev/null
sudo install -m 440 "$SUDOERS" /etc/sudoers.d/glassvpn
rm -f "$SUDOERS"
sudo systemctl daemon-reload
sudo systemctl enable --now glassvpn-session.service

# sing-box sets the TUN link's DNS via systemd-resolved; without this rule
# every connect/disconnect asks for the password
sudo install -m 644 "$HERE/50-glassvpn-resolved.rules" /etc/polkit-1/rules.d/50-glassvpn-resolved.rules

if ! python3 -c 'import cryptography' 2>/dev/null; then
    sudo apt-get update
    sudo apt-get install -y python3-cryptography
fi
install -Dm 755 "$HERE/glassvpn.py" ~/.local/bin/glassvpn
install -Dm 600 "$HERE/portable.py" ~/.local/bin/portable.py
install -Dm 644 "$HERE/glassvpn.desktop" ~/.local/share/applications/glassvpn.desktop
# absolute Exec: at login ~/.local/bin is not on PATH yet, so "Exec=glassvpn" is skipped
mkdir -p ~/.config/autostart
sed "s#^Exec=.*#Exec=$HOME/.local/bin/glassvpn#" "$HERE/glassvpn.desktop" > ~/.config/autostart/glassvpn.desktop
echo "Installed. Start it from the menu (Glass VPN) and add a subscription from the tray icon."
