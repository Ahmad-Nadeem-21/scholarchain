"""Configurable, deterministic DBLP subset tool: slice counts (`count`) and nested subsets (`build`).

Owner: dataset-engineer. Called by datasets/scripts/subset-dblp.sh. Offline: reads a local DBLP
dump (plain or gzip) and never touches the network or S3.

Rule file (YAML, see datasets/subsets/*.yaml and datasets/schemas/subset-rules.md):
  rule_id, description, years {from, to}, types [article, inproceedings, ...],
  include_key_prefixes [conf/sigmod, ...] (empty = every key), exclude_key_prefixes
  [journals/corr, reference/, ...], record_limit (null = none), seed.
  A key matches a prefix at a path-segment boundary: "conf/sigmod" matches conf/sigmod/X1 but
  not conf/sigmodx/X1. Exclusions are applied before the record limit.

count  One pass over the dump for ALL rule files given. Reports per slice: works, by year, by
       type, by venue prefix (first two key segments), by include prefix, DOI coverage (works
       with a doi.org ee link) and ORCID coverage (works with an orcid attribute on an author),
       plus how many works each include prefix has in ANY year and type (a prefix with zero is
       probably not a real DBLP key prefix).
build  One rule. Streams the dump once into a spool file, ranks the selected works by
       sha256(hash-scheme, seed, dblp key) (never by file order), and writes nested subsets
       10k < 30k < 100k < ... < full (default sizes 10000,30000,100000) as gzip XML that keeps
       the original prolog (XML declaration and DOCTYPE) and every record's bytes unchanged,
       plus keys.txt, dois.txt, orcids.txt, counts.json and .sha256/.provenance.json sidecars.
       Output is a pure function of (input bytes, rule file, seed, sizes): no timestamps, so a
       rerun reports "unchanged". Each size also gets dblp-subset.xml (the decompressed gzip,
       byte-identical across runs) with its own sidecars; build-manifest.json records sha256 and
       byte size of both (D-07 item 7: the subsets are uploaded uncompressed).
materialize  Offline, no dump needed: writes <size>/dblp-subset.xml from an existing build's
       <size>/dblp-subset.xml.gz and adds the xml fields to build-manifest.json (same result as
       rerunning build).

Memory: one record plus one read chunk for scanning; the build keeps three small integers per
selected work (hash, spool offset, length) and the ranking, not the records.
"""

from __future__ import annotations

import argparse
import array
import collections
import gzip
import hashlib
import html
import json
import os
import re
import sys
import tempfile
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from extract_sample import RECORD_TAGS, DblpScanner, sha256_file, write_if_changed  # noqa: E402

try:
    import yaml
except ImportError:  # pragma: no cover
    raise SystemExit("PyYAML is not installed (python -m pip install pyyaml)")

SCRIPT_VERSION = "1"
HASH_SCHEME = "dblp-subset-hash-v1"
DEFAULT_SIZES = (10000, 30000, 100000)
LABELS = ("FIXTURE", "REAL-DATA")

_KEY_RE = re.compile(rb"\skey\s*=\s*(?:\"([^\"]*)\"|'([^']*)')")
_YEAR_RE = re.compile(rb"<year>\s*(\d{4})\s*</year>")
_EE_RE = re.compile(rb"<ee(?:\s[^>]*)?>([^<]*)</ee>")
_ORCID_ATTR_RE = re.compile(rb"<author\s[^>]*?orcid\s*=\s*\"([^\"]*)\"")
_DOI_RE = re.compile(r"^https?://(?:dx\.)?doi\.org/(10\.\d{4,9}/\S+)$", re.IGNORECASE)
_ORCID_ID_RE = re.compile(r"(\d{4}-\d{4}-\d{4}-\d{3}[\dXx])")


# ----------------------------------------------------------------------------- rules

