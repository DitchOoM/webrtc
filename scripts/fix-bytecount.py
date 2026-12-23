#!/usr/bin/env python3
"""Buffer 6 -> 7: sizes are ByteCount. Reads compiler output, and for every
"Argument type mismatch: actual type is 'Int'|'Long', but 'ByteCount' was expected" appends `.bytes`
to the argument (parenthesised when it is not a single term) and adds the import. Run compile, run this, repeat."""
import re, sys, collections
log = sys.argv[1]
pat = re.compile(r"^e: file://(\S+?):(\d+):(\d+) Argument type mismatch: actual type is '(Int|Long)', but 'ByteCount' was expected", re.M)
edits = collections.defaultdict(set)
for m in pat.finditer(open(log).read()):
    edits[m.group(1)].add((int(m.group(2)), int(m.group(3))))
def end_of_arg(t, i):
    depth = 0; n = len(t)
    while i < n:
        c = t[i]
        if c == '"':
            if t.startswith('"""', i):
                j = t.index('"""', i + 3); i = j + 3; continue
            i += 1
            while t[i] != '"':
                i += 2 if t[i] == '\\' else 1
            i += 1; continue
        if c in "([{": depth += 1
        elif c in ")]}":
            if depth == 0: return i
            depth -= 1
        elif depth == 0 and c in ",\n": return i
        i += 1
    return n
count = 0
for path, locs in edits.items():
    t = open(path).read()
    lines = t.split("\n"); offs = [0]
    for l in lines: offs.append(offs[-1] + len(l) + 1)
    pos = sorted({offs[l - 1] + c - 1 for l, c in locs}, reverse=True)
    for s in pos:
        e = end_of_arg(t, s)
        expr = t[s:e].rstrip()
        e = s + len(expr)
        simple = not re.search(r"\s", re.sub(r"\([^()]*\)", "", expr)) and not expr.startswith(("-", "!"))
        new = (expr if simple else "(" + expr + ")") + ".bytes"
        t = t[:s] + new + t[e:]; count += 1
    if "import com.ditchoom.buffer.bytes\n" not in t:
        t = re.sub(r"(\nimport )", r"\nimport com.ditchoom.buffer.bytes\1", t, count=1) if "\nimport " in t else re.sub(r"(\npackage [^\n]+\n)", r"\1\nimport com.ditchoom.buffer.bytes\n", t, count=1)
    open(path, "w").write(t)
print("edited", count, "arguments in", len(edits), "files")
