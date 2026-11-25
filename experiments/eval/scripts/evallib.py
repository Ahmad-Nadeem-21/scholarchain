"""Shared helpers for the Phase 16 evaluation scripts (stdlib only).

No AWS call, no model call. Every script reads frozen inputs (experiments/eval/raw/ or a
committed path named in raw/POINTERS.tsv) and writes only under experiments/eval/results/.
"""
from __future__ import annotations

import hashlib
import json
import sys
from pathlib import Path

EVAL_DIR = Path(__file__).resolve().parent.parent
REPO = EVAL_DIR.parent.parent
RAW = EVAL_DIR / "raw"
RESULTS = EVAL_DIR / "results"
USED_POINTERS = set()  # repo-relative pointer paths whose sha256 was verified in this process (see verify_pointer, eval_g5_perf.P)


def sha256_file(path: Path, chunk: int = 1 << 20) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            b = f.read(chunk)
            if not b:
                break
            h.update(b)
    return h.hexdigest()


def rel(path) -> str:
    """Repository-relative POSIX path for anything written into a results file. A path outside the repository is reduced
    to its file name, so no machine-absolute path (and no local user name) ever reaches a derived output."""
    p = Path(path).resolve()
    try:
        return p.relative_to(REPO).as_posix()
    except ValueError:
        return p.name


def grep_line(path: Path, pat: str, start: int = 1):
    """(line number, text) of the first line at or after `start` (1-based) that matches `pat`, else (None, None)."""
    import re
    for i, ln in enumerate(Path(path).read_text(encoding="utf-8", errors="replace").splitlines(), 1):
        if i >= start and re.search(pat, ln):
            return i, ln
    return None, None


def pointer_entries() -> dict:
    """{repo-relative path: (pointer id, sha256)} from the frozen raw/POINTERS.tsv (first entry per path)."""
    out = {}
    with open(RAW / "POINTERS.tsv", encoding="utf-8") as f:
        next(f)
        for line in f:
            pid, _g, path, _size, sha, _note = line.rstrip("\n").split("\t")
            out.setdefault(path, (pid, sha))
    return out


def verify_pointer(path_rel: str, actual_sha=None, *, read_file=None) -> dict:
    """Check a pointer input against raw/POINTERS.tsv. `actual_sha` is a sha256 the caller computed or read from a frozen
    probe; when it is None the file is hashed (read_file defaults to REPO/path_rel). Returns a record to put in the results."""
    ent = pointer_entries().get(path_rel)
    if ent is None:
        return dict(path=path_rel, pointer=None, verified=False, how="NOT IN raw/POINTERS.tsv")
    how = "sha256 of the file hashed now" if actual_sha is None else "sha256 supplied by the caller"
    if actual_sha is None:
        p = Path(read_file) if read_file else REPO / path_rel
        actual_sha = sha256_file(p) if p.exists() else None
    ok = actual_sha == ent[1]
    if ok:
        USED_POINTERS.add(path_rel)
    return dict(path=path_rel, pointer=ent[0], expected_sha256=ent[1], actual_sha256=actual_sha, verified=ok, how=how)


def read_jsonl(path: Path):
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line:
                yield json.loads(line)


def write_json(path: Path, obj) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        json.dump(obj, f, indent=2, sort_keys=True, ensure_ascii=False)
        f.write("\n")


def write_text(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)


def md_table(header, rows) -> str:
    out = ["| " + " | ".join(str(h) for h in header) + " |",
           "|" + "|".join("---" for _ in header) + "|"]
    for r in rows:
        out.append("| " + " | ".join(fmt(c) for c in r) + " |")
    return "\n".join(out) + "\n"


def fmt(x) -> str:
    if x is None:
        return "n/a"
    if isinstance(x, float):
        return f"{x:.4f}"
    return str(x).replace("|", "\\|")


def ratio(num, den):
    """Return num/den or None when the denominator is 0 (never a fake 0 or 1)."""
    return None if not den else num / den


def prf(tp: int, fp: int, fn_all_match: int):
    """Precision, recall, F1. Recall's denominator is ALL gold MATCH pairs (abstentions count
    as missed), the same convention as modules/entity-resolution Evaluator.scala."""
    p = ratio(tp, tp + fp)
    r = ratio(tp, fn_all_match)
    f1 = None if p is None or r is None or (p + r) == 0 else 2 * p * r / (p + r)
    return p, r, f1


def er_metrics(pairs):
    """pairs: iterable of (gold, outcome). gold in MATCH/NON_MATCH/AMBIGUOUS.

    Positive class = MATCH. TP = MATCH & ACCEPTED, FP = NON_MATCH & ACCEPTED,
    TN = NON_MATCH & REJECTED, FN = MATCH & REJECTED. UNRESOLVED and CONFLICT are
    abstentions: they lower coverage and recall, never precision. AMBIGUOUS is excluded
    from P/R/F1/coverage and counted separately.
    """
    c = dict(tp=0, fp=0, tn=0, fn=0, unresolved_match=0, unresolved_non_match=0,
             conflict_match=0, conflict_non_match=0, ambiguous=0, match=0, non_match=0)
    for gold, outcome in pairs:
        if gold == "AMBIGUOUS":
            c["ambiguous"] += 1
            continue
        if gold == "MATCH":
            c["match"] += 1
            if outcome == "ACCEPTED":
                c["tp"] += 1
            elif outcome == "REJECTED":
                c["fn"] += 1
            elif outcome == "UNRESOLVED":
                c["unresolved_match"] += 1
            elif outcome == "CONFLICT":
                c["conflict_match"] += 1
        elif gold == "NON_MATCH":
            c["non_match"] += 1
            if outcome == "ACCEPTED":
                c["fp"] += 1
            elif outcome == "REJECTED":
                c["tn"] += 1
            elif outcome == "UNRESOLVED":
                c["unresolved_non_match"] += 1
            elif outcome == "CONFLICT":
                c["conflict_non_match"] += 1
    labeled = c["match"] + c["non_match"]
    decided = c["tp"] + c["fp"] + c["tn"] + c["fn"]
    p, r, f1 = prf(c["tp"], c["fp"], c["match"])
    c.update(labeled=labeled, decided=decided, precision=p, recall=r, f1=f1,
             coverage=ratio(decided, labeled),
             unresolved_rate=ratio(c["unresolved_match"] + c["unresolved_non_match"], labeled),
             conflict_rate=ratio(c["conflict_match"] + c["conflict_non_match"], labeled))
    return c


def die(msg: str, code: int = 2):
    print(msg, file=sys.stderr)
    sys.exit(code)
