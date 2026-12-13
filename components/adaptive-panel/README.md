# Adaptive panel and popup appearance

`panel-adaptive-text.py` adapts the top panel foreground to the wallpaper and
keeps tray icons monochrome. The systemd path/service pair runs it when the
Plasma layout changes.

## Popup backgrounds and tooltips

`configure-popups.py` applies one opacity value to the center, edges and
corners of a Plasma SVG. It also gives the background the menu's 12 px rounded
outline, subtle rim and matching antialias-safe masks. Run it once for each
kind of background and restart `plasmashell`:

```sh
python3 configure-popups.py --opacity 90
python3 configure-popups.py --target tooltips --opacity 90
systemctl --user restart plasma-plasmashell.service
```

Here `90` means 90% opaque (10% transparent). `--check` prints the resulting
SVG without changing files. The first change to each target is backed up under
`~/.config/plasma-glass-backups/popups/`; `--restore FILE` restores a saved
SVG for the selected target.

The script expects the MacTahoeLiquidKde-Dark theme in
`~/.local/share/plasma/desktoptheme/`.

## ChatGPT tray icon

`chatgpt-tray.png` is a transparent monochrome OpenAI mark sized for the panel.
ChatGPT's default raster contains a background and compression artifacts that
are especially visible after Panel Colorizer recolors it.

Run `install-chatgpt-tray.sh`, then restart ChatGPT. The installer only
replaces `/usr/lib/chatgpt/resources/icon-chatgpt.png`; it saves the original
under `~/.config/plasma-glass-backups/chatgpt/` and asks for sudo when needed.
A ChatGPT package update can restore its original icon.