class Rule:
    def __init__(self, path: str, seed_override: str | None = None, limit_override: int | None = None):
        with open(path, "rb") as f:
            raw = f.read()
        self.path = path
        self.file_sha256 = hashlib.sha256(raw).hexdigest()
        d = yaml.safe_load(raw.decode("utf-8"))
        if not isinstance(d, dict):
            raise SystemExit(f"{path}: rule file is not a mapping")
        for k in ("rule_id", "years", "types", "include_key_prefixes", "exclude_key_prefixes", "seed"):
            if k not in d:
                raise SystemExit(f"{path}: missing key {k!r}")
        self.rule_id = str(d["rule_id"])
        self.description = str(d.get("description", ""))
        years = d["years"] or {}
        self.year_from = int(years["from"]) if years.get("from") is not None else None
        self.year_to = int(years["to"]) if years.get("to") is not None else None
        if self.year_from is not None and self.year_to is not None and self.year_from > self.year_to:
            raise SystemExit(f"{path}: years.from > years.to")
        self.types = [str(t) for t in d["types"]]
        bad = [t for t in self.types if t.encode() not in RECORD_TAGS]
        if not self.types or bad:
            raise SystemExit(f"{path}: types must be a non-empty list drawn from "
                             f"{sorted(t.decode() for t in RECORD_TAGS)}; bad: {bad}")
        self.type_set = frozenset(t.encode() for t in self.types)
        self.include = [p.strip().rstrip("/") for p in (d["include_key_prefixes"] or [])]
        self.exclude = [p.strip().rstrip("/") for p in (d["exclude_key_prefixes"] or [])]
        if any(not p for p in self.include + self.exclude):
            raise SystemExit(f"{path}: empty key prefix")
        self.include_set = frozenset(self.include)
        self.exclude_set = frozenset(self.exclude)
        lim = d.get("record_limit")
        self.record_limit = int(lim) if lim is not None else None
        if limit_override is not None:
            self.record_limit = limit_override
        if self.record_limit is not None and self.record_limit <= 0:
            raise SystemExit(f"{path}: record_limit must be positive or null")
        self.seed = str(seed_override if seed_override is not None else d["seed"])
        if not self.seed:
            raise SystemExit(f"{path}: seed must be non-empty")
        self.status = str(d.get("status", ""))

    def summary(self) -> dict:
        return {
            "rule_id": self.rule_id, "rule_file_sha256": self.file_sha256,
            "years": {"from": self.year_from, "to": self.year_to}, "types": self.types,
            "include_key_prefixes": self.include, "exclude_key_prefixes": self.exclude,
            "record_limit": self.record_limit, "seed": self.seed, "hash_scheme": HASH_SCHEME,
        }

    def selects(self, tag: bytes, key: str, year: int | None, parts: list[str]) -> str | None:
        """Returns the matching include prefix ('' when include is empty) or None."""
        if tag not in self.type_set:
            return None
        if self.year_from is not None or self.year_to is not None:
            if year is None:
                return None
            if self.year_from is not None and year < self.year_from:
                return None
            if self.year_to is not None and year > self.year_to:
                return None
        hit = ""
        for i in range(1, len(parts) + 1):
            p = "/".join(parts[:i])
            if p in self.exclude_set:
                return None
            if self.include_set and p in self.include_set and not hit:
                hit = p
        if self.include_set and not hit:
            return None
        return hit


# ----------------------------------------------------------------------------- record parsing

class Rec:
    __slots__ = ("tag", "key", "parts", "year", "raw")

    def __init__(self, raw: bytes):
        self.raw = raw
        m = re.match(rb"<([A-Za-z]+)", raw)
        self.tag = m.group(1) if m else b""
        head = raw[:raw.find(b">") + 1]
        km = _KEY_RE.search(head)
        k = (km.group(1) if km.group(1) is not None else km.group(2)) if km else b""
        self.key = k.decode("utf-8", "replace")
        self.parts = self.key.split("/") if self.key else []
        ym = _YEAR_RE.search(raw)
        self.year = int(ym.group(1)) if ym else None

    def dois(self) -> list[str]:
        out = []
        for m in _EE_RE.finditer(self.raw):
            text = html.unescape(m.group(1).decode("latin-1")).strip()
            dm = _DOI_RE.match(text)
            if dm:
                out.append(dm.group(1).lower())
        return out

    def orcids(self) -> list[str]:
        out = []
        for m in _ORCID_ATTR_RE.finditer(self.raw):
            om = _ORCID_ID_RE.search(m.group(1).decode("latin-1"))
            if om:
                out.append(om.group(1).upper())
        return out


