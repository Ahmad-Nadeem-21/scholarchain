"""Write or check a SHA256SUMS file for one directory tree (used for the new frozen raw and result directories).

  python experiments/eval/scripts/sums.py DIR           # write DIR/SHA256SUMS; REFUSES when it already exists (raw is append-only)
  python experiments/eval/scripts/sums.py DIR --check   # verify; exit 1 on any mismatch, missing or unlisted file
  python experiments/eval/scripts/sums.py DIR --stdout  # print the listing without writing

Lines are `<sha256>  <path relative to DIR>`, sorted by path, LF endings (the `sha256sum -c` format).
SHA256SUMS itself and __pycache__ are never listed.
"""
from __future__ import annotations

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from evallib import sha256_file  # noqa: E402


def listing(d: Path) -> str:
    files = sorted(p for p in d.rglob("*") if p.is_file() and p.name != "SHA256SUMS" and "__pycache__" not in p.parts)
    return "".join(f"{sha256_file(p)}  {p.relative_to(d).as_posix()}\n" for p in files)


def main(argv):
    if not argv or argv[0].startswith("--"):
        raise SystemExit(__doc__)
    d = Path(argv[0]).resolve()
    flags = set(argv[1:])
    out = d / "SHA256SUMS"
    if "--check" in flags:
        if not out.exists():
            print("MISSING", out)
            return 1
        want = out.read_text(encoding="utf-8")
        have = listing(d)
        print("OK" if want == have else "DIFFERENT")
        return 0 if want == have else 1
    text = listing(d)
    if "--stdout" in flags:
        sys.stdout.write(text)
        return 0
    if out.exists():
        print(f"REFUSE: {out} already exists (raw files are never overwritten; use a new directory)")
        return 2
    out.write_text(text, encoding="utf-8", newline="\n")
    print("wrote", out, text.count("\n"), "lines")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
