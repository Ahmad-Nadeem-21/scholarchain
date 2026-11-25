"""Append-only addendum v1.1 to experiments/eval/raw/ (run ONCE, after freeze.py; raw/SHA256SUMS and raw/POINTERS.tsv stay untouched).

Creates only NEW files (an existing destination is never overwritten):
  raw/g1_er/real-n10000/gold-overlap-probe-v2.json   gold overlap over every ID shape, mention IDs and work IDs separately,
                                                      with the actual input path (repository-relative)
  raw/POINTERS-ADDENDUM-v1.1.tsv                      per pointer id: used / "unused, recorded for provenance" (by path)
  raw/SHA256SUMS-ADDENDUM-v1.1                        sha256 of the two files above (verify: cd raw && sha256sum -c SHA256SUMS-ADDENDUM-v1.1)

Pointer usage is measured, not asserted: groups 1, 5 and 7 are executed into a throw-away directory and the pointer paths
whose sha256 was verified (evallib.USED_POINTERS) are recorded. Group 2 reads no pointer file (its parquet run is checked
against raw/g2_graph/spark-v2-run-file-index.tsv). No AWS call, no model call.

  python experiments/eval/scripts/addendum_v1_1.py
"""
from __future__ import annotations

import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import evallib  # noqa: E402
from evallib import RAW, REPO, sha256_file  # noqa: E402

PROBE_V2 = RAW / "g1_er/real-n10000/gold-overlap-probe-v2.json"
PTR_ADD = RAW / "POINTERS-ADDENDUM-v1.1.tsv"
SUMS_ADD = RAW / "SHA256SUMS-ADDENDUM-v1.1"
DECISIONS = REPO / ".ops/rehearsal/er-out/decisions.jsonl"


def create_new(path: Path, text: str) -> None:
    if path.exists():
        raise SystemExit(f"raw/ is append-only: {path} already exists; not overwritten")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8", newline="\n")


def main() -> None:
    from freeze import gold_overlap_probe_v2
    import eval_g1_er
    import eval_g5_perf
    import eval_g7_repro

    if not DECISIONS.exists():
        raise SystemExit(f"input not present: {evallib.rel(DECISIONS)}")
    gold_files = sorted((RAW / "g1_er/gold-labels-v1").glob("er-gold-labels-*.jsonl"))
    probe = gold_overlap_probe_v2(DECISIONS, gold_files)
    pointer = evallib.verify_pointer(probe["decisions_file"], actual_sha=probe["decisions_sha256"])
    if not pointer["verified"]:
        raise SystemExit(f"EVIDENCE CHANGED since freeze: {pointer}")
    import json
    create_new(PROBE_V2, json.dumps(probe, indent=2, sort_keys=True, ensure_ascii=False) + "\n")

    # Measure which pointer inputs the scripts really use.
    evallib.USED_POINTERS.clear()
    with tempfile.TemporaryDirectory() as tmp:
        for mod, name in ((eval_g1_er, "g1"), (eval_g5_perf, "g5"), (eval_g7_repro, "g7")):
            argv = sys.argv
            sys.argv = [name, "--out", str(Path(tmp) / name)]
            try:
                mod.main()
            finally:
                sys.argv = argv
    used = set(evallib.USED_POINTERS)

    rows = ["id\tpath\tstatus\tnote"]
    with open(RAW / "POINTERS.tsv", encoding="utf-8") as f:
        next(f)
        for line in f:
            pid, _g, path, _size, _sha, _note = line.rstrip("\n").split("\t")
            rows.append(f"{pid}\t{path}\t" + ("used" if path in used else "unused, recorded for provenance") + "\tv1.1 measurement: groups 1, 5, 7 executed; group 2 reads no pointer file")
    create_new(PTR_ADD, "\n".join(rows) + "\n")
    create_new(SUMS_ADD, "".join(f"{sha256_file(p)}  {p.relative_to(RAW).as_posix()}\n" for p in (PROBE_V2, PTR_ADD)))
    print("wrote", PROBE_V2.name, PTR_ADD.name, SUMS_ADD.name, "| pointer paths used:", len(used))


if __name__ == "__main__":
    main()