def rank_hash(seed: str, key: str) -> int:
    d = hashlib.sha256(f"{HASH_SCHEME}\x1f{seed}\x1f{key}".encode("utf-8")).digest()
    return int.from_bytes(d[:8], "big")


def venue_of(parts: list[str]) -> str:
    return "/".join(parts[:2]) if len(parts) >= 2 else "/".join(parts)


class Stats:
    def __init__(self):
        self.works = 0
        self.by_year: collections.Counter = collections.Counter()
        self.by_type: collections.Counter = collections.Counter()
        self.by_venue: collections.Counter = collections.Counter()
        self.by_include_prefix: collections.Counter = collections.Counter()
        self.works_with_doi = 0
        self.works_with_orcid = 0
        self.author_orcid_attributes = 0

    def add(self, r: Rec, hit: str = "") -> None:
        self.works += 1
        self.by_year[str(r.year)] += 1
        self.by_type[r.tag.decode()] += 1
        self.by_venue[venue_of(r.parts)] += 1
        if hit:
            self.by_include_prefix[hit] += 1
        if r.dois():
            self.works_with_doi += 1
        o = r.orcids()
        if o:
            self.works_with_orcid += 1
            self.author_orcid_attributes += len(o)

    def to_dict(self, venue_top: int | None = None) -> dict:
        def ordered(c, numeric=False):
            items = sorted(c.items(), key=(lambda kv: kv[0]) if numeric else (lambda kv: (-kv[1], kv[0])))
            return dict(items)
        venues = ordered(self.by_venue)
        if venue_top is not None:
            venues = dict(list(venues.items())[:venue_top])
        w = self.works
        return {
            "works": w,
            "by_year": ordered(self.by_year, numeric=True),
            "by_type": ordered(self.by_type),
            "by_venue_prefix": venues,
            "venue_prefixes_total": len(self.by_venue),
            "by_include_prefix": ordered(self.by_include_prefix),
            "doi": {"works_with_doi": self.works_with_doi,
                    "share": round(self.works_with_doi / w, 4) if w else None},
            "orcid": {"works_with_orcid_attribute": self.works_with_orcid,
                      "share": round(self.works_with_orcid / w, 4) if w else None,
                      "author_orcid_attributes": self.author_orcid_attributes},
        }


def progress(n: int, t0: float, every: int, what: str) -> None:
    if every and n % every == 0:
        print(f"[subset_dblp] {what}: {n} records scanned, {time.monotonic() - t0:.0f}s", file=sys.stderr)


# ----------------------------------------------------------------------------- sidecars

def write_sidecars(path: str, data: bytes | None, prov: dict) -> bool:
    """Writes <path>.sha256 and <path>.provenance.json (the make-sample sidecar format plus
    subset fields). `data` None means <path> was already written (streamed)."""
    sha = hashlib.sha256(data).hexdigest() if data is not None else sha256_file(path)
    size = len(data) if data is not None else os.path.getsize(path)
    changed = False
    if data is not None:
        changed |= write_if_changed(path, data)
    p = dict(prov)
    p.update({"sha256": sha, "bytes": size, "script": "datasets/scripts/subset-dblp.sh",
              "script_version": SCRIPT_VERSION})
    changed |= write_if_changed(path + ".sha256", f"{sha}  {os.path.basename(path)}\n".encode())
    changed |= write_if_changed(path + ".provenance.json",
                                (json.dumps(p, indent=2, sort_keys=True) + "\n").encode())
    return changed


