"""Validate datasets/dataset-manifest.yaml and datasets/samples/.

Owner: dataset-engineer. Called by datasets/scripts/validate-datasets.sh; offline only.

Checks (each failure is printed as FAIL and makes the exit code 1):
  M1  manifest parses; required top-level keys present
  M2  dataset IDs are exactly the selected set
  M3  every required field of every dataset entry is present and non-empty
  M4  license.verified=false requires an "UNVERIFIED:" license value
  M5  S3 prefixes are templates on ${SCHOLARCHAIN_RAW_BUCKET}; no literal bucket anywhere
  M6  schema notes and scripts referenced by the manifest exist
  M7  credential fields hold environment variable names only
  M8  optional subset_rule.exclusions entries are well formed (see check_exclusions)
  M9  datasets/subsets/*.yaml candidate slice rules are well formed and listed in dblp.subset_rule.candidate_slices
  S1  every sample file is listed in SHA256SUMS, and every checksum verifies
  S2  sample files are within the size cap
  S3  XML samples parse; JSONL samples hold one JSON object per line
  S4  synthetic guard: DOIs use the 10.99999 prefix, ORCID iDs use 0000-0000-*
Markers: every "UNVERIFIED:" and "PENDING:" value is listed. With --strict they fail.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import sys
import xml.etree.ElementTree as ET

try:
    import yaml
except ImportError:  # pragma: no cover
    print("FAIL M1 PyYAML is not installed (python -m pip install pyyaml)", file=sys.stderr)
    sys.exit(1)

EXPECTED_IDS = {"dblp", "openalex", "orcid", "crossref", "semantic_scholar"}
TOP_LEVEL = ["manifest_version", "owning_agent", "s3_layout", "sample_policy", "datasets",
             "known_unresolved_dataset_questions"]
# (path, allow_empty)
REQUIRED = [
    ("name", False), ("purpose", False), ("role", False), ("required", False), ("owning_agent", False),
    ("source.official_url", False), ("source.official_url_provenance", False),
    ("source.documentation_urls", False), ("source.availability", False), ("source.data_urls", True),
    ("license.value", False), ("license.verified", False), ("license.verification_source", False),
    ("license.attribution_required", False), ("license.redistribution_of_extracts", False),
    ("snapshot.snapshot_date", False), ("snapshot.retrieval_date", False), ("snapshot.release_naming", False),
    ("retrieval.bounded_command", False), ("retrieval.bounded_default", False),
    ("retrieval.sample_command", False), ("retrieval.full_command", False),
    ("format.file_format", False), ("format.compression", False), ("format.encoding", False),
    ("format.record_boundary", False),
    ("size.expected_compressed", False), ("size.expected_uncompressed", False),
    ("size.expected_record_count", False), ("size.observed", False),
    ("s3_prefixes.raw", False), ("s3_prefixes.subset", False),
    ("checksums.algorithm", False), ("checksums.local", False), ("checksums.upstream_published", False),
    ("checksums.etag_policy", False),
    ("schema.scholarchain_schema_version", False), ("schema.schema_note", False),
    ("schema.upstream_schema", False), ("schema.upstream_schema_version", False),
    ("subset_rule.version", False), ("subset_rule.smoke", False), ("subset_rule.integrated_run", False),
    ("subset_rule.parameters_from_config", False),
    ("update_method.strategy", False), ("update_method.incremental", False), ("update_method.staleness", False),
    ("linkage_keys.keys", False), ("linkage_keys.provenance", False),
    ("privacy_notes", False), ("limitations", False), ("validation_commands", False),
    ("sample.files", False), ("sample.synthetic", False), ("sample.schema_note", False),
    ("open_questions", True),
]
BUCKET_PREFIX = "s3://${SCHOLARCHAIN_RAW_BUCKET}/"
MARKERS = ("UNVERIFIED:", "PENDING:")
DOI_RE = re.compile(r"\b10\.\d{4,9}/", re.IGNORECASE)
ORCID_RE = re.compile(r"\b\d{4}-\d{4}-\d{4}-\d{3}[\dX]\b")
SCRIPT_REF_RE = re.compile(r"datasets/scripts/[A-Za-z0-9_./-]+\.(?:sh|py)")

failures: list[str] = []


def fail(code: str, msg: str) -> None:
    failures.append(f"FAIL {code} {msg}")


def get(d, dotted):
    cur = d
    for part in dotted.split("."):
        if not isinstance(cur, dict) or part not in cur:
            return None, False
        cur = cur[part]
    return cur, True


def is_empty(v) -> bool:
    return v is None or (isinstance(v, (str, list, dict)) and len(v) == 0)


def walk_strings(node, path=""):
    if isinstance(node, dict):
        for k, v in node.items():
            yield from walk_strings(v, f"{path}.{k}" if path else str(k))
    elif isinstance(node, list):
        for i, v in enumerate(node):
            yield from walk_strings(v, f"{path}[{i}]")
    elif isinstance(node, str):
        yield path, node


def sha256_file(p: str) -> str:
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


EXCLUSION_FIELDS = ("id", "match", "applies_to", "disposition", "decision", "rationale", "evidence")
EXCLUSION_OPS = {"prefix", "equals"}
EXCLUSION_SCOPES = {"smoke", "integrated_run"}


def check_exclusions(ds_id: str, ds) -> None:
    """M8: optional subset_rule.exclusions. Each item names a field-level match (op prefix or
    equals on a non-empty value), the subset rules it applies to, disposition 'excluded', and
    a recorded decision, rationale and evidence. IDs are unique within the dataset."""
    excl, present = get(ds, "subset_rule.exclusions")
    if not present:
        return
    where = f"{ds_id}.subset_rule.exclusions"
    if not isinstance(excl, list) or not excl:
        fail("M8", f"{where}: must be a non-empty list when present")
        return
    seen: set[str] = set()
    for i, item in enumerate(excl):
        at = f"{where}[{i}]"
        if not isinstance(item, dict):
            fail("M8", f"{at}: must be a mapping")
            continue
        for k in EXCLUSION_FIELDS:
            if is_empty(item.get(k)):
                fail("M8", f"{at}.{k}: missing or empty")
        xid = str(item.get("id") or "")
        if xid:
            if xid in seen:
                fail("M8", f"{at}.id: duplicate id {xid!r}")
            seen.add(xid)
        match = item.get("match")
        if match is not None:
            if not isinstance(match, dict):
                fail("M8", f"{at}.match: must be a mapping with field, op, value")
            else:
                for k in ("field", "op", "value"):
                    if is_empty(match.get(k)) or not isinstance(match.get(k), str):
                        fail("M8", f"{at}.match.{k}: missing, empty, or not a string")
                if match.get("op") is not None and match.get("op") not in EXCLUSION_OPS:
                    fail("M8", f"{at}.match.op: {match.get('op')!r} not in {sorted(EXCLUSION_OPS)}")
        scopes = item.get("applies_to")
        if scopes is not None:
            if not isinstance(scopes, list) or any(s not in EXCLUSION_SCOPES for s in scopes):
                fail("M8", f"{at}.applies_to: must be a list drawn from {sorted(EXCLUSION_SCOPES)}")
        disp = item.get("disposition")
        if disp is not None and disp != "excluded":
            fail("M8", f"{at}.disposition: must be 'excluded' (an included-but-flagged class is not "
                       "an exclusion; record it elsewhere)")


SLICE_REQUIRED_EXCLUDES = ("journals/corr", "reference")


def check_subsets(ddir: str, repo: str, datasets) -> None:
    """M9: datasets/subsets/*.yaml are well-formed candidate slice rules (the data files the DBLP
    subset tool reads) and match the manifest's dblp.subset_rule.candidate_slices list. Frozen
    parameters stay PENDING in the manifest until the human chooses a slice."""
    sdir = os.path.join(ddir, "subsets")
    files = sorted(f for f in os.listdir(sdir) if f.endswith(".yaml")) if os.path.isdir(sdir) else []
    dblp = datasets.get("dblp") if isinstance(datasets, dict) else None
    listed, present = get(dblp or {}, "subset_rule.candidate_slices")
    if not present:
        if files:
            fail("M9", "dblp.subset_rule.candidate_slices missing although datasets/subsets/ has rule files")
        return
    if not isinstance(listed, list) or not listed:
        fail("M9", "dblp.subset_rule.candidate_slices must be a non-empty list")
        return
    listed_paths = []
    for i, item in enumerate(listed):
        path = item.get("file") if isinstance(item, dict) else None
        if not path or not os.path.isfile(os.path.join(repo, path)):
            fail("M9", f"dblp.subset_rule.candidate_slices[{i}].file: not found: {path}")
        else:
            listed_paths.append(path)
    for f in files:
        if f"datasets/subsets/{f}" not in listed_paths:
            fail("M9", f"datasets/subsets/{f}: not listed in dblp.subset_rule.candidate_slices")
    seen: set[str] = set()
    for f in files:
        at = f"datasets/subsets/{f}"
        try:
            with open(os.path.join(sdir, f), encoding="utf-8") as fh:
                r = yaml.safe_load(fh)
        except (OSError, yaml.YAMLError) as e:
            fail("M9", f"{at}: cannot load: {e}")
            continue
        if not isinstance(r, dict):
            fail("M9", f"{at}: not a mapping")
            continue
        if r.get("kind") != "candidate-slice":
            fail("M9", f"{at}: kind must be candidate-slice")
        rid = str(r.get("rule_id") or "")
        if rid != f[:-5]:
            fail("M9", f"{at}: rule_id {rid!r} must equal the file name stem {f[:-5]!r}")
        if rid in seen:
            fail("M9", f"{at}: duplicate rule_id")
        seen.add(rid)
        yrs = r.get("years") or {}
        if not (isinstance(yrs.get("from"), int) and isinstance(yrs.get("to"), int) and yrs["from"] <= yrs["to"]):
            fail("M9", f"{at}: years.from/years.to must be integers with from <= to")
        types = r.get("types")
        if not isinstance(types, list) or not types or any(t not in (
                "article", "inproceedings", "proceedings", "book", "incollection", "phdthesis",
                "mastersthesis", "www", "person", "data") for t in types):
            fail("M9", f"{at}: types must be a non-empty list of DBLP record element names")
        inc, exc = r.get("include_key_prefixes"), r.get("exclude_key_prefixes")
        if not isinstance(inc, list) or not isinstance(exc, list):
            fail("M9", f"{at}: include_key_prefixes and exclude_key_prefixes must be lists")
            continue
        for need in SLICE_REQUIRED_EXCLUDES:
            if need not in [str(x).rstrip("/") for x in exc]:
                fail("M9", f"{at}: exclude_key_prefixes must contain {need!r} (D-01 decision 3)")
        if len(set(inc)) != len(inc):
            fail("M9", f"{at}: duplicate include prefix")
        if not r.get("seed"):
            fail("M9", f"{at}: seed missing")
        if not isinstance(r.get("record_limit"), int) or r["record_limit"] <= 0:
            fail("M9", f"{at}: record_limit must be a positive integer for a candidate slice")
        pv = r.get("prefix_verification") or {}
        conf = pv.get("confirmed_prefixes")
        if not isinstance(conf, list) or any(c not in inc for c in conf):
            fail("M9", f"{at}: prefix_verification.confirmed_prefixes must be a list drawn from include_key_prefixes")
        if inc and not str(pv.get("status", "")).strip():
            fail("M9", f"{at}: prefix_verification.status missing (state which prefixes are confirmed)")
        if conf and not pv.get("confirmed_source"):
            fail("M9", f"{at}: confirmed prefixes need prefix_verification.confirmed_source")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--datasets-dir", required=True)
    ap.add_argument("--strict", action="store_true")
    a = ap.parse_args()

    ddir = os.path.abspath(a.datasets_dir)
    repo = os.path.dirname(ddir)
    manifest_path = os.path.join(ddir, "dataset-manifest.yaml")
    samples_dir = os.path.join(ddir, "samples")

    # M1
    try:
        with open(manifest_path, encoding="utf-8") as f:
            m = yaml.safe_load(f)
    except (OSError, yaml.YAMLError) as e:
        print(f"FAIL M1 cannot load manifest: {e}")
        return 1
    if not isinstance(m, dict):
        print("FAIL M1 manifest is not a mapping")
        return 1
    for k in TOP_LEVEL:
        if is_empty(m.get(k)):
            fail("M1", f"top-level key missing or empty: {k}")

    datasets = m.get("datasets") or {}
    # M2
    ids = set(datasets.keys()) if isinstance(datasets, dict) else set()
    if ids != EXPECTED_IDS:
        fail("M2", f"dataset IDs {sorted(ids)} != expected {sorted(EXPECTED_IDS)}")

    max_bytes = int((m.get("sample_policy") or {}).get("max_file_bytes") or 65536)
    manifest_samples: set[str] = set()

    for ds_id, ds in sorted(datasets.items()):
        if not isinstance(ds, dict):
            fail("M3", f"{ds_id}: entry is not a mapping")
            continue
        # M3
        for path, allow_empty in REQUIRED:
            v, present = get(ds, path)
            if not present:
                fail("M3", f"{ds_id}.{path}: missing")
            elif not allow_empty and is_empty(v):
                fail("M3", f"{ds_id}.{path}: empty")
        for list_field in ("privacy_notes", "limitations", "validation_commands"):
            v = ds.get(list_field)
            if v is not None and not isinstance(v, list):
                fail("M3", f"{ds_id}.{list_field}: must be a list")
        # M4
        lic_value, _ = get(ds, "license.value")
        lic_verified, _ = get(ds, "license.verified")
        if lic_verified is False and not str(lic_value or "").startswith("UNVERIFIED:"):
            fail("M4", f"{ds_id}.license: verified=false but value is not an UNVERIFIED: placeholder")
        if lic_verified is True:
            src, _ = get(ds, "license.verification_source")
            if not src or str(src).startswith("none"):
                fail("M4", f"{ds_id}.license: verified=true needs a real verification_source")
        # M5
        for key in ("raw", "subset"):
            p, _ = get(ds, f"s3_prefixes.{key}")
            p = str(p or "")
            if not p.startswith(BUCKET_PREFIX):
                fail("M5", f"{ds_id}.s3_prefixes.{key}: must start with {BUCKET_PREFIX}")
            if f"/{ds_id}/snapshot_date=${{SNAPSHOT_DATE}}/" not in p:
                fail("M5", f"{ds_id}.s3_prefixes.{key}: must contain /{ds_id}/snapshot_date=${{SNAPSHOT_DATE}}/")
        # M6
        for path in ("schema.schema_note", "sample.schema_note"):
            note, _ = get(ds, path)
            if note and not os.path.isfile(os.path.join(repo, note)):
                fail("M6", f"{ds_id}.{path}: file not found: {note}")
        if ds.get("sample", {}).get("synthetic") is not True:
            fail("S4", f"{ds_id}.sample.synthetic must be true (committed samples are synthetic only)")
        for sf in (ds.get("sample", {}).get("files") or []):
            manifest_samples.add(sf)
            if not os.path.isfile(os.path.join(repo, sf)):
                fail("M6", f"{ds_id}.sample.files: not found: {sf}")
        # M7
        creds = ds.get("access_credentials") or {}
        for k, v in creds.items():
            if k.endswith("_env_var") and not re.fullmatch(r"[A-Z_][A-Z0-9_]*", str(v)):
                fail("M7", f"{ds_id}.access_credentials.{k}: must be an environment variable name")
        # M8
        check_exclusions(ds_id, ds)

    # M9
    check_subsets(ddir, repo, datasets)

    # M5 (global) and M6 (scripts) and markers
    markers: list[tuple[str, str]] = []
    for path, s in walk_strings(m):
        for lit in re.findall(r"s3://[^\s\"']+", s):
            if not lit.startswith(BUCKET_PREFIX) and not lit.startswith("s3://${SCHOLARCHAIN_RAW_BUCKET}"):
                fail("M5", f"{path}: literal S3 location {lit!r}; use the bucket variable")
        for ref in SCRIPT_REF_RE.findall(s):
            if not os.path.isfile(os.path.join(repo, ref)):
                fail("M6", f"{path}: referenced script not found: {ref}")
        stripped = s.strip()
        for mk in MARKERS:
            if mk in stripped:
                markers.append((mk.rstrip(":"), path))
                break

    # S1-S4
    sums_path = os.path.join(samples_dir, "SHA256SUMS")
    listed: dict[str, str] = {}
    if not os.path.isfile(sums_path):
        fail("S1", "datasets/samples/SHA256SUMS missing")
    else:
        with open(sums_path, encoding="utf-8") as f:
            for n, line in enumerate(f, 1):
                line = line.rstrip("\n")
                if not line:
                    continue
                mm = re.fullmatch(r"([0-9a-f]{64})  (\S+)", line)
                if not mm:
                    fail("S1", f"SHA256SUMS line {n} malformed")
                    continue
                listed[mm.group(2)] = mm.group(1)
    on_disk = []
    for root, _dirs, files in os.walk(samples_dir):
        for fn in files:
            rel = os.path.relpath(os.path.join(root, fn), samples_dir).replace(os.sep, "/")
            if rel in ("SHA256SUMS", "README.md"):
                continue
            on_disk.append(rel)
    for rel in sorted(on_disk):
        full = os.path.join(samples_dir, rel)
        if rel not in listed:
            fail("S1", f"sample not listed in SHA256SUMS: {rel}")
        elif sha256_file(full) != listed[rel]:
            fail("S1", f"checksum mismatch: {rel}")
        if f"datasets/samples/{rel}" not in manifest_samples:
            fail("S1", f"sample not referenced by any manifest entry: {rel}")
        size = os.path.getsize(full)
        if size > max_bytes:
            fail("S2", f"{rel}: {size} bytes > cap {max_bytes}")
        with open(full, "rb") as f:
            raw = f.read()
        text = raw.decode("utf-8", errors="replace")
        if rel.endswith(".xml"):
            try:
                ET.fromstring(raw)
            except ET.ParseError as e:
                fail("S3", f"{rel}: XML parse error: {e}")
        elif rel.endswith(".jsonl"):
            for n, line in enumerate(text.splitlines(), 1):
                if not line.strip():
                    continue
                try:
                    obj = json.loads(line)
                except json.JSONDecodeError as e:
                    fail("S3", f"{rel}:{n}: invalid JSON: {e}")
                    continue
                if not isinstance(obj, dict):
                    fail("S3", f"{rel}:{n}: not a JSON object")
        else:
            fail("S3", f"{rel}: unsupported sample extension")
        for doi in DOI_RE.findall(text):
            if doi.lower() != "10.99999/":
                fail("S4", f"{rel}: DOI prefix {doi!r} is not the synthetic prefix 10.99999/")
        for orcid in ORCID_RE.findall(text):
            if not orcid.startswith("0000-0000-"):
                fail("S4", f"{rel}: ORCID-like iD {orcid!r} is outside the synthetic 0000-0000-* range")
    for rel in listed:
        if not os.path.isfile(os.path.join(samples_dir, rel)):
            fail("S1", f"SHA256SUMS lists a missing file: {rel}")

    # Report
    print(f"manifest: {os.path.relpath(manifest_path, repo)}")
    print(f"datasets: {', '.join(sorted(ids))}")
    print(f"samples checked: {len(on_disk)}")
    counts = {k: sum(1 for mk, _ in markers if mk == k) for k in ("UNVERIFIED", "PENDING")}
    print(f"markers: UNVERIFIED={counts['UNVERIFIED']} PENDING={counts['PENDING']}")
    for mk, path in markers:
        print(f"  {mk:<10} {path}")
    if a.strict and markers:
        fail("STRICT", f"{len(markers)} UNVERIFIED/PENDING markers remain")
    for line in failures:
        print(line)
    if failures:
        print(f"RESULT: FAIL ({len(failures)} failure(s))")
        return 1
    print("RESULT: PASS (structure, prefixes, samples, checksums)" +
          ("" if not markers else "; placeholders remain, see markers above"))
    return 0


if __name__ == "__main__":
    sys.exit(main())
