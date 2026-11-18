"""Deterministic, offline per-size filter of the enrichment files (Phase 15 change set 2, D-03 item 8).

Owner: dataset-engineer. Called by datasets/scripts/filter-enrichment.sh. No network access.

Enrichment is fetched ONCE for the largest subset (fetch-enrichment.sh, --subset-dir .../full).
This tool writes, for each nested DBLP subset size, the enrichment records restricted to that
subset's identifiers, so a smaller Hadoop run does not read (or pay for) the larger one's files.

Inputs
  --subset-root DIR   output root of subset-dblp.sh build: DIR/<label>/{dois.txt,orcids.txt,counts.json}
                      for labels n<digits> and full (default: every such directory found)
  --enrich-dir DIR    fetch-enrichment.sh --out-dir (default datasets/.work/enrichment), holding
                      openalex/{openalex-works,openalex-authors}.jsonl.gz, crossref/crossref-works.jsonl.gz,
                      orcid/orcid-records.jsonl.gz, each with its .provenance.json
Output  (--out-dir, default datasets/.work/enrichment-sized)
  <source>/size=<label>/<name>.jsonl.gz  + .sha256 + .provenance.json
  filter-manifest.json                   per-size counts and match rates, nesting checks
Rules (deterministic: no timestamps, no randomness, input order kept, deterministic gzip)
  openalex works   keep when the work's DOI (doi.org prefix stripped, lowercased) is in dois.txt
  openalex authors keep when the author id occurs in the authorships of a KEPT work
  crossref works   keep when DOI (lowercased) is in dois.txt
  orcid records    keep when orcid-identifier.path (upper-cased) is in orcids.txt
Safety: the id lists of the sizes must be nested (smaller subset of larger) or the run fails; an
input whose provenance says complete=false is refused unless --allow-incomplete; a rerun that
produces identical bytes reports "unchanged". Records are copied byte for byte (line level).
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import json
import os
import re
import sys

SCRIPT_VERSION = "1"
LABELS = ("FIXTURE", "REAL-DATA")
SIZE_DIR_RE = re.compile(r"^(n\d+|full)$")
OA_AUTHOR_RE = re.compile(r"^A\d+$")
DOI_PREFIX_RE = re.compile(r"(?i)^https?://(dx\.)?doi\.org/")
SOURCES = (  # (source dir, file stem)
    ("openalex", "openalex-works"),
    ("openalex", "openalex-authors"),
    ("crossref", "crossref-works"),
    ("orcid", "orcid-records"),
)


def sha256_bytes(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


def gz_bytes(body: bytes) -> bytes:
    buf = io.BytesIO()
    with gzip.GzipFile(filename="", mode="wb", fileobj=buf, mtime=0, compresslevel=6) as g:
        g.write(body)
    return buf.getvalue()


def write_if_changed(path: str, data: bytes) -> bool:
    if os.path.isfile(path):
        with open(path, "rb") as f:
            if f.read() == data:
                return False
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + ".tmp"
    with open(tmp, "wb") as f:
        f.write(data)
    os.replace(tmp, path)
    return True


def read_ids(path: str, norm) -> set[str]:
    if not os.path.isfile(path):
        return set()
    with open(path, "rb") as f:
        return {norm(l.strip()) for l in f.read().decode("utf-8").split("\n") if l.strip()}


def sha_of_file(path: str) -> str:
    with open(path, "rb") as f:
        return sha256_bytes(f.read())


def norm_doi(s) -> str:
    return DOI_PREFIX_RE.sub("", (s or "").strip()).lower()


def oa_short(i) -> str:
    return re.sub(r"(?i)^https://openalex\.org/", "", (i or "").strip()).upper()


def read_lines(path: str) -> list[bytes]:
    with gzip.open(path, "rb") as f:
        return [l for l in f.read().split(b"\n") if l.strip()]


def work_author_ids(rec: dict) -> set[str]:
    out = set()
    for au in rec.get("authorships") or []:
        aid = oa_short(((au or {}).get("author") or {}).get("id"))
        if OA_AUTHOR_RE.match(aid):
            out.add(aid)
    return out


def load_input(enrich: str, src: str, stem: str, allow_incomplete: bool) -> tuple[list[bytes], dict, str]:
    path = os.path.join(enrich, src, f"{stem}.jsonl.gz")
    if not os.path.isfile(path):
        raise SystemExit(f"missing input {path}")
    prov_path = path + ".provenance.json"
    if not os.path.isfile(prov_path):
        raise SystemExit(f"missing provenance {prov_path}: refusing an enrichment file without provenance")
    with open(prov_path, encoding="utf-8") as f:
        prov = json.load(f)
    if prov.get("complete") is not True and not allow_incomplete:
        raise SystemExit(f"{prov_path}: complete is not true (stop_reason={prov.get('stop_reason')!r}); "
                         "finish the fetch or pass --allow-incomplete")
    sha = sha_of_file(path)
    if prov.get("sha256") and prov["sha256"] != sha:
        raise SystemExit(f"{path}: sha256 differs from its provenance sidecar")
    return read_lines(path), prov, sha


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--subset-root", required=True)
    ap.add_argument("--enrich-dir", required=True)
    ap.add_argument("--out-dir", required=True)
    ap.add_argument("--label", required=True, choices=LABELS)
    ap.add_argument("--sizes", default="", help="comma list of size directories (default: all found)")
    ap.add_argument("--allow-incomplete", action="store_true")
    a = ap.parse_args(argv)

    found = sorted(d for d in os.listdir(a.subset_root)
                   if SIZE_DIR_RE.match(d) and os.path.isdir(os.path.join(a.subset_root, d)))
    sizes = [s for s in a.sizes.split(",") if s] or found
    for s in sizes:
        if s not in found:
            raise SystemExit(f"size directory {s!r} not found under {a.subset_root} (found: {found})")
    # smallest to largest (full last)
    sizes.sort(key=lambda s: (s == "full", int(s[1:]) if s != "full" else 0))

    ids = {}
    for s in sizes:
        d = os.path.join(a.subset_root, s)
        ids[s] = {"dois": read_ids(os.path.join(d, "dois.txt"), norm_doi),
                  "orcids": read_ids(os.path.join(d, "orcids.txt"), lambda x: x.upper()),
                  "dois_sha256": sha_of_file(os.path.join(d, "dois.txt")) if os.path.isfile(os.path.join(d, "dois.txt")) else None,
                  "orcids_sha256": sha_of_file(os.path.join(d, "orcids.txt")) if os.path.isfile(os.path.join(d, "orcids.txt")) else None}
    nesting = []
    for small, big in zip(sizes, sizes[1:]):
        for k in ("dois", "orcids"):
            missing = ids[small][k] - ids[big][k]
            if missing:
                raise SystemExit(f"not nested: {len(missing)} {k} of {small} are not in {big}")
        nesting.append({"smaller": small, "larger": big, "dois_nested": True, "orcids_nested": True})

    inputs = {}
    for src, stem in SOURCES:
        inputs[stem] = load_input(a.enrich_dir, src, stem, a.allow_incomplete)

    manifest = {"script": "datasets/scripts/filter-enrichment.sh", "script_version": SCRIPT_VERSION,
                "label": a.label, "sizes": sizes, "nesting_checks": nesting, "per_size": {}, "inputs": {}}
    for stem, (lines, prov, sha) in inputs.items():
        manifest["inputs"][stem] = {"sha256": sha, "records": len(lines), "complete": prov.get("complete"),
                                    "retrieved_at_utc": prov.get("retrieved_at_utc"),
                                    "fetch_label": prov.get("label")}

    changed_any = False
    kept_prev: dict[str, set[str]] = {}
    for s in sizes:
        dois, orcids = ids[s]["dois"], ids[s]["orcids"]
        outs: dict[str, tuple[list[bytes], dict]] = {}

        # openalex works
        lines, _, _ = inputs["openalex-works"]
        kept, author_ids, found_dois = [], set(), set()
        for l in lines:
            r = json.loads(l)
            d = norm_doi(r.get("doi"))
            if d in dois:
                kept.append(l)
                found_dois.add(d)
                author_ids |= work_author_ids(r)
        outs["openalex-works"] = (kept, {"list": "dois.txt", "list_count": len(dois), "ids_matched": len(found_dois)})
        # openalex authors
        lines, _, _ = inputs["openalex-authors"]
        kept, got = [], set()
        for l in lines:
            r = json.loads(l)
            aid = oa_short(r.get("id"))
            if aid in author_ids:
                kept.append(l)
                got.add(aid)
        outs["openalex-authors"] = (kept, {"list": "(author ids of kept openalex works)",
                                           "list_count": len(author_ids), "ids_matched": len(got)})
        # crossref
        lines, _, _ = inputs["crossref-works"]
        kept, got = [], set()
        for l in lines:
            d = norm_doi(json.loads(l).get("DOI"))
            if d in dois:
                kept.append(l)
                got.add(d)
        outs["crossref-works"] = (kept, {"list": "dois.txt", "list_count": len(dois), "ids_matched": len(got)})
        # orcid
        lines, _, _ = inputs["orcid-records"]
        kept, got = [], set()
        for l in lines:
            p = ((json.loads(l).get("orcid-identifier") or {}).get("path") or "").upper()
            if p in orcids:
                kept.append(l)
                got.add(p)
        outs["orcid-records"] = (kept, {"list": "orcids.txt", "list_count": len(orcids), "ids_matched": len(got)})

        per = {"dois_in_list": len(dois), "orcids_in_list": len(orcids), "files": {}}
        for src, stem in SOURCES:
            kept, info = outs[stem]
            body = b"".join(l + b"\n" for l in kept)
            data = gz_bytes(body)
            sha = sha256_bytes(data)
            base = os.path.join(a.out_dir, src, f"size={s}", f"{stem}.jsonl.gz")
            n_in = len(inputs[stem][0])
            rate = round(info["ids_matched"] / info["list_count"], 4) if info["list_count"] else None
            in_prov = inputs[stem][1]
            prov = {"dataset": src, "stem": stem, "size": s, "label": a.label, "file": os.path.basename(base),
                    "records_in": n_in, "records_kept": len(kept), "list": info["list"],
                    "list_sha256": ids[s]["dois_sha256"] if info["list"] == "dois.txt" else
                    (ids[s]["orcids_sha256"] if info["list"] == "orcids.txt" else None),
                    "list_count": info["list_count"], "ids_matched": info["ids_matched"], "match_rate": rate,
                    "source_file_sha256": inputs[stem][2], "source_retrieved_at_utc": in_prov.get("retrieved_at_utc"),
                    "source_fetch_label": in_prov.get("label"), "source_complete": in_prov.get("complete"),
                    "sha256": sha, "bytes": len(data),
                    "script": "datasets/scripts/filter-enrichment.sh", "script_version": SCRIPT_VERSION}
            c1 = write_if_changed(base, data)
            c2 = write_if_changed(base + ".sha256", f"{sha}  {os.path.basename(base)}\n".encode())
            c3 = write_if_changed(base + ".provenance.json", (json.dumps(prov, indent=2, sort_keys=True) + "\n").encode())
            changed_any |= c1 or c2 or c3
            per["files"][stem] = {"records": len(kept), "list_count": info["list_count"],
                                  "ids_matched": info["ids_matched"], "match_rate": rate, "sha256": sha}
            # nesting of the outputs themselves: keys kept at the smaller size must be kept at the larger
            keyset = set(kept)
            prev = kept_prev.get(stem)
            if prev is not None and not prev <= keyset:
                raise SystemExit(f"output not nested for {stem} at {s}")
            kept_prev[stem] = keyset
        manifest["per_size"][s] = per

    mchanged = write_if_changed(os.path.join(a.out_dir, "filter-manifest.json"),
                                (json.dumps(manifest, indent=2, sort_keys=True) + "\n").encode())
    print(("changed" if (changed_any or mchanged) else "unchanged") + f": {len(sizes)} sizes -> {a.out_dir}")
    for s in sizes:
        f = manifest["per_size"][s]["files"]
        print(f"  {s:<10} " + " ".join(f"{k}={v['records']}({v['match_rate']})" for k, v in f.items()))
    return 0


if __name__ == "__main__":
    sys.exit(main())