def jbytes(obj) -> bytes:
    return (json.dumps(obj, indent=2, sort_keys=False, ensure_ascii=False) + "\n").encode("utf-8")


# ----------------------------------------------------------------------------- count

def cmd_count(a) -> int:
    rules = [Rule(p) for p in a.slices]
    ids = [r.rule_id for r in rules]
    if len(set(ids)) != len(ids):
        raise SystemExit(f"duplicate rule_id among slice files: {ids}")
    stats = {r.rule_id: Stats() for r in rules}
    all_prefixes = sorted({p for r in rules for p in r.include})
    prefix_set = frozenset(all_prefixes)
    prefix_any = collections.Counter()
    total = 0
    works_total = 0
    no_year = 0
    no_key = 0
    t0 = time.monotonic()
    sc = DblpScanner(a.inp)
    for raw in sc.records():
        total += 1
        progress(total, t0, a.progress_every, "count")
        r = Rec(raw)
        if not r.key:
            no_key += 1
            continue
        if r.tag in (b"article", b"inproceedings"):
            works_total += 1
            if r.year is None:
                no_year += 1
        for i in range(1, len(r.parts) + 1):
            p = "/".join(r.parts[:i])
            if p in prefix_set:
                prefix_any[p] += 1
        for rule in rules:
            hit = rule.selects(r.tag, r.key, r.year, r.parts)
            if hit is not None:
                stats[rule.rule_id].add(r, hit)
    result = {
        "label": a.label,
        "tool": "datasets/scripts/subset-dblp.sh count",
        "script_version": SCRIPT_VERSION,
        "input": os.path.basename(a.inp),
        "input_sha256": sha256_file(a.inp),
        "input_truncated": bool(sc.truncated_input or sc.mid_record or not sc.root_closed),
        "records_scanned": total,
        "article_and_inproceedings_scanned": works_total,
        "article_and_inproceedings_without_year": no_year,
        "records_without_key": no_key,
        "target_works": {"min": a.target_min, "max": a.target_max},
        "slices": {},
        "include_prefix_totals_any_year_any_type": {p: prefix_any.get(p, 0) for p in all_prefixes},
        "include_prefixes_with_zero_records": [p for p in all_prefixes if prefix_any.get(p, 0) == 0],
    }
    for rule in rules:
        d = stats[rule.rule_id].to_dict(venue_top=a.venue_top)
        n = d["works"]
        d["rule"] = rule.summary()
        d["works_after_record_limit"] = n if rule.record_limit is None else min(n, rule.record_limit)
        d["in_target_range"] =(a.target_min <= n <= a.target_max) if a.target_min is not None else None
        d["prefixes_with_zero_hits_in_slice"] = [p for p in rule.include if d["by_include_prefix"].get(p, 0) == 0]
        result["slices"][rule.rule_id] = d
    out = os.path.abspath(a.out)
    os.makedirs(os.path.dirname(out), exist_ok=True)
    write_sidecars(out, jbytes(result), {
        "input": result["input"], "input_sha256": result["input_sha256"], "format": "dblp-slice-counts",
        "label": a.label, "records_scanned": total})
    print(f"\nlabel: {a.label}   input: {result['input']}   records scanned: {total}   "
          f"truncated input: {result['input_truncated']}")
    print(f"{'slice':<34}{'works':>10}{'doi%':>7}{'orcid%':>8}  in {a.target_min}-{a.target_max}")
    for rule in rules:
        d = result["slices"][rule.rule_id]
        pct = lambda x: "-" if x is None else f"{100 * x:.1f}"
        print(f"{rule.rule_id:<34}{d['works']:>10}{pct(d['doi']['share']):>7}{pct(d['orcid']['share']):>8}  "
              f"{d['in_target_range']}")
        yrs = " ".join(f"{y}:{n}" for y, n in d["by_year"].items())
        print(f"    by year: {yrs}")
        top = " ".join(f"{v}:{n}" for v, n in list(d["by_venue_prefix"].items())[:8])
        print(f"    top venues: {top}")
        if d["prefixes_with_zero_hits_in_slice"]:
            print(f"    include prefixes with 0 works in this slice: {', '.join(d['prefixes_with_zero_hits_in_slice'])}")
    if result["include_prefixes_with_zero_records"]:
        print("\nprefixes with 0 records in ANY year/type (likely not real DBLP key prefixes): "
              + ", ".join(result["include_prefixes_with_zero_records"]))
    print(f"\nwrote {out} (+ .sha256, .provenance.json)")
    return 0


