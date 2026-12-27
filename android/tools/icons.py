#!/usr/bin/env python3
"""The Lucide icons of the desktop app (crates/rf-ui/assets/icons) as Android vector drawables.

Usage: python3 android/tools/icons.py name...   (writes android/app/src/main/res/drawable/ic_<name>.xml)
"""
import pathlib, sys
import xml.etree.ElementTree as ET

root = pathlib.Path(__file__).resolve().parents[2]
out = root / "android/app/src/main/res/drawable"


def path_of(e):
    tag = e.tag.split("}")[-1]
    n = lambda k, d=0.0: float(e.get(k, d))
    if tag == "path":
        return e.get("d")
    if tag == "circle":
        x, y, r = n("cx"), n("cy"), n("r")
        return f"M{x - r:g},{y:g}a{r:g},{r:g} 0 1,0 {2 * r:g},0a{r:g},{r:g} 0 1,0 {-2 * r:g},0"
    if tag == "line":
        return f"M{n('x1'):g},{n('y1'):g}L{n('x2'):g},{n('y2'):g}"
    if tag in ("polyline", "polygon"):
        return "M" + "L".join(e.get("points").replace(",", " ").split(" ")[i] + "," + e.get("points").replace(",", " ").split(" ")[i + 1]
                              for i in range(0, len(e.get("points").replace(",", " ").split(" ")), 2)) + ("Z" if tag == "polygon" else "")
    if tag == "rect":
        x, y, w, h = n("x"), n("y"), n("width"), n("height")
        r = n("rx", n("ry"))
        a = lambda dx, dy: f"a{r:g},{r:g} 0 0 1 {dx:g},{dy:g}"
        return f"M{x + r:g},{y:g}h{w - 2 * r:g}{a(r, r)}v{h - 2 * r:g}{a(-r, r)}h{2 * r - w:g}{a(-r, -r)}v{2 * r - h:g}{a(r, -r)}z"
    raise SystemExit(f"cannot draw <{tag}>")


for name in sys.argv[1:]:
    svg = ET.parse(root / f"crates/rf-ui/assets/icons/{name}.svg").getroot()
    paths = "".join(
        f'    <path android:pathData="{path_of(e)}" android:strokeColor="#000" android:strokeWidth="2"'
        ' android:strokeLineCap="round" android:strokeLineJoin="round" />\n' for e in svg)
    (out / f"ic_{name.replace('-', '_')}.xml").write_text(
        "<!-- Lucide (ISC, see crates/rf-ui/assets/icons/LICENSE-LUCIDE); made by android/tools/icons.py -->\n"
        '<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="24dp" android:height="24dp"\n'
        f'    android:viewportWidth="24" android:viewportHeight="24">\n{paths}</vector>\n')
