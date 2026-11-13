"""Extract the first N complete records from a (possibly truncated) dataset file.

Owner: dataset-engineer. Called by datasets/scripts/make-sample.sh; not a public CLI.

Formats:
  dblp-xml  Top-level DBLP records, found by tag (not by line): a record is a direct
            child element of the <dblp> root whose name is one of RECORD_TAGS, from its
            start tag to its matching end tag, wherever both sit on their lines. Several
            records may share a line. A lexical scanner skips comments, CDATA sections,
            processing instructions, the DOCTYPE (with its internal subset) and quoted
            attribute values, so record-like text inside them never creates a record.
            Anything the scanner cannot classify safely is a hard error (exit 1), never a
            silent mis-extraction: an unknown direct child of <dblp>, non-whitespace text
            or CDATA between records, '<' inside an attribute value, mismatched end tags,
            markup inside an internal-subset literal (an entity could expand to a record),
            or content before/after the root that is not a comment or PI.
            The prolog (bytes before <dblp>) is kept, each record is written on its own
            line(s), and the output is wrapped in <dblp>...</dblp>.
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

SCRIPT_VERSION = "2"
# Allowed children of <dblp> per dblp.dtd (DTD dated May 10, 2023, read 2026-10-02):
# <!ELEMENT dblp (article|inproceedings|proceedings|book|incollection|
#                 phdthesis|mastersthesis|www|person|data)*>
# Any other direct child of <dblp> is an error, so a DTD change cannot be dropped silently.
RECORD_TAGS = frozenset((
    b"article", b"inproceedings", b"proceedings", b"book", b"incollection",
    b"phdthesis", b"mastersthesis", b"www", b"person", b"data",
))
ROOT_TAG = b"dblp"
NAME_RE = re.compile(rb"[A-Za-z_:\x80-\xff][-A-Za-z0-9_.:\x80-\xff]*")
WS = b" \t\r\n"
CHUNK = 1 << 20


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


class _ChunkReader:
    """Reads a plain or gzip file in chunks. A truncated gzip stream ends the input and
    sets .truncated; bytes decompressed before the truncation point are kept (read1)."""

    def __init__(self, path: str):
        with open(path, "rb") as raw:
            magic = raw.read(2)
        self.f = gzip.open(path, "rb") if magic == b"\x1f\x8b" else open(path, "rb")
        self.eof = False
        self.truncated = False

    def read(self) -> bytes:
        if self.eof:
            return b""
        try:
            data = self.f.read1(CHUNK)
        except (EOFError, zlib.error, gzip.BadGzipFile):
            data = b""
            self.truncated = True
        if not data:
            self.eof = True
        return data

    def close(self) -> None:
        self.f.close()


INCOMPLETE = None  # scanner result: the markup at this position needs more input
_TAG_STOP_RE = re.compile(rb"[<>\"']")
_DOCTYPE_STOP_RE = re.compile(rb"[<>\"'\[\]]")
_CHARREF_RE = re.compile(rb"&#(x[0-9A-Fa-f]+|[0-9]+);")


class DblpScanError(Exception):
    def __init__(self, msg: str, offset: int):
        super().__init__(msg)
        self.offset = offset


def _literal_has_markup(lit: bytes) -> bool:
    """True if an internal-subset literal holds '<' directly or as a character reference
    (an entity whose replacement text contains markup could expand to a record)."""
    if b"<" in lit:
        return True
    for m in _CHARREF_RE.finditer(lit):
        v = m.group(1)
        if (int(v[1:], 16) if v[:1] == b"x" else int(v)) == 0x3C:
            return True
    return False


def _scan_tag(buf: bytes, i: int, eof: bool):
    """buf[i] == '<'. Returns (kind, name, end, self_closing) with buf[i:end] the whole
    markup item, INCOMPLETE if more input is needed, or raises DblpScanError."""
    n = len(buf)
    if n - i < 10 and not eof:
        return INCOMPLETE  # too short to classify '<!-', '<![CDATA', '<!DOCTYPE' safely
    if buf.startswith(b"<!--", i):
        e = buf.find(b"-->", i + 4)
        return INCOMPLETE if e < 0 else ("comment", None, e + 3, False)
    if buf.startswith(b"<![CDATA[", i):
        e = buf.find(b"]]>", i + 9)
        return INCOMPLETE if e < 0 else ("cdata", None, e + 3, False)
    if buf.startswith(b"<?", i):
        e = buf.find(b"?>", i + 2)
        return INCOMPLETE if e < 0 else ("pi", None, e + 2, False)
    if buf.startswith(b"<!DOCTYPE", i):
        return _scan_doctype(buf, i)
    if buf.startswith(b"<!", i):
        if n - i < 10:
            return INCOMPLETE
        raise DblpScanError("unsupported markup declaration outside the DOCTYPE", i)
    if buf.startswith(b"</", i):
        m = NAME_RE.match(buf, i + 2)
        if not m:
            if i + 2 >= n:
                return INCOMPLETE
            raise DblpScanError("malformed end tag", i)
        e = buf.find(b">", m.end())
        if e < 0:
            return INCOMPLETE
        if buf[m.end():e].strip(WS):
            raise DblpScanError("unexpected content in end tag", i)
        return ("end", m.group(0), e + 1, False)
    m = NAME_RE.match(buf, i + 1)
    if not m:
        if i + 1 >= n:
            return INCOMPLETE
        raise DblpScanError("'<' that does not start a tag, comment, CDATA, PI or DOCTYPE", i)
    j = m.end()
    while True:
        s = _TAG_STOP_RE.search(buf, j)
        if s is None:
            return INCOMPLETE
        c = buf[s.start():s.start() + 1]
        if c == b">":
            e = s.start()
            return ("start", m.group(0), e + 1, buf[e - 1:e] == b"/")
        if c == b"<":
            raise DblpScanError("'<' inside a start tag", s.start())
        q = buf.find(c, s.start() + 1)
        if q < 0:
            return INCOMPLETE
        if b"<" in buf[s.start() + 1:q]:
            raise DblpScanError("'<' inside an attribute value (not well-formed XML)", s.start())
        j = q + 1


def _scan_doctype(buf: bytes, i: int):
    """Skip a DOCTYPE declaration including an internal subset with quoted literals,
    comments and PIs. Refuses internal-subset literals that contain markup."""
    j = i + 9
    depth = 0
    while True:
        s = _DOCTYPE_STOP_RE.search(buf, j)
        if s is None:
            return INCOMPLETE
        k = s.start()
        c = buf[k:k + 1]
        if c in (b'"', b"'"):
            q = buf.find(c, k + 1)
            if q < 0:
                return INCOMPLETE
            if depth > 0 and _literal_has_markup(buf[k + 1:q]):
                raise DblpScanError("internal DTD subset literal contains markup; an entity "
                                    "could expand to a record, refusing to guess", k)
            j = q + 1
        elif c == b"[":
            depth += 1
            j = k + 1
        elif c == b"]":
            depth -= 1
            if depth < 0:
                raise DblpScanError("unbalanced ']' in DOCTYPE", k)
            j = k + 1
        elif c == b"<":
            if depth == 0:
                raise DblpScanError("'<' inside DOCTYPE outside the internal subset", k)
            if buf.startswith(b"<!--", k):
                e = buf.find(b"-->", k + 4)
                if e < 0:
                    return INCOMPLETE
                j = e + 3
            elif buf.startswith(b"<?", k):
                e = buf.find(b"?>", k + 2)
                if e < 0:
                    return INCOMPLETE
                j = e + 2
            elif len(buf) - k < 4:
                return INCOMPLETE
            else:
                j = k + 1  # start of a markup declaration such as <!ENTITY ...>
        else:  # '>'
            if depth == 0:
                return ("doctype", None, k + 1, False)
            j = k + 1


class DblpScanner:
    """Streaming scanner over a DBLP dump (plain or gzip, possibly truncated).

    `records()` yields each complete top-level record as bytes (start tag to matching end
    tag, unchanged), in file order, holding only the current record plus one read chunk in
    memory. After iteration (or when the consumer stops early) these attributes describe the
    input: `prolog` (bytes before <dblp>, kept for output), `root_closed`, `truncated_input`
    (the gzip stream ended abruptly) and `mid_record` (stopped inside a record). Every input
    the scanner cannot classify safely raises SystemExit, as documented in the module doc.
    Shared by extract_dblp (make-sample.sh) and subset_dblp.py (subset-dblp.sh).
    """

    def __init__(self, path: str):
        self.path = path
        self.prolog = b""
        self.root_closed = False
        self.mid_record = False
        self.truncated_input = False

    def records(self):
        reader = _ChunkReader(self.path)
        buf = b""
        base = 0          # absolute offset of buf[0], for error messages
        pos = 0
        in_root = False
        seen_element = False
        stack: list[bytes] = []   # open elements inside the current record
        rec_start = None

        def check_text(text: bytes, at: int) -> None:
            if stack:
                return  # character data inside a record
            t = text
            if not in_root and base + at == 0 and t.startswith(b"\xef\xbb\xbf"):
                t = t[3:]
            if t.strip(WS):
                where = "between records" if in_root else "outside the root element"
                raise DblpScanError(f"non-whitespace text {where}", base + at)

        try:
            while not self.root_closed:
                if in_root and pos > 4 * CHUNK:
                    keep = rec_start if rec_start is not None else pos
                    buf, base, pos = buf[keep:], base + keep, pos - keep
                    if rec_start is not None:
                        rec_start = 0
                lt = buf.find(b"<", pos)
                if lt < 0:
                    check_text(buf[pos:], pos)
                    pos = len(buf)
                    data = reader.read()
                    if not data:
                        break
                    buf += data
                    continue
                check_text(buf[pos:lt], pos)
                pos = lt
                scanned_at_eof = reader.eof
                try:
                    tok = _scan_tag(buf, lt, scanned_at_eof)
                except DblpScanError as e:
                    raise DblpScanError(str(e), base + e.offset) from None
                if tok is INCOMPLETE:
                    data = reader.read()
                    if not data:
                        if scanned_at_eof:
                            break
                        continue  # rescan once knowing the input has ended
                    buf += data
                    continue
                kind, name, end, self_closing = tok
                rec = None
                if kind in ("comment", "pi"):
                    pass
                elif kind == "doctype":
                    if in_root or seen_element:
                        raise DblpScanError("DOCTYPE after the root element started", base + lt)
                elif kind == "cdata":
                    if not stack:
                        raise DblpScanError("CDATA section outside a record", base + lt)
                elif kind == "start":
                    seen_element = True
                    if not in_root:
                        if name != ROOT_TAG:
                            raise DblpScanError(f"root element is <{name.decode('latin-1')}>, not <dblp>", base + lt)
                        self.prolog = buf[:lt] if base == 0 else b""
                        in_root = True
                        self.root_closed = self_closing
                    elif not stack:
                        if name not in RECORD_TAGS:
                            raise DblpScanError(f"<{name.decode('latin-1')}> is not a record type declared "
                                                "by dblp.dtd for <dblp>", base + lt)
                        if self_closing:
                            rec = buf[lt:end]
                        else:
                            rec_start = lt
                            stack.append(name)
                    elif not self_closing:
                        stack.append(name)
                else:  # end tag
                    if stack:
                        if name != stack[-1]:
                            raise DblpScanError(f"end tag </{name.decode('latin-1')}> does not match "
                                                f"<{stack[-1].decode('latin-1')}>", base + lt)
                        stack.pop()
                        if not stack:
                            rec = buf[rec_start:end]
                            rec_start = None
                    elif in_root and name == ROOT_TAG:
                        self.root_closed = True
                    else:
                        raise DblpScanError(f"unexpected end tag </{name.decode('latin-1')}>", base + lt)
                pos = end
                if rec is not None:
                    yield rec
        except DblpScanError as e:
            raise SystemExit(f"dblp-xml: {e} at byte offset {e.offset}; refusing to extract "
                             "rather than risk a wrong record boundary") from None
        finally:
            self.truncated_input = reader.truncated
            self.mid_record = rec_start is not None
            reader.close()


def extract_dblp(path: str, limit: int):
    """Returns (body, records_written, truncated). Raises SystemExit on any input the
    scanner cannot classify safely."""
    sc = DblpScanner(path)
    records: list[bytes] = []
    gen = sc.records()
    try:
        for rec in gen:
            records.append(rec)
            if len(records) >= limit:
                break
    finally:
        gen.close()
    truncated = sc.truncated_input or sc.mid_record or (
        not sc.root_closed and len(records) < limit)
    prolog = sc.prolog
    if prolog and not prolog.endswith(b"\n"):
        prolog += b"\n"
    body = prolog + b"<dblp>\n" + b"".join(r + b"\n" for r in records) + b"</dblp>\n"
    return body, len(records), truncated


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