# ----------------------------------------------------------------------------- build

class SubsetWriter:
    """Streams one nested subset to a deterministic gzip (mtime 0, no file name) in a temp file."""

    def __init__(self, out_dir: str, name: str, size: int, prolog: bytes):
        self.dir = os.path.join(out_dir, name)
        self.name = name
        self.size = size
        os.makedirs(self.dir, exist_ok=True)
        self.path = os.path.join(self.dir, "dblp-subset.xml.gz")
        fd, self.tmp = tempfile.mkstemp(dir=self.dir, prefix=".tmp-", suffix=".part")
        self.raw = os.fdopen(fd, "wb")
        self.gz = gzip.GzipFile(filename="", mode="wb", fileobj=self.raw, mtime=0, compresslevel=6)
        self.gz.write(prolog + b"<dblp>\n")
        self.stats = Stats()
        self.keys: list[str] = []
        self.dois: set[str] = set()
        self.orcids: set[str] = set()

    def add(self, r: Rec, hit: str) -> None:
        self.gz.write(r.raw + b"\n")
        self.stats.add(r, hit)
        self.keys.append(r.key)
        self.dois.update(r.dois())
        self.orcids.update(r.orcids())

    def close(self) -> None:
        self.gz.write(b"</dblp>\n")
        self.gz.close()
        self.raw.close()

    def discard(self) -> None:
        for f in (self.gz, self.raw):
            try:
                f.close()
            except Exception:
                pass
        if os.path.exists(self.tmp):
            os.remove(self.tmp)


def replace_if_different(tmp: str, dest: str) -> bool:
    if os.path.exists(dest) and sha256_file(dest) == sha256_file(tmp):
        os.remove(tmp)
        return False
    os.replace(tmp, dest)
    return True


GZ_NAME = "dblp-subset.xml.gz"
XML_NAME = "dblp-subset.xml"


def materialize_one(dir_: str) -> dict:
    """Decompresses <dir_>/dblp-subset.xml.gz to <dir_>/dblp-subset.xml (D-07 item 7: the subsets are
    uploaded uncompressed so Hadoop sees several splits) and writes .sha256/.provenance.json.
    Gzip decompression is deterministic, so the bytes are the ones SubsetWriter fed to the
    compressor: prolog, <dblp>, records, </dblp>. Idempotent: an identical file is left alone."""
    gz = os.path.join(dir_, GZ_NAME)
    xml = os.path.join(dir_, XML_NAME)
    if not os.path.isfile(gz):
        raise SystemExit(f"{gz}: not found")
    gz_sha = sha256_file(gz)
    gz_bytes = os.path.getsize(gz)
    fd, tmp = tempfile.mkstemp(dir=dir_, prefix=".tmp-", suffix=".xml.part")
    h = hashlib.sha256()
    n = 0
    try:
        with os.fdopen(fd, "wb") as out, gzip.open(gz, "rb") as g:
            for chunk in iter(lambda: g.read(1 << 20), b""):
                out.write(chunk)
                h.update(chunk)
                n += len(chunk)
    except BaseException:
        if os.path.exists(tmp):
            os.remove(tmp)
        raise
    changed = replace_if_different(tmp, xml)
    prov = {}
    pp = gz + ".provenance.json"
    if os.path.isfile(pp):
        with open(pp, encoding="utf-8") as f:
            prov = json.load(f)
    for k in ("sha256", "bytes", "script", "script_version"):
        prov.pop(k, None)
    prov.update({"format": "dblp-xml", "derived_from": GZ_NAME, "xml_gz_sha256": gz_sha, "xml_gz_bytes": gz_bytes})
    changed |= write_sidecars(xml, None, prov)
    sha = sha256_file(xml)
    if sha != h.hexdigest() or os.path.getsize(xml) != n:
        raise SystemExit(f"{xml}: checksum or size differs from the decompressed stream")
    return {"xml_gz_sha256": gz_sha, "xml_gz_bytes": gz_bytes, "xml_sha256": sha, "xml_bytes": n, "_changed": changed}


