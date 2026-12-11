# -*- coding: utf-8 -*-
"""family-home 静态交叉引用审查（无 JDK/SDK 时唯一可自动化的验证手段）。

检查五件事：
  1. Kotlin / XML 里引用的 R.id、R.layout、R.string、R.drawable、R.color、R.style、R.xml 是否都有定义；
  2. 每个 Activity 的 findViewById(R.id.X) 是否落在它自己 setContentView 的那个 layout 里（防串布局）；
  3. 带 %1$s 之类占位符的字符串，getString 传的参数个数是否对得上；
  4. manifest 里声明的 activity/service/provider 是否都有对应 Kotlin 文件，import 的自有类是否存在；
  5. 遗留物：注释之外的中文字面量、`!!` 用法、重复短类名。

用法（Windows）：
    python tools/tools_check_refs.py
输出全部是 ASCII 结构 + 中文内容，PowerShell 里若乱码先执行：
    $env:PYTHONIOENCODING="utf-8"
"""
import os
import re
import sys
from collections import defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
MAIN = os.path.join(ROOT, "app", "src", "main")
JAVA = os.path.join(MAIN, "java")
RES = os.path.join(MAIN, "res")
MANIFEST = os.path.join(MAIN, "AndroidManifest.xml")

# 来自 androidx / 系统的资源名，本工程不定义，命中不算缺失
LIBRARY_STYLES = {
    "Theme.AppCompat.Dialog.NoActionBar", "Theme.AppCompat.NoActionBar",
    "Theme.AppCompat.DayNight", "Theme.AppCompat.Light.NoActionBar",
}


def walk(exts, base):
    out = []
    for dp, _dn, fn in os.walk(base):
        for f in fn:
            if f.lower().endswith(exts):
                out.append(os.path.join(dp, f))
    return out


def read(p):
    with open(p, "rb") as f:
        b = f.read()
    for enc in ("utf-8-sig", "utf-8", "gb18030"):
        try:
            return b.decode(enc)
        except UnicodeDecodeError:
            pass
    return b.decode("utf-8", "replace")


kt_files = walk((".kt",), JAVA)
xml_files = walk((".xml",), RES)
texts = {p: read(p) for p in kt_files + xml_files + [MANIFEST]}

# ---------- 1. 资源定义表 ----------
defined_ids = set()
defined_strings = {}
defined_colors = set()
defined_styles = set()
for p in xml_files:
    t = texts[p]
    defined_ids |= set(re.findall(r'@\+id/([A-Za-z0-9_]+)', t))
    posix = p.replace("\\", "/")
    if posix.endswith("/values/strings.xml"):
        for m in re.finditer(r'<string name="([A-Za-z0-9_]+)">(.*?)</string>', t, re.S):
            defined_strings[m.group(1)] = m.group(2)
    if posix.endswith("/values/colors.xml"):
        defined_colors |= set(re.findall(r'<color name="([A-Za-z0-9_]+)"', t))
    if posix.endswith("/values/themes.xml"):
        defined_styles |= set(re.findall(r'<style name="([A-Za-z0-9_.]+)"', t))

defined_layouts = {os.path.splitext(os.path.basename(p))[0]
                   for p in xml_files if "/layout/" in p.replace("\\", "/")}
defined_drawables = {os.path.splitext(os.path.basename(p))[0]
                     for p in xml_files if "/drawable/" in p.replace("\\", "/")}
defined_xmlres = {os.path.splitext(os.path.basename(p))[0]
                  for p in xml_files if "/res/xml/" in p.replace("\\", "/")}

TABLE = {"id": defined_ids, "layout": defined_layouts, "string": set(defined_strings),
         "drawable": defined_drawables, "color": defined_colors, "xml": defined_xmlres,
         "style": defined_styles}

missing = []
for p in kt_files:
    for m in re.finditer(r'R\.(id|layout|string|drawable|color|style|xml)\.([A-Za-z0-9_]+)', texts[p]):
        kind, name = m.group(1), m.group(2)
        if name not in TABLE[kind]:
            missing.append((os.path.relpath(p, ROOT), "R.%s.%s" % (kind, name)))
for p in xml_files + [MANIFEST]:
    rel = os.path.relpath(p, ROOT)
    for m in re.finditer(r'(?<!@android:)@(?:\+)?(string|drawable|color|layout|style|xml)/'
                         r'([A-Za-z0-9_.]+)', texts[p]):
        kind, name = m.group(1), m.group(2)
        if kind == "style" and name in LIBRARY_STYLES:
            continue
        if name not in TABLE[kind]:
            missing.append((rel, "@%s/%s" % (kind, name)))

# ---------- 2. findViewById 是否落在自己的 layout 里 ----------
layout_ids = {}
for p in xml_files:
    if "/layout/" in p.replace("\\", "/"):
        name = os.path.splitext(os.path.basename(p))[0]
        layout_ids[name] = set(re.findall(r'@\+id/([A-Za-z0-9_]+)', texts[p]))

scoped = []
for p in kt_files:
    t = texts[p]
    layouts = re.findall(r'(?:setContentView|inflate)\(\s*R\.layout\.([A-Za-z0-9_]+)', t)
    if not layouts:
        continue
    ids_here = set()
    for lname in layouts:
        ids_here |= layout_ids.get(lname, set())
    for m in re.finditer(r'findViewById(?:<[^>]*>)?\(\s*R\.id\.([A-Za-z0-9_]+)', t):
        if m.group(1) not in ids_here:
            scoped.append((os.path.relpath(p, ROOT), layouts, m.group(1)))

