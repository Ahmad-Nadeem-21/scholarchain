"""Write experiments/eval/results/SHA256SUMS for the derived outputs (to check that a rerun is byte-identical).

  python experiments/eval/scripts/hash_results.py [--check]
"""
from __future__ import annotations

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from evallib import RESULTS, sha256_file  # noqa: E402


def hashed(p: Path) -> bool:
    """A results file is hashed unless it is SHA256SUMS itself, bytecode, or lives in a directory named *_rerun.
    Rerun outputs belong OUTSIDE the hashed tree (experiments/eval/reruns/<name>/, see manifest.yaml); the *_rerun
    exclusion is a second guard so that a stray rerun directory cannot turn --check into DIFFERENT."""
    rel_parts = p.relative_to(RESULTS).parts
    return p.is_file() and p.name != "SHA256SUMS" and "__pycache__" not in rel_parts and not any(x.endswith("_rerun") for x in rel_parts[:-1])


def current():
    return "".join(f"{sha256_file(p)}  {p.relative_to(RESULTS).as_posix()}\n" for p in sorted(RESULTS.rglob("*")) if hashed(p))


if __name__ == "__main__":
    f = RESULTS / "SHA256SUMS"
    if "--check" in sys.argv:
        same = f.exists() and f.read_text(encoding="utf-8") == current()
        print("IDENTICAL" if same else "DIFFERENT")
        sys.exit(0 if same else 1)
    f.write_text(current(), encoding="utf-8", newline="\n")
    print("wrote", f)
