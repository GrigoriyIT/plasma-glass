#!/usr/bin/env python3
"""Make all visible pieces of Plasma popup backgrounds equally opaque."""
import argparse
import gzip
import re
import shutil
import xml.etree.ElementTree as ET
from pathlib import Path


def unify_outline(root):
    """Match the menu's 12 px radius, 1 px rim and antialias-safe mask."""
    elements = {element.get("id"): element for element in root.iter()}
    for name in ("path1", "path962"):
        element = elements[name]
        parent = next(parent for parent in root.iter() if element in parent)
        parent.remove(element)
    edge = elements["top"]
    edge.attrib.clear()
    edge.set("id", "top")
    edge.clear()
    edge.set("id", "top")
    ET.SubElement(edge, "rect", {"id": "rect4152", "x": "0", "y": "0", "width": "32", "height": "12",
                                 "style": "fill:#2a2a2a;fill-opacity:1"})
    ET.SubElement(edge, "rect", {"id": "outer-rim", "x": "0", "y": "0", "width": "32", "height": "1",
                                 "style": "opacity:0.75;fill:#000000"})
    ET.SubElement(edge, "rect", {"id": "inner-rim", "x": "0", "y": "1", "width": "32", "height": "1",
                                 "style": "opacity:0.06;fill:#ffffff"})
    for name, rotation in (("right", "rotate(90,22,22)"),
                           ("bottom", "rotate(180,22,22)"),
                           ("left", "rotate(-90,22,22)")):
        element = elements[name]
        element.attrib.clear()
        element.set("id", name)
        element.set("transform", rotation)
        element.set("{http://www.w3.org/1999/xlink}href", "#top")
    corner = elements["topleft"]
    corner.attrib.clear()
    corner.set("id", "topleft")
    corner.clear()
    corner.set("id", "topleft")
    ET.SubElement(corner, "path", {"id": "rect4159", "d": "m 0,12 c 0,-6.627 5.373,-12 12,-12 v 12 z",
                                   "style": "fill:#2a2a2a;fill-opacity:1"})
    ET.SubElement(corner, "path", {"id": "outer-rim", "d": "m 0,12 c 0,-6.627 5.373,-12 12,-12 v 1 c -6.075,0 -11,4.925 -11,11 z",
                                   "style": "opacity:0.75;fill:#000000"})
    ET.SubElement(corner, "path", {"id": "inner-rim", "d": "m 1,12 v -1 c 0,-6.075 4.925,-11 11,-11 h 1 v 1 h -1 c -5.523,0 -10,4.477 -10,10 z",
                                   "style": "opacity:0.06;fill:#ffffff"})
    for name, transform in (("topright", "matrix(-1,0,0,1,44,0)"),
                            ("bottomleft", "matrix(1,0,0,-1,0,44)"),
                            ("bottomright", "rotate(180,22,22)")):
        element = elements[name]
        element.attrib.clear()
        element.set("id", name)
        element.set("transform", transform)
        element.set("{http://www.w3.org/1999/xlink}href", "#topleft")
    elements["center"].attrib.clear()
    elements["center"].set("id", "center")
    elements["center"].set("width", "32")
    elements["center"].set("height", "32")
    for name, x, y, w, h in (("hint-top-margin", "20", "-12", "4", "12"),
                             ("hint-bottom-margin", "20", "32", "4", "12"),
                             ("hint-left-margin", "0", "14", "12", "4"),
                             ("hint-right-margin", "20", "14", "12", "4")):
        element = elements[name]
        element.attrib.clear()
        element.set("id", name)
        element.attrib.update({"x": x, "y": y, "width": w, "height": h})
    for name, x, y, w, h in (("hint-top-inset", "20", "-12", "4", "0"),
                             ("hint-bottom-inset", "20", "44", "4", "0"),
                             ("hint-left-inset", "0", "14", "0", "4"),
                             ("hint-right-inset", "44", "14", "0", "4")):
        element = elements[name]
        element.attrib.clear()
        element.set("id", name)
        element.attrib.update({"x": x, "y": y, "width": w, "height": h})
    for name, x, y, w, h in (("mask-top", "12", "0", "32", "12"),
                             ("mask-bottom", "12", "32", "32", "12"),
                             ("mask-left", "0", "12", "12", "32"),
                             ("mask-right", "32", "12", "12", "32"),
                             ("mask-center", "12", "12", "32", "32")):
        element = elements.get(name)
        if element is None:
            element = ET.SubElement(root, "rect", {"id": name})
        element.attrib.clear()
        element.set("id", name)
        element.attrib.update({"x": x, "y": y, "width": w, "height": h})
    for name, path in (("mask-topleft", "m 1,12 h 11 v -12 h -1 c -5.523,0 -10,4.477 -10,10 z"),
                       ("mask-topright", "m 32,0 h 11 v 12 h -1 c 0,-5.523 -4.477,-10 -10,-10 z"),
                       ("mask-bottomleft", "m 1,32 h 11 v 12 h -1 c -5.523,0 -10,-4.477 -10,-10 z"),
                       ("mask-bottomright", "m 32,32 h 11 v 12 h -1 c 0,-5.523 -4.477,-10 -10,-10 z")):
        element = elements.get(name)
        if element is None:
            element = ET.SubElement(root, "path", {"id": name})
        element.attrib.clear()
        element.set("id", name)
        element.set("d", path)
        element.set("style", "fill:#000000;stroke:none")
    for name, path in (("shadow-topleft", "m 0,0 h 12 v 1 c -6.075,0 -11,4.925 -11,11 h -1 z"),
                       ("shadow-topright", "m 32,0 h 12 v 12 h -1 c 0,-6.075 -4.925,-11 -11,-11 z"),
                       ("shadow-bottomleft", "m 0,32 h 12 v 12 h -1 c -6.075,0 -11,-4.925 -11,-11 z"),
                       ("shadow-bottomright", "m 32,32 h 12 v 12 h -1 c 0,-6.075 -4.925,-11 -11,-11 z")):
        element = elements[name]
        element.attrib.clear()
        element.set("id", name)
        element.set("d", path)
        element.set("style", "fill:#000000;opacity:0.12")
    for name, x, y, w, h in (("shadow-top", "12", "0", "32", "1"),
                             ("shadow-bottom", "12", "43", "32", "1"),
                             ("shadow-left", "0", "12", "1", "32"),
                             ("shadow-right", "43", "12", "1", "32")):
        element = elements[name]
        element.attrib.clear()
        element.set("id", name)
        element.attrib.update({"x": x, "y": y, "width": w, "height": h,
                               "style": "fill:#000000;opacity:0.12"})
    for name in elements:
        if name and name.startswith(("shadow-hint", "hint-tile")):
            elements[name].attrib["style"] = "display:none"
    root.set("width", "44")
    root.set("height", "44")
    root.set("viewBox", "0 0 44 44")
    for child in root:
        if child.get("id") == "layer1":
            child.attrib.clear()
            child.set("id", "layer1")
            break


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--opacity", type=int, default=85, choices=range(0, 101), metavar="0..100",
                        help="final background opacity percentage (85 means 15%% transparent)")
    parser.add_argument("--check", action="store_true")
    parser.add_argument("--restore", type=Path, help="Restore a previously saved SVG instead")
    parser.add_argument("--target", choices=("popups", "tooltips"), default="popups")
    args = parser.parse_args()
    relative = "dialogs/background.svgz" if args.target == "popups" else "widgets/tooltip.svgz"
    svg = Path.home() / ".local/share/plasma/desktoptheme/MacTahoeLiquidKde-Dark" / relative
    if args.restore:
        shutil.copyfile(args.restore, svg)
        print(f"Restored {args.restore}")
        return
    with gzip.open(svg, "rt") as stream:
        source = stream.read()
    ET.register_namespace("svg", "http://www.w3.org/2000/svg")
    ET.register_namespace("xlink", "http://www.w3.org/1999/xlink")
    ET.register_namespace("inkscape", "http://www.inkscape.org/namespaces/inkscape")
    ET.register_namespace("sodipodi", "http://sodipodi.sourceforge.net/DTD/sodipodi-0.0.dtd")
    root = ET.fromstring(source)
    elements = {element.get("id"): element for element in root.iter()}
    for element_id in ("center", "rect4152", "rect4159"):
        element = elements[element_id]
        style = element.get("style", "")
        if "fill:#2a2a2a" not in style or "fill-opacity:1" not in style:
            raise RuntimeError(f"Unexpected Plasma popup element: {element_id}")
        element.set("style", re.sub(r"(?:^|;)opacity:[0-9.]+", "", style, count=1)
                    .lstrip(";") + f";opacity:{args.opacity / 100:g}")
    if "path1" in elements:
        unify_outline(root)
        elements = {element.get("id"): element for element in root.iter()}
        for element_id in ("center", "rect4152", "rect4159"):
            elements[element_id].set("style", f"fill:#2a2a2a;fill-opacity:1;opacity:{args.opacity / 100:g}")
    output = ET.tostring(root, encoding="unicode")
    if args.check:
        print(output, end="")
        return
    backup_dir = Path.home() / ".config/plasma-glass-backups/popups"
    backup_dir.mkdir(parents=True, exist_ok=True)
    backup = backup_dir / f"{args.target}.before-unified-outline.svgz"
    if not backup.exists():
        shutil.copy2(svg, backup)
    temporary = svg.with_suffix(".svgz.tmp")
    with gzip.open(temporary, "wt") as stream:
        stream.write(output)
    temporary.replace(svg)
    print(f"Plasma {args.target}: {args.opacity}% opaque, unified outline; backup: {backup}")


if __name__ == "__main__":
    main()
