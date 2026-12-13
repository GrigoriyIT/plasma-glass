#!/bin/sh
# Replace only ChatGPT's raster resource; the original is kept for rollback.
set -eu

icon=/usr/lib/chatgpt/resources/icon-chatgpt.png
source_icon=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)/chatgpt-tray.png
backup="$HOME/.config/plasma-glass-backups/chatgpt/icon-chatgpt-original.png"

if [ ! -f "$icon" ]; then
    printf 'ChatGPT is not installed in /usr/lib/chatgpt\n' >&2
    exit 1
fi
if [ ! -f "$backup" ]; then
    mkdir -p "$(dirname -- "$backup")"
    cp "$icon" "$backup"
fi
if [ -w "$icon" ]; then
    cp "$source_icon" "$icon"
else
    sudo install -o root -g root -m 0644 "$source_icon" "$icon"
fi
printf 'Installed the clean ChatGPT tray icon. Restart ChatGPT to apply it.\n'
