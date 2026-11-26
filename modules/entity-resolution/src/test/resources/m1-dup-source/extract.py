"""Provenance helper for works.jsonl (kept next to it; not used by the tests).

Reads the non-hidden part files under the local rehearsal ER input
(.ops/rehearsal/er-in/works, run run:v1:640666acad851b6bff49e24cb06fa7b7) and copies, verbatim and
in sorted file order, every WorkRecord line whose "doi" is one of the five M1 DOIs listed in
docs/agent-runs/phase-16/m1-diagnosis.md.
"""
import os
import sys

DOIS = [
    "10.1109/sc.2016.37",
    "10.1109/bigdata47090.2019.9005668",
    "10.1145/3459637.3482352",
    "10.1145/3436487",
    "10.1007/978-3-030-85665-6_10",
]
root, out = sys.argv[1], sys.argv[2]
files = []
for d, _, fs in os.walk(root):
    for f in fs:
        if f.startswith("part-r-"):
            files.append(os.path.join(d, f))
files.sort()
rows = {d: [] for d in DOIS}
for f in files:
    with open(f, encoding="utf-8") as fh:
        for line in fh:
            for d in DOIS:
                if '"doi":"%s"' % d in line:
                    rows[d].append((os.path.relpath(f, root).replace("\\", "/"), line.rstrip("\n")))
with open(out, "w", encoding="utf-8", newline="\n") as o:
    for d in DOIS:
        for f, line in rows[d]:
            o.write(line + "\n")
            print(d, len(line), f)
