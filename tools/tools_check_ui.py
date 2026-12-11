import re, sys, xml.etree.ElementTree as ET
from pathlib import Path

root = Path(r"D:\code\family-home")
res = root / "app/src/main/res"
A = "{http://schemas.android.com/apk/res/android}"

problems = []

# 1. XML well-formedness
for p in sorted(res.rglob("*.xml")):
    try:
        ET.parse(p)
    except Exception as e:
        problems.append(f"XML broken: {p.relative_to(root)} -> {e}")

# 2. resource tables
strings, colors, ids, layouts, drawables, xmls, styles = set(), set(), {}, set(), set(), set(), set()
for v in res.glob("values/*.xml"):
    t = ET.parse(v).getroot()
    for c in t:
        n = c.get("name")
        if n:
            if c.tag == "string": strings.add(n)
            elif c.tag == "color": colors.add(n)
            elif c.tag == "style": styles.add(n)

for p in res.glob("layout/*.xml"):
    layouts.add(p.stem)
    t = ET.parse(p).getroot()
    for el in t.iter():
        i = el.get(A + "id")
        if i and i.startswith("@+id/"):
            ids.setdefault(i[5:], []).append(p.stem)
for p in res.glob("drawable/*"):
    if p.suffix in (".xml", ".png", ".webp", ".jpg"):
        drawables.add(p.stem)
for p in res.glob("xml/*.xml"):
    xmls.add(p.stem)

# 3. scan kotlin references
missing = []
for kt in sorted((root / "app/src/main/java").rglob("*.kt")):
    src = kt.read_text(encoding="utf-8")
    for kind, name in re.findall(r"R\.(string|color|id|layout|drawable|xml|style)\.([A-Za-z0-9_]+)", src):
        table = {"string": strings, "color": colors, "layout": layouts,
                 "drawable": drawables, "xml": xmls, "style": styles}.get(kind)
        if kind == "id":
            if name not in ids:
                missing.append(f"{kt.name}: R.id.{name} 不存在于任何 layout")
        elif table is not None and name not in table:
            missing.append(f"{kt.name}: R.{kind}.{name} 未定义")

# 4. layouts referenced by setContentView / inflate must exist
for kt in sorted((root / "app/src/main/java").rglob("*.kt")):
    src = kt.read_text(encoding="utf-8")
    for name in re.findall(r"R\.layout\.([A-Za-z0-9_]+)", src):
        if name not in layouts:
            problems.append(f"{kt.name}: R.layout.{name} 缺失")

# 5. activity/dir sanity: ids used via findViewById in my files exist in that layout
pairs = {"SettingsActivity.kt": "activity_settings.xml", "GalleryActivity.kt": "activity_gallery.xml",
         "PinActivity.kt": "activity_pin.xml", "HomeActivity.kt": "activity_home.xml"}
for ktname, lay in pairs.items():
    kp = root / "app/src/main/java/com/family/home" / ktname
    if not kp.exists():
        continue
    src = kp.read_text(encoding="utf-8")
    lay_ids = set(ids.keys())
    t = ET.parse(res / "layout" / lay).getroot()
    local_ids = {el.get(A + "id")[5:] for el in t.iter() if (el.get(A + "id") or "").startswith("@+id/")}
    if ktname in ("SettingsActivity.kt",):
        local_ids |= {i for i in ids if ids[i] and ids[i][0] in ("item_person", "item_app")}
    for n in re.findall(r"findViewById<[^>]+>\(R\.id\.([A-Za-z0-9_]+)\)", src):
        if n not in local_ids:
            problems.append(f"{ktname}: findViewById R.id.{n} 不在 {lay} 里")

print("strings:", len(strings), "colors:", len(colors), "layouts:", sorted(layouts), "ids:", len(ids))
print("\n== unresolved refs ==")
for m in missing:
    print(" ", m)
print("\n== problems ==")
for p in problems:
    print(" ", p)
print("\nDONE", len(missing), len(problems))
