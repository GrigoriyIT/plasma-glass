# Glass VPN

A small tray client for VLESS subscriptions: [Xray-core](https://github.com/XTLS/Xray-core) talks VLESS
(including VLESS Encryption `mlkem768x25519plus`, Reality, gRPC, XHTTP) and exposes SOCKS5 on
127.0.0.1; [sing-box](https://github.com/SagerNet/sing-box) owns the system-wide TUN and the routing.

- Blocked resources go through the VPN; the local network and Russian sites
  (`.ru`, `.рф`, `.su`, sing-geosite `category-ru`, sing-geoip `ru`) go direct.
- System-wide TUN mode (IPv4; networks here usually have no IPv6). On Linux and macOS an active
  client session runs sing-box through a root helper; a runtime firewall prevents desktop traffic
  from escaping through the physical interface. Xray receives only the selected endpoint exception.
- Gateways of NetworkManager VPN connections (e.g. a PPTP link home) bypass the tunnel.
- Subscriptions: plain or base64 lists of `vless://` links; transports tcp, grpc, ws,
  httpupgrade, xhttp; security none, tls, reality; VLESS Encryption.
- Tray icon drawn at runtime: a shield in the adaptive top bar's text colour plus a status dot —
  no dot = off, pulsing amber = connecting, green = the tunnel works (a site is opened through
  Xray every 2 s), red = the server doesn't answer. Tooltip: server, latency, ↓/↑ speed.
  Click to connect/disconnect; server list with a TCP latency test; reconnects if a core exits.

  ![Icon states on a light and a dark bar](../../docs/images/glassvpn-states.png)

- When the server stops answering (e.g. mobile internet on a whitelist), traffic goes direct
  instead of into a dead tunnel: after three failed checks Xray is restarted with "everything
  direct" (orange dot, "напрямую — сервер недоступен"), while a second SOCKS port that always
  leads to the server keeps checking it; once it answers, traffic goes back through the VPN.
  Menu: «Напрямую, если сервер недоступен» (on by default). On a new network (another default
  gateway or interface) Xray is restarted at once — its links to the old one would hang.

Files: settings and servers in `~/.config/glassvpn/` (mode 600), desktop configs in
`~/.local/state/glassvpn/`, privileged session logs in `/var/log/glassvpn/`.

```bash
components/vpn/install.sh
```

On Linux the installer deploys `linux/glassvpn-helper`, a restricted sudoers rule and a
`glassvpn-session` systemd watchdog. Runtime `nftables` rules exist only while the client runs:
guard and server fallback block the VPN-only list but let other traffic through the root broker;
a clean exit or a client crash stops the cores and removes the table. Reboot leaves no session
firewall behind. `linux/test_session.py` runs the offline tests.

`install.sh` also installs a polkit rule (`50-glassvpn-resolved.rules`): sing-box sets the
DNS of its TUN link through systemd-resolved on every connect and reverts it on disconnect,
and without the rule each of those calls asks for the password. It allows only resolved's
per-link DNS actions, only for local active sessions of users in the `sudo` group.

## Текущий VPN-узел OBLAKO

По состоянию на 31.12.2026 рабочий узел — `yagrbo.forum` (`135.126.99.191`), поднятый на 3x-ui v3.13.5
(`127.0.0.1:2053`, подписка отключена). На одном IP работают два профиля VLESS/REALITY:

- **`main-vision`** — TCP/443, SNI `yagrbo.forum`, отпечаток `chrome`, `flow=xtls-rprx-vision`;
  выбран в GlassVPN по умолчанию.
- **`reserve-xhttp`** — XHTTP/9443, тот же REALITY-домен, режим `stream-one`, случайный путь.

Перед Xray на `127.0.0.1:8443` работает nginx-заглушка с сертификатом Let's Encrypt для домена;
наружу открыты только нужные порты, панель привязана к loopback. Скрипты развёртывания и проверки:
[`server/install-3x-ui.sh`](server/install-3x-ui.sh), [`server/configure-reality.sh`](server/configure-reality.sh),
[`server/test-reality-client.py`](server/test-reality-client.py). Скрипт конфигурации сохраняет БД 3x-ui
и ufw-состояние перед изменениями и откатывает их при ошибке.

Клиентские ключи (UUID, публичные ключи REALITY, shortId и путь XHTTP) намеренно не хранятся в
репозитории: серверная копия лежит в `/root/oblako-client-links.txt` (0600), локальная — в
`oblako-client-links.txt` (0600, исключён из Git). Скрипт `test-reality-client.py` ожидает локальную
копию в `~/Library/Application Support/GlassVPN/oblako-client-links.txt`. Прежние профили старого
узла `114.129.9.132` заменены; резервные копии локального конфига сохранены в
`~/Library/Application Support/GlassVPN/oblako-import-backup-*` и `oblako-old-cleanup-backup-*`.

## Перенос конфигурации

Все клиенты читают и создают файл `.gvpn` одного формата. Внутри: серверы, подписки,
выбранный сервер, VPN-only правила, список приложений в обход VPN и режим прямого доступа
при недоступном сервере. Файл шифруется AES-256-GCM, ключ выводится из пароля пользователя
через PBKDF2-HMAC-SHA256 (600 000 итераций). Пароль не сохраняется и не пишется в журнал.
Импорт заменяет серверы и правила только после подтверждения и успешной расшифровки.
На macOS и Linux действия находятся в меню «Источники», на Android — в настройках,
на Windows — в окне «Правила». Python-клиенту нужен пакет `cryptography`; он добавлен в
установщики. Сетевая реализация остаётся платформенной: PF, nftables, WFP и Android VpnService.

## macOS

```bash
components/vpn/macos/install.sh
```

Same client, menu bar icon instead of the tray. macOS has no file capabilities, so sing-box runs as
root through `macos/glassvpn-helper` (in `/opt/glassvpn`, root-owned; sudoers permits only the specific
session and config commands). The helper accepts only the config shape the client generates, forces
log/cache paths, and points the system DNS at the tunnel while it is up.

While the client is running, a runtime PF anchor prevents desktop processes from escaping through the
physical interface. The root sing-box broker handles Russian and direct traffic; Xray gets a direct
exception only for the selected VPN endpoint. The client starts in guard mode, so a server outage or
manual disconnect blocks the *only through VPN* list while everything else goes direct. Replacing the
TUN does not remove PF. A full client exit stops both cores, restores DNS and empties PF. A launchd
watchdog does the same after a client crash; the persistent anchor is empty at boot.

Settings in `~/Library/Application Support/GlassVPN`, logs in `~/Library/Logs/GlassVPN`.
`macos/install-session.py` applies the session update with an autonomous rollback.
`macos/test_session.py` runs the offline tests. `macos/test-runtime-session.py` (administrator)
checks physical leaks during repeated TUN replacement, server loss/recovery, core and client crashes,
and clean exit, restoring the client and network settings in `finally`.
`macos/switch-test.sh` moves a Mac from another VPN to Glass VPN with an automatic rollback;
`macos/make-icon.py` draws the app icon.

The app bundle's executable is a copy of the Python launcher (script passed via `LSEnvironment` and
`sitecustomize.py`): macOS 26 silently drops the menu bar item of an app whose executable is a shell
script that execs Python.

## Android

Ready-made APKs: **[phones (arm64)](https://github.com/GrigoriyIT/plasma-glass/releases/latest/download/GlassVPN-arm64.apk)** ·
**[TVs and 32-bit devices (armv7)](https://github.com/GrigoriyIT/plasma-glass/releases/latest/download/GlassVPN-armv7.apk)** · [releases](https://github.com/GrigoriyIT/plasma-glass/releases/latest).
To build it yourself:

```bash
cd components/vpn/android
./fetch-libs.sh                 # Xray (libv2ray.aar) and hev-socks5-tunnel, pinned + sha256
./gradlew assembleRelease       # app/build/outputs/apk/release/app-arm64-v8a-release.apk
```

Same routing as the desktop client, on Android's `VpnService` (Android 10+):
TUN → [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel) → SOCKS5 on 127.0.0.1 →
Xray in-process ([AndroidLibXrayLite](https://github.com/2dust/AndroidLibXrayLite)) → VLESS.

- Russian sites (`.ru`, `.рф`, `.su`, `geosite:category-ru`, `geoip:ru`) and the LAN go direct.
- The shared VPN-only domains always use the server while the service runs and are explicitly
  blackholed during server loss. Packages deliberately excluded by the user remain a direct,
  system-level exception. Closing the TUN restores ordinary direct networking.
- DNS: hev answers every query with an address from 198.19.0.0/16 and hands Xray the name, so
  routing is by domain and blocked names are resolved on the server side. Direct names are resolved
  through the physical network's DNS server (Go has no system resolver on Android); Xray restarts
  with the new one when the network changes.
- The app is excluded from its own VPN, so Xray reaches the server without looping.
- The local SOCKS5 port is random and password-protected for each connection: some apps look for
  open local proxies to detect a VPN.
- IPv4 only: no IPv6 route is added, so Android blocks IPv6 for tunnelled apps rather than leaking it.
- Network switches (Wi-Fi <-> mobile) restart Xray at once. The app watches the physical networks
  itself: for an app the "default network" is its own VPN, which never changes underneath.
- Server unreachable (e.g. mobile internet on a whitelist): after three failed checks traffic goes
  direct (orange, "напрямую — сервер недоступен") while a probe port that always leads to the server
  keeps checking; when it answers, traffic goes back through the VPN. Setting, on by default.
- Shield button with the same status colours as the tray icon; the live check fetches
  `generate_204` through Xray every 4 s while the screen is on. Speed and latency in the notification.
- Quick Settings tile. Always-on and the system lockdown switch are supported and can be enabled
  in Android's VPN settings. With both options off, closing the TUN restores direct networking;
  with Always-on enabled, Android starts the service again. App-level boot start remains available.
- Settings: connect when the app opens, connect after boot (and after an app update if the tunnel
  was on), and apps that bypass the tunnel: the system routes them, DNS included, outside the VPN.
  Time connected on the main screen and as a chronometer in the notification.
- Android TV: launcher banner (`make-banner.py`, Inter font), a two-pane remote-friendly screen with a
  clear focus ring, and "Add" shows a QR code — the phone opens a page the TV serves on the LAN (one
  secret path, only while the dialog is open) and pastes the subscription there. Settings and checks
  that Android TV lacks are hidden; boot start is available in the app's settings.
- Android TV 9: after a long standby some TVs (Xiaomi Mi TV) drop Wi-Fi on wake and the system
  finds it again only after minutes; for 4 minutes after the screen comes on, while there is no
  network, the app asks Wi-Fi for a full rescan every 10 s.
- Android TV with little memory: user-installed apps are closed 5 minutes after they leave the
  screen, and all of them 30 s into standby (what plays in the background is spared). Opt-in, as it
  needs usage access: `adb shell appops set local.glassvpn GET_USAGE_STATS allow`.
- Keeps itself running: a sticky foreground service that comes back if the system kills it, and a
  watchdog that restarts Xray (re-resolving the server) when it stops or the server has been silent
  for 30 s, backing off up to 5 min.
- Network check (menu, or the "problems found" chip on the main screen): lists other VPN apps
  (found by their `BIND_VPN_SERVICE` service, hence `QUERY_ALL_PACKAGES` — fine outside Google Play)
  and checks internet / captive portal, another active VPN, a fixed Private DNS server (bypasses the
  mapped DNS, so routing falls back to IPs), a leftover proxy, battery optimisation, Data Saver and
  notifications. Android doesn't let an app uninstall others or change these settings, so each item
  opens the system uninstall dialog or the right settings screen ("Remove all" chains the dialogs);
  for a full network reset it opens Settings and says where the reset is.

A release key goes in `keystore.properties` (not committed): `storeFile`, `storePassword`,
`keyAlias`, `keyPassword`. Without it the release APK is unsigned; `assembleDebug` signs with the
debug key.

## Windows

A native client, not a port of `glassvpn.py`: a Windows service does the work, a tray app only
shows and controls it.

- **Service** `GlassVPN` (.NET 10, self-contained and trimmed, runs as LocalSystem, starts at boot,
  restarts itself after a crash): a network session starts when the tray opens and stops when it
  exits or its last pipe disconnects. Non-persistent WFP filters block physical egress while
  permitting the service, cores and LAN; they are deleted on stop and at service recovery, and BFE
  removes them on restart or reboot. Sing-box (wintun TUN, `strict_route`) and Xray run under a Job Object, so the
  cores die with the service. Same routing as the other clients: Russian sites and the LAN direct,
  the rest through the server, the VPN-only list blocked when the VPN is off or unreachable.
- Reacts to system events instead of polling: resume from sleep (fresh Xray after 5 s) and address
  changes (fresh Xray; a full reconnect when the network's DNS server changed).
- Xray's local SOCKS ports are random and password-protected for each connection.
- Russian rule sets are kept as local files and refreshed weekly by the service, so sing-box
  starts without the network.
- Settings and keys in `%ProgramData%\GlassVPN` (SYSTEM and Administrators only), sealed with DPAPI;
  logs in `%ProgramData%\GlassVPN\logs`, 1 MB each with one old copy (the cores log through the service).
- Control: a local named pipe `\\.\pipe\GlassVPN` (one JSON object per line), for the tray app
  and for `glassvpnctl` (`status`, `connect`, `add <subscription or vless://>`, `servers`,
  `export <file.gvpn>`, `import <file.gvpn>`, `logs`…; a `.cmd` that runs the service's exe
  with `--ctl`, so no second copy of .NET).
- **Tray app** `GlassVPN.exe` (WinUI 3, Windows App SDK carried along — LTSC has no Store): the
  shield icon of the other clients with a status dot, light/dark taskbar variants
  (`make-icons.py`); a click opens a Desktop Acrylic flyout over the tray — state and power button,
  speed, servers (right-click or Delete removes a key or a subscription), add a subscription or
  keys, rules, two switches. Notifications when traffic falls back to direct and back. Starts at
  sign-in, Start menu entry; Exit stops the network session and restores direct access. The service
  itself remains available for the next client. Idle in the tray: ~64 MB, 20 MB private.

Install: `GlassVPN-<version>.msi` (per machine, one UAC prompt; upgrades in place, closing the tray
app; an uninstall keeps the settings and keys in ProgramData). Build on Windows with the .NET 10 SDK
and WiX 5 (`dotnet tool install -g wix --version 5.0.2`, `wix extension add -g WixToolset.Util.wixext/5.0.2`):

```powershell
cd components\vpn\windows
powershell -ExecutionPolicy Bypass -File fetch-bins.ps1      # sing-box 1.14.2 + Xray 26.3.27, sha256-pinned
powershell -ExecutionPolicy Bypass -File build.ps1 -Msi      # -> .\out and GlassVPN-<version>.msi
glassvpnctl add https://your-subscription-url                # or "Добавить" in the window
```

`install.ps1` installs straight from `.\out` without an MSI (development; `-Uninstall` removes
everything, data included unless `-KeepData`).
