"""Extract the first N complete records from a (possibly truncated) dataset file.

Owner: dataset-engineer. Called by datasets/scripts/make-sample.sh; not a public CLI.

Formats:
  dblp-xml  Top-level DBLP records. A record starts on a line whose first tag is one of
            RECORD_TAGS and ends at the matching close tag. The prolog (XML declaration,
            DOCTYPE) is kept, and the output is wrapped in <dblp>...</dblp>.
  jsonl     One JSON object per line. A final line that fails to parse at end of input
            is treated as truncation; a bad line anywhere else is an error.

Input may be gzip-compressed (detected by magic bytes) and may be truncated, which is
the normal case for a bounded prefix fetched by fetch-sample.sh. Output is written
atomically and only replaced when its content changes (idempotent).
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import json
import os
import re
import sys
import tempfile
import zlib

SCRIPT_VERSION = "1"
RECORD_TAGS = (
    "article", "inproceedings", "proceedings", "book", "incollection",
    "phdthesis", "mastersthesis", "www", "data",
)
START_RE = re.compile(rb"^\s*<(" + "|".join(RECORD_TAGS).encode() + rb")[\s>]")
ROOT_OPEN_RE = re.compile(rb"<dblp[\s>]")


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def iter_lines(path: str):
    """Yield raw byte lines. Sets iter_lines.truncated when the input ends abruptly."""
    iter_lines.truncated = False
    with open(path, "rb") as raw:
        magic = raw.read(2)
    if magic == b"\x1f\x8b":
        stream = gzip.open(path, "rb")
    else:
        stream = open(path, "rb")
    with stream:
        try:
            for line in stream:
                yield line
        except (EOFError, zlib.error, gzip.BadGzipFile):
            iter_lines.truncated = True


def extract_dblp(path: str, limit: int):
    prolog: list[bytes] = []
    records: list[bytes] = []
    current: list[bytes] = []
    close_tag = None
    seen_record = False
    for line in iter_lines(path):
        if close_tag is None:
            m = START_RE.match(line)
            if not m:
                if not seen_record and not ROOT_OPEN_RE.search(line) and not line.lstrip().startswith(b"</dblp"):
                    prolog.append(line)
                continue
            seen_record = True
            close_tag = b"</" + m.group(1) + b">"
            current = [line]
        else:
            current.append(line)
        if close_tag in current[-1]:
            records.append(b"".join(current))
            current, close_tag = [], None
            if len(records) >= limit:
                break
    partial = close_tag is not None
    body = b"".join(prolog) + b"<dblp>\n" + b"".join(records) + b"</dblp>\n"
    return body, len(records), (iter_lines.truncated or partial)


def extract_jsonl(path: str, limit: int):
    out: list[bytes] = []
    pending_error = None
    for line in iter_lines(path):
        if pending_error is not None:
            raise SystemExit(f"invalid JSON on line {pending_error} (not the last line)")
        if not line.strip():
            continue
        try:
            obj = json.loads(line.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError):
            pending_error = len(out) + 1
            continue
        if not isinstance(obj, dict):
            raise SystemExit(f"line {len(out) + 1} is not a JSON object")
        out.append(line if line.endswith(b"\n") else line + b"\n")
        if len(out) >= limit:
            break
    truncated = iter_lines.truncated or pending_error is not None
    return b"".join(out), len(out), truncated


def write_if_changed(path: str, data: bytes) -> bool:
    if os.path.exists(path):
        with open(path, "rb") as f:
            if f.read() == data:
                return False
    d = os.path.dirname(path) or "."
    fd, tmp = tempfile.mkstemp(dir=d, prefix=".tmp-", suffix=".part")
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(data)
        os.replace(tmp, path)
    finally:
        if os.path.exists(tmp):
            os.remove(tmp)
    return True


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--format", required=True, choices=["dblp-xml", "jsonl"])
    ap.add_argument("--in", dest="inp", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--records", type=int, required=True)
    a = ap.parse_args()

    if a.records <= 0:
        raise SystemExit("--records must be positive")
    if a.format == "dblp-xml":
        data, n, truncated = extract_dblp(a.inp, a.records)
    else:
        data, n, truncated = extract_jsonl(a.inp, a.records)
    if n == 0:
        raise SystemExit("no complete records found in input")

    changed = write_if_changed(a.out, data)
    out_sha = hashlib.sha256(data).hexdigest()
    sidecar = f"{out_sha}  {os.path.basename(a.out)}\n".encode()
    prov = {
        "input": os.path.basename(a.inp),
        "input_sha256": sha256_file(a.inp),
        "format": a.format,
        "records_requested": a.records,
        "records_written": n,
        "input_truncated": truncated,
        "sha256": out_sha,
        "script": "datasets/scripts/make-sample.sh",
        "script_version": SCRIPT_VERSION,
    }
    prov_bytes = (json.dumps(prov, indent=2, sort_keys=True) + "\n").encode()
    changed |= write_if_changed(a.out + ".sha256", sidecar)
    changed |= write_if_changed(a.out + ".provenance.json", prov_bytes)
    state = "written" if changed else "unchanged"
    print(f"{state}: {a.out} records={n} truncated_input={str(truncated).lower()} sha256={out_sha}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
