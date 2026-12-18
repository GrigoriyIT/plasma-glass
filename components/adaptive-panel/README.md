# Adaptive panel and popup appearance

`panel-adaptive-text.py` adapts the top panel foreground to the wallpaper and
keeps tray icons monochrome. ChatGPT's Electron pixmap is excluded from both
masking and colorization, so its application-provided colors remain intact.
The systemd path/service pair runs the script when the Plasma layout changes.

## Popup backgrounds and tooltips

`configure-popups.py` applies one opacity value to the center, edges and
corners of a Plasma SVG. It also gives the background the menu's 12 px rounded
outline, subtle rim and matching antialias-safe masks. Run it once for each
kind of background and restart `plasmashell`:

```sh
python3 configure-popups.py --opacity 65
python3 configure-popups.py --target tooltips --opacity 65
systemctl --user restart plasma-plasmashell.service
```

Here `65` means 65% opaque (35% transparent). `--check` prints the resulting
SVG without changing files. The first change to each target is backed up under
`~/.config/plasma-glass-backups/popups/`; `--restore FILE` restores a saved
SVG for the selected target.

The script expects the MacTahoeLiquidKde-Dark theme in
`~/.local/share/plasma/desktoptheme/`.

## White tooltip and system-monitor text

Plasma's built-in `org.kde.plasma.core` QML module uses `prefer :/qt/qml/...`
in its plugin, so editing the system `DefaultToolTip.qml` has no effect. The
same is true for the system-monitor line chart, which draws its title, axis
labels and legend with the regular `#DEDEDE` theme text (axis labels also use
`opacity: 0.75`).

`install-surface-text.py` installs user-local overrides under `~/.local`:

- `~/.local/lib/qml/org/kde/plasma/core/` — `DefaultToolTip.qml` with white
  title and subtitle, `qmldir` without the resource-priority line, and a copy
  of the plugin with that line blanked out; `plasmashell` gets
  `QML2_IMPORT_PATH=~/.local/lib/qml` through a systemd user override;
- `~/.local/share/ksysguard/sensorfaces/org.kde.ksysguard.linechart/` — the
  line-chart face with a white title, legend and axis labels.

The original line-chart QML is saved under
`~/.config/plasma-glass-backups/surface-text/`. Run with `--restore` to remove
the overrides and restart Plasma. No sudo or system file changes are needed.

## ChatGPT tray icon

ChatGPT's package provides a light background and compression artifacts. To
avoid turning its silhouette into a solid block, Panel Colorizer leaves its
pixmap unmodified. A ChatGPT update can restore the original application icon;
no system resource needs to be replaced.