def cmd_materialize(a) -> int:
    root = os.path.abspath(a.dir)
    names = [d for d in os.listdir(root) if os.path.isfile(os.path.join(root, d, GZ_NAME))]
    names.sort(key=lambda d: (d == "full", int(d[1:]) if d.startswith("n") and d[1:].isdigit() else 0, d))
    if not names:
        raise SystemExit(f"{root}: no <size>/{GZ_NAME} found (run build first)")
    res = {}
    for d in names:
        res[d] = materialize_one(os.path.join(root, d))
        r = res[d]
        print(f"  {d:<10} xml_bytes={r['xml_bytes']:<10} xml_gz_bytes={r['xml_gz_bytes']:<9} "
              f"{'written' if r['_changed'] else 'unchanged'}  xml_sha256={r['xml_sha256']}")
    bm = os.path.join(root, "build-manifest.json")
    if os.path.isfile(bm):
        with open(bm, encoding="utf-8") as f:
            m = json.load(f)
        for s in m["subsets"]:
            r = res.get(s["name"])
            if r:
                s["xml_gz_bytes"] = r["xml_gz_bytes"]
                s["xml_sha256"] = r["xml_sha256"]
                s["xml_bytes"] = r["xml_bytes"]
        m["uncompressed_xml"] = UNCOMPRESSED_NOTE
        ch = write_sidecars(bm, jbytes(m), {"input": m["input"], "input_sha256": m["input_sha256"],
                                            "format": "json", "label": m["label"]})
        print(f"  build-manifest.json {'updated' if ch else 'unchanged'}")
    print(f"output: {root}")
    return 0


UNCOMPRESSED_NOTE = ("<size>/dblp-subset.xml is the decompressed dblp-subset.xml.gz (D-07 item 7); sha256 and "
                     "byte size of both are recorded per subset")