# ---------- 3. 占位符个数 ----------
def placeholders(s):
    return len(set(re.findall(r'%\d+\$[sd]', s)))


printf_bad = []
for p in kt_files:
    t = texts[p]
    for m in re.finditer(r'getString\(\s*R\.string\.([A-Za-z0-9_]+)\s*\)', t):
        if placeholders(defined_strings.get(m.group(1), "")) > 0:
            printf_bad.append((os.path.relpath(p, ROOT), m.group(1), "需要 %d 个参数，实际 0" %
                               placeholders(defined_strings[m.group(1)])))
    for m in re.finditer(r'getString\(\s*R\.string\.([A-Za-z0-9_]+)\s*,([^;\n]*)\)', t):
        name, args = m.group(1), m.group(2)
        need = placeholders(defined_strings.get(name, ""))
        got = len([a for a in args.split(",") if a.strip()])
        if need != got:
            printf_bad.append((os.path.relpath(p, ROOT), name, "需要 %d 个参数，实际 %d" % (need, got)))

# ---------- 4. 类 / import / manifest ----------
classes = {}
dup = defaultdict(list)
decl = re.compile(r'^\s*(?:@\w+(?:\([^)]*\))?\s*)*'
                  r'(?:public\s+|internal\s+|private\s+|abstract\s+|open\s+|final\s+|sealed\s+|data\s+|enum\s+)*'
                  r'(class|object|interface)\s+([A-Za-z0-9_]+)', re.M)
for p in kt_files:
    t = texts[p]
    pkg_m = re.search(r'^\s*package\s+([\w.]+)', t, re.M)
    pkg = pkg_m.group(1) if pkg_m else ""
    for m in decl.finditer(t):
        fq = pkg + "." + m.group(2)
        classes[fq] = os.path.relpath(p, ROOT)
        dup[m.group(2)].append(os.path.relpath(p, ROOT))

missing_imports = []
for p in kt_files:
    for m in re.finditer(r'^\s*import\s+(com\.family\.home\.[\w.]+)', texts[p], re.M):
        fq = m.group(1)
        if fq in classes or fq.split(".")[-1] in ("R", "BuildConfig"):
            continue
        missing_imports.append((os.path.relpath(p, ROOT), fq))

manifest_missing = []
pkg_m = re.search(r'package="([\w.]+)"', texts[MANIFEST])
pkg = pkg_m.group(1) if pkg_m else "com.family.home"
for m in re.finditer(r'<(activity|service|provider|receiver)\s+android:name="([^"]+)"', texts[MANIFEST]):
    kind, name = m.group(1), m.group(2)
    if name.startswith("."):
        fq = pkg + name
    elif name.startswith("android") or name.startswith("androidx"):
        continue
    else:
        fq = name
    if fq not in classes:
        manifest_missing.append((kind, name, fq))

# ---------- 5. 遗留物 ----------
CJK = re.compile(r'[\u4e00-\u9fff]')
hardcoded = []
for p in kt_files:
    t = texts[p]
    t2 = re.sub(r'/\*.*?\*/', '', t, flags=re.S)
    t2 = re.sub(r'//[^\n]*', '', t2)
    for m in re.finditer(r'"((?:[^"\\]|\\.)*)"', t2):
        s = m.group(1)
        if CJK.search(s):
            hardcoded.append((os.path.relpath(p, ROOT), t2[:m.start()].count("\n") + 1, s))

bang = []
for p in kt_files:
    t = texts[p]
    t2 = re.sub(r'/\*.*?\*/', '', t, flags=re.S)
    t2 = re.sub(r'//[^\n]*', '', t2)
    for i, line in enumerate(t2.split("\n"), 1):
        if "!!" in line:
            bang.append((os.path.relpath(p, ROOT), i, line.strip()))


def dump(title, rows, fmt=lambda x: "  " + " | ".join(str(i) for i in x)):
    print("== %s ==" % title)
    if not rows:
        print("  (none)")
    for r in rows:
        print(fmt(r))


dump("资源定义统计", [("id %d" % len(defined_ids), "string %d" % len(defined_strings),
              "layout %d" % len(defined_layouts), "drawable %d" % len(defined_drawables),
              "color %d" % len(defined_colors), "style %d" % len(defined_styles),
              "xml %d" % len(defined_xmlres))])
dump("资源引用缺失", missing)
dump("findViewById 与 layout 不符", scoped)
dump("字符串占位符不匹配", printf_bad)
dump("import 指向不存在的自有类", missing_imports)
dump("manifest 声明无对应文件", manifest_missing)
dump("重复短类名", [(k, v) for k, v in dup.items() if len(v) > 1])
dump("中文字面量（注释之外）", hardcoded)
dump("!! 使用", bang)
dump("类清单", [(fq, p) for fq, p in sorted(classes.items())])

fatal = len(missing) + len(scoped) + len(printf_bad) + len(manifest_missing) + len(missing_imports)
print("== 结论 ==")
print("  硬错误 %d 项（资源缺失/布局串位/占位符/manifest/import）" % fatal)
sys.exit(1 if fatal else 0)
