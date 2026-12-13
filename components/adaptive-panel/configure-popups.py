#!/usr/bin/env python3
import gzip
from pathlib import Path

home = Path.home()
backup = home / '.config/plasma-glass-backups/popups'
backup.mkdir(parents=True, exist_ok=True)

kv = home / '.config/Kvantum/mac-tahoe-liquid-kdeDark/mac-tahoe-liquid-kdeDark.kvconfig'
text = kv.read_text()
if 'reduce_menu_opacity=5' not in text:
    raise RuntimeError('unexpected Kvantum menu opacity')
text = text.replace('reduce_menu_opacity=5', 'reduce_menu_opacity=3')
text = text.replace('tooltip.base.color=#3333338C', 'tooltip.base.color=#333333CC')
(backup / kv.name).write_bytes(kv.read_bytes())
kv.write_text(text)

svg = home / '.local/share/plasma/desktoptheme/MacTahoeLiquidKde-Dark/dialogs/background.svgz'
with gzip.open(svg, 'rt') as stream:
    source = stream.read()
old = 'id="center"\n       style="opacity:0.95;fill:#2a2a2a'
new = 'id="center"\n       style="opacity:0.97;fill:#2a2a2a'
if source.count(old) != 1:
    raise RuntimeError('unexpected Plasma popup background')
(backup / svg.name).write_bytes(svg.read_bytes())
with gzip.open(svg, 'wt') as stream:
    stream.write(source.replace(old, new))
print('popup opacity: 95% -> 97%; Kvantum menu opacity reduction: 5% -> 3%')