def cmd_build(a) -> int:
    rule = Rule(a.rule, seed_override=a.seed, limit_override=a.record_limit)
    sizes = sorted({int(s) for s in a.sizes.split(",") if s.strip()})
    if not sizes or any(s <= 0 for s in sizes):
        raise SystemExit("--sizes must be positive integers")
    out_dir = os.path.abspath(a.out_dir)
    os.makedirs(out_dir, exist_ok=True)
    in_sha = sha256_file(a.inp)
    if not any(rule.include_set) and rule.record_limit is None and not a.allow_unbounded:
        raise SystemExit("rule selects every key and has no record_limit; set record_limit or pass "
                         "--allow-unbounded")
    if "journals/corr" not in rule.exclude_set:
        print("[subset_dblp] WARNING: journals/corr is not excluded by this rule", file=sys.stderr)
    spool_path = os.path.join(out_dir, ".spool.part")

    # Pass 1: scan, select, spool selected record bytes, keep (hash, offset, length).
    hashes = array.array("Q")
    offs = array.array("Q")
    lens = array.array("Q")
    t0 = time.monotonic()
    scanned = 0
    sc = DblpScanner(a.inp)
    with open(spool_path, "wb") as spool:
        for raw in sc.records():
            scanned += 1
            progress(scanned, t0, a.progress_every, "build pass 1")
            r = Rec(raw)
            if not r.key or rule.selects(r.tag, r.key, r.year, r.parts) is None:
                continue
            hashes.append(rank_hash(rule.seed, r.key))
            offs.append(spool.tell())
            lens.append(len(raw))
            spool.write(raw)
    prolog = sc.prolog
    if prolog and not prolog.endswith(b"\n"):
        prolog += b"\n"
    has_doctype = b"<!DOCTYPE" in prolog
    if not has_doctype:
        print("[subset_dblp] WARNING: input prolog has no DOCTYPE; Hadoop's named-entity handling "
              "needs <!DOCTYPE dblp SYSTEM \"dblp.dtd\">", file=sys.stderr)
    n = len(hashes)
    if n == 0:
        os.remove(spool_path)
        raise SystemExit("rule selected 0 works; nothing to build")

    # Rank by (hash, spool index): total order, ties broken by file order.
    order = sorted(range(n), key=lambda i: (hashes[i], i))
    full_n = n if rule.record_limit is None else min(n, rule.record_limit)
    rank = array.array("I", [0]) * n
    for r_, i in enumerate(order):
        rank[i] = r_
    del order
    targets: list[tuple[str, int]] = []
    skipped: list[dict] = []
    for s in sizes:
        if s < full_n:
            targets.append((f"n{s}", s))
        else:
            skipped.append({"size": s, "reason": f"slice has only {full_n} works (record_limit/ slice size); "
                                                   "covered by 'full'"})
    targets.append(("full", full_n))

    # Pass 2: spool in file order -> writers.
    writers = [SubsetWriter(out_dir, name, size, prolog) for name, size in targets]
    try:
        with open(spool_path, "rb") as spool:
            for i in range(n):
                rk = rank[i]
                active = [w for w in writers if rk < w.size]
                if not active:
                    continue
                spool.seek(offs[i])
                raw = spool.read(lens[i])
                r = Rec(raw)
                hit = rule.selects(r.tag, r.key, r.year, r.parts) or ""
                for w in active:
                    w.add(r, hit)
        for w in writers:
            w.close()
    except BaseException:
        for w in writers:
            w.discard()
        raise
    finally:
        if os.path.exists(spool_path):
            os.remove(spool_path)

    summary = []
    parent_of = {}
    prev = None
    for w in writers:
        parent_of[w.name] = prev
        prev = w.name
    for w in writers:
        base_prov = {"input": os.path.basename(a.inp), "input_sha256": in_sha, "label": a.label,
                     "rule_id": rule.rule_id, "rule_file_sha256": rule.file_sha256, "seed": rule.seed,
                     "hash_scheme": HASH_SCHEME, "subset_name": w.name, "subset_size": w.stats.works,
                     "nested_in": parent_of[w.name], "format": "dblp-xml-gz"}
        changed = replace_if_different(w.tmp, w.path)
        write_sidecars(w.path, None, dict(base_prov, records_written=w.stats.works,
                                          prolog_has_doctype=has_doctype))
        mz = materialize_one(w.dir)
        changed = changed or mz["_changed"]
        keys_b = ("\n".join(w.keys) + "\n").encode("utf-8")
        dois_b = ("\n".join(sorted(w.dois)) + "\n").encode("utf-8") if w.dois else b""
        orcids_b = ("\n".join(sorted(w.orcids)) + "\n").encode("utf-8") if w.orcids else b""
        for fname, data, fmt in (("keys.txt", keys_b, "text-lines"), ("dois.txt", dois_b, "text-lines"),
                                 ("orcids.txt", orcids_b, "text-lines")):
            write_sidecars(os.path.join(w.dir, fname), data, dict(base_prov, format=fmt))
        counts = w.stats.to_dict(venue_top=a.venue_top)
        counts.update({"label": a.label, "subset_name": w.name,
                       "distinct_dois": len(w.dois), "distinct_orcids": len(w.orcids),
                       "rule": rule.summary()})
        write_sidecars(os.path.join(w.dir, "counts.json"), jbytes(counts), dict(base_prov, format="json"))
        summary.append({"name": w.name, "works": w.stats.works, "distinct_dois": len(w.dois),
                        "distinct_orcids": len(w.orcids), "xml_gz_sha256": mz["xml_gz_sha256"],
                        "xml_gz_bytes": mz["xml_gz_bytes"], "xml_sha256": mz["xml_sha256"],
                        "xml_bytes": mz["xml_bytes"]})
        summary[-1]["_changed"] = changed
    manifest = {
        "label": a.label, "tool": "datasets/scripts/subset-dblp.sh build", "script_version": SCRIPT_VERSION,
        "input": os.path.basename(a.inp), "input_sha256": in_sha,
        "input_truncated": bool(sc.truncated_input or sc.mid_record or not sc.root_closed),
        "records_scanned": scanned, "rule": rule.summary(), "selected_before_limit": n,
        "full_size": full_n, "requested_sizes": sizes, "skipped_sizes": skipped,
        "prolog_has_doctype": has_doctype, "subsets": [{k: v for k, v in s.items() if not k.startswith("_")} for s in summary],
        "nesting": "n10000 subset of n30000 subset of ... subset of full (rank < size over one total order)",
        "uncompressed_xml": UNCOMPRESSED_NOTE,
    }
    write_sidecars(os.path.join(out_dir, "build-manifest.json"), jbytes(manifest),
                   {"input": manifest["input"], "input_sha256": in_sha, "format": "json", "label": a.label})
    print(f"label: {a.label}  scanned: {scanned}  selected: {n}  full: {full_n}")
    for s in summary:
        print(f"  {s['name']:<10} works={s['works']:<8} dois={s['distinct_dois']:<8} orcids={s['distinct_orcids']:<7} "
              f"{'written' if s['_changed'] else 'unchanged'}  sha256={s['xml_gz_sha256']}  "
              f"xml_bytes={s['xml_bytes']}")
    for s in skipped:
        print(f"  skipped size {s['size']}: {s['reason']}")
    print(f"output: {out_dir}")
    return 0


