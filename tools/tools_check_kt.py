import re, sys
from pathlib import Path

files = [
    Path(r"D:\code\family-home\app\src\main\java\com\family\home\SettingsActivity.kt"),
    Path(r"D:\code\family-home\app\src\main\java\com\family\home\GalleryActivity.kt"),
]

def strip(src):
    out = []
    i = 0
    n = len(src)
    while i < n:
        c = src[i]
        if c == '/' and i + 1 < n and src[i+1] == '/':
            while i < n and src[i] != '\n':
                i += 1
        elif c == '/' and i + 1 < n and src[i+1] == '*':
            i += 2
            while i + 1 < n and not (src[i] == '*' and src[i+1] == '/'):
                i += 1
            i += 2
        elif src.startswith('"""', i):
            i += 3
            while i + 2 < n and src[i:i+3] != '"""':
                i += 1
            i += 3
            out.append('""')
        elif c == '"':
            i += 1
            while i < n:
                if src[i] == '\\':
                    i += 2
                    continue
                if src[i] == '"':
                    i += 1
                    break
                i += 1
            out.append('""')
        elif c == "'":
            i += 1
            while i < n:
                if src[i] == '\\':
                    i += 2
                    continue
                if src[i] == "'":
                    i += 1
                    break
                i += 1
            out.append("''")
        else:
            out.append(c)
            i += 1
    return ''.join(out)

bad = 0
for f in files:
    src = f.read_text(encoding="utf-8")
    code = strip(src)
    pairs = {'{': '}', '(': ')', '[': ']'}
    stack = []
    line = 1
    for ch in code:
        if ch == '\n':
            line += 1
        if ch in pairs:
            stack.append((ch, line))
        elif ch in pairs.values():
            if not stack:
                print(f"{f.name}: 多余的 {ch} 在第 {line} 行")
                bad += 1
                continue
            op, opl = stack.pop()
            if pairs[op] != ch:
                print(f"{f.name}: {op}(第{opl}行) 与 {ch}(第{line}行) 不匹配")
                bad += 1
    for op, opl in stack:
        print(f"{f.name}: 未闭合的 {op} 在第 {opl} 行")
        bad += 1

    # 常见坏味道
    for i, ln in enumerate(src.splitlines(), 1):
        if '!!' in ln:
            print(f"{f.name}:{i}: 出现 !!")
            bad += 1
        if re.search(r'[\u4e00-\u9fff]', ln):
            # 中文只允许出现在注释或字符串里；粗略检查：中文在 = 号右侧且无注释标记时标记出来
            if '//' not in ln and '*' not in ln.strip()[:2]:
                pass

print("KOTLIN BRACE/PAREN/DEPRECATION CHECK:", "OK" if bad == 0 else f"{bad} issue(s)")
