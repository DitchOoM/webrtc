#!/usr/bin/env python3
"""Buffer 6 -> 7: derived members are extensions in com.ditchoom.buffer (#441). For every file the compiler reports an
error in, add `import com.ditchoom.buffer.X` for each moved extension X the file calls."""
import re, sys, collections
NAMES = ["writeUInt","writeUShort","writeUByte","writeULong","readUInt","readUShort","readUByte","readULong","readString","writeString","readText","writeText","toReadBuffer"]
files = set(m.group(1) for m in re.finditer(r"^e: file://(\S+?):\d+:\d+ ", open(sys.argv[1]).read(), re.M))
n = 0
for path in files:
    t = open(path).read(); o = t
    for name in NAMES:
        imp = f"import com.ditchoom.buffer.{name}\n"
        if imp in t or not re.search(r"\.%s\(" % name, t) and not re.search(r"(?<![\w.])%s\(" % name, t): continue
        t = re.sub(r"(\nimport )", "\n" + imp + r"\1", t, count=1) if "\nimport " in t else re.sub(r"(\npackage [^\n]+\n)", r"\1\n" + imp, t, count=1)
    if t != o: open(path, "w").write(t); n += 1
print("imports added in", n, "files")