# ----------------------------------------------------------------------------- cli

def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    sub = ap.add_subparsers(dest="cmd", required=True)

    c = sub.add_parser("count", help="per-slice work counts in one pass")
    c.add_argument("--in", dest="inp", required=True)
    c.add_argument("--slices", nargs="+", required=True, help="rule YAML files (candidate slices)")
    c.add_argument("--out", required=True, help="counts JSON (sidecars written next to it)")
    c.add_argument("--label", required=True, choices=LABELS)
    c.add_argument("--target-min", type=int, default=110000)
    c.add_argument("--target-max", type=int, default=130000)
    c.add_argument("--venue-top", type=int, default=40)
    c.add_argument("--progress-every", type=int, default=500000)

    b = sub.add_parser("build", help="nested subsets for one rule")
    b.add_argument("--in", dest="inp", required=True)
    b.add_argument("--rule", required=True)
    b.add_argument("--out-dir", required=True)
    b.add_argument("--label", required=True, choices=LABELS)
    b.add_argument("--sizes", default=",".join(str(s) for s in DEFAULT_SIZES))
    b.add_argument("--seed", default=None, help="override the rule's seed (recorded in provenance)")
    b.add_argument("--record-limit", type=int, default=None, help="override the rule's record_limit")
    b.add_argument("--allow-unbounded", action="store_true")
    b.add_argument("--venue-top", type=int, default=40)
    b.add_argument("--progress-every", type=int, default=500000)

    m = sub.add_parser("materialize", help="write <size>/dblp-subset.xml from each <size>/dblp-subset.xml.gz")
    m.add_argument("--dir", required=True, help="build output root (holds n10000/, ..., full/)")

    a = ap.parse_args()
    if a.cmd == "materialize":
        if not os.path.isdir(a.dir):
            raise SystemExit(f"--dir: not a directory: {a.dir}")
        return cmd_materialize(a)
    if not os.path.isfile(a.inp):
        raise SystemExit(f"--in: not a file: {a.inp}")
    return cmd_count(a) if a.cmd == "count" else cmd_build(a)


if __name__ == "__main__":
    sys.exit(main())
