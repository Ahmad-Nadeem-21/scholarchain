#!/usr/bin/env python3
"""P16-V2-X8 freeze helper (experiment-engineer). Reads local .ops outputs, never modifies them.

Subcommands (every output goes to a NEW path; an existing target is refused):
  vector-load  --src .ops/vector-load-v2 --driver1 F --driver2 F --out DIR
      writes redacted copies of summary.json and the two driver outputs, a redacted copy of units.jsonl
      (small), a ledger digest (path, bytes, sha256 of the ORIGINAL ledger.jsonl, per-index event counts and
      token sums; the 7 MB file is not copied), and redaction-report.json. rejected.jsonl / retries.jsonl
      are written by the loader only when non-empty; when absent the report says so (summary: 0 and 0).
  ledger       --src SPEND.jsonl --out DIR [--derived DIR2]
      redacted copy of the spend ledger (every line kept, usd/tokens/calls/activity/kind/at kept) plus an
      aggregate (totals by activity and kind, retrieval split by run directory) with exact Decimal sums.
  calls        --results-dir DIR --out FILE
      call counts per mode from the raw E-RESULTS-v1 lines (embedding, query_vectors, status counts).
  sums         DIR...
      write DIR/SHA256SUMS (sha256sum format, sorted, LF); refuses an existing SHA256SUMS.
  scan         PATH...
      scan files for account IDs (12 digits), arn:aws, the bucket name pattern, AKIA/ASIA keys, tokens,
      home paths, AWS hosts; exit 1 when anything is found.

Redaction rules (applied in this order, literal text; counts are reported):
  R1 vector bucket  scholarchain-dev-vectors-<12 digits>        -> <vector-bucket>
  R2 ARN            arn:aws[-a-z]*:...  (up to a quote, space, comma, semicolon) -> <arn>
  R3 account ID     a 12-digit run not touching letters, digits or '.' -> <account-id>
  R4 home path      [file:///]X:\\..\\Users\\konum or X:/Users/konum -> <home>   (any slash style)
  R5 AWS profile    profile=scholarchain / "awsProfile": "scholarchain" -> <aws-profile>
  R6 AWS host       <name>.amazonaws.com -> <aws-host>
  R7 access keys    AKIA|ASIA + 12..20 alphanumerics -> <aws-access-key>
"""
import argparse
import hashlib
import json
import re
import sys
from collections import Counter, defaultdict
from decimal import Decimal
from pathlib import Path

RULES = [
    ("R1_vector_bucket", re.compile(r"scholarchain-dev-vectors-\d{12}"), "<vector-bucket>"),
    ("R2_arn", re.compile(r"arn:aws[-a-z]*:[^\"\s,;]+"), "<arn>"),
    ("R3_account_id", re.compile(r"(?<![0-9A-Za-z.])\d{12}(?![0-9A-Za-z])"), "<account-id>"),
    ("R4_home_path", re.compile(r"(?:file:/{2,3})?[A-Za-z]:(?:\\{1,4}|/+)Users(?:\\{1,4}|/+)konum"), "<home>"),
    ("R5_aws_profile", re.compile(r"(?<=profile=)scholarchain\b|(?<=\"awsProfile\": \")scholarchain(?=\")"), "<aws-profile>"),
    ("R6_aws_host", re.compile(r"[A-Za-z0-9.-]+\.amazonaws\.com"), "<aws-host>"),
    ("R7_access_key", re.compile(r"\b(?:AKIA|ASIA)[0-9A-Z]{12,20}\b"), "<aws-access-key>"),
]


def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with p.open("rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return h.hexdigest()


def redact(text: str, counts: Counter) -> str:
    for name, rx, repl in RULES:
        text, n = rx.subn(repl, text)
        counts[name] += n
    return text


def write_new(p: Path, data: bytes) -> None:
    p.parent.mkdir(parents=True, exist_ok=True)
    with p.open("xb") as f:  # refuses to overwrite
        f.write(data)


def redacted_copy(src: Path, dst: Path, counts: Counter) -> dict:
    raw = src.read_bytes()
    out = redact(raw.decode("utf-8"), counts).encode("utf-8")
    write_new(dst, out)
    return {"source": src.name, "source_bytes": len(raw), "source_sha256": hashlib.sha256(raw).hexdigest(),
            "copy": dst.name, "copy_bytes": len(out), "copy_sha256": hashlib.sha256(out).hexdigest()}


def cmd_vector_load(a):
    src, out = Path(a.src), Path(a.out)
    files, per_file = [], {}
    total = Counter()
    for srcp, name in ((src / "summary.json", "summary.json"), (Path(a.driver1), "driver-attempt1-failed-sso.out"),
                       (Path(a.driver2), "driver-attempt2-completed.out"), (src / "units.jsonl", "units.jsonl")):
        c = Counter()
        info = redacted_copy(srcp, out / name, c)
        info["redactions"] = {k: v for k, v in c.items() if v}
        files.append(info)
        total.update(c)
    # ledger.jsonl digest (not copied)
    lp = src / "ledger.jsonl"
    ev = defaultdict(Counter)
    tok = defaultdict(int)
    first = last = None
    n = 0
    for line in lp.open(encoding="utf-8"):
        d = json.loads(line)
        idx = d.get("index", "").split("/")[-1]
        ev[idx][d.get("t", "?")] += 1
        tok[idx] += int(d.get("tokens", 0) or 0)
        at = d.get("at")
        if at:
            first = at if first is None or at < first else first
            last = at if last is None or at > last else last
        n += 1
    digest = {"schema": "VECTOR-LOAD-LEDGER-DIGEST-v1", "original_file": "ledger.jsonl (kept local under .ops, git-ignored; contains the bucket name, so not copied)",
              "bytes": lp.stat().st_size, "sha256": sha256_file(lp), "lines": n, "first_at": first, "last_at": last,
              "per_index": {k: {"events": dict(v), "tokens": tok[k]} for k, v in sorted(ev.items())}}
    write_new(out / "ledger-digest.json", (json.dumps(digest, indent=2, sort_keys=True) + "\n").encode())
    units = Counter()
    for line in (src / "units.jsonl").open(encoding="utf-8"):
        units[json.loads(line)["index"]] += 1
    rej, ret = src / "rejected.jsonl", src / "retries.jsonl"
    report = {"schema": "VECTOR-LOAD-REDACTION-REPORT-v1", "rules": [r[0] + " -> " + r[2] for r in RULES],
              "files": files, "redaction_counts_total": {k: v for k, v in total.items() if v},
              "units_per_index": dict(sorted(units.items())),
              "rejected.jsonl": "absent in the loader output directory (the loader writes it only when a vector is rejected); summary.json rejected=0" if not rej.exists() else "present",
              "retries.jsonl": "absent in the loader output directory (the loader writes it only on a retry); summary.json retries=0" if not ret.exists() else "present"}
    write_new(out / "redaction-report.json", (json.dumps(report, indent=2, sort_keys=True) + "\n").encode())
    print(json.dumps(report["redaction_counts_total"]), "units", dict(units), "ledger lines", n)


def cmd_ledger(a):
    src, out = Path(a.src), Path(a.out)
    counts = Counter()
    raw = src.read_bytes()
    lines_out = []
    agg = defaultdict(lambda: {"usd": Decimal(0), "tokens": 0, "calls": 0, "lines": 0})
    ret_dir = defaultdict(lambda: {"usd": Decimal(0), "tokens": 0, "calls": 0, "lines": 0})
    by_act = defaultdict(lambda: {"usd": Decimal(0), "tokens": 0, "calls": 0, "lines": 0})
    total = {"usd": Decimal(0), "tokens": 0, "calls": 0, "lines": 0}
    budgets, ats = set(), []
    for line in raw.decode("utf-8").splitlines():
        d = json.loads(line)
        lines_out.append(redact(line, counts))
        for tgt in (agg[(d["activity"], d["kind"])], by_act[d["activity"]], total):
            tgt["usd"] += Decimal(d["usd"]); tgt["tokens"] += d["tokens"]; tgt["calls"] += d["calls"]; tgt["lines"] += 1
        if d["activity"] == "retrieval":
            rd = re.split(r"[\\/]+", d["runDir"].rstrip("\\/"))[-1]
            t = ret_dir[(rd, d["kind"])]
            t["usd"] += Decimal(d["usd"]); t["tokens"] += d["tokens"]; t["calls"] += d["calls"]; t["lines"] += 1
        budgets.add(d["budgetId"]); ats.append(d["at"])
    copy = ("\n".join(lines_out) + "\n").encode("utf-8")
    write_new(out / "phase16-v2-spend.redacted.jsonl", copy)
    def fmt(t):
        return {"usd": str(t["usd"]), "tokens": t["tokens"], "calls": t["calls"], "lines": t["lines"]}
    agg_doc = {"schema": "SPEND-AGGREGATE-v1", "source_bytes": len(raw), "source_sha256": hashlib.sha256(raw).hexdigest(),
               "copy_bytes": len(copy), "copy_sha256": hashlib.sha256(copy).hexdigest(), "budget_ids": sorted(budgets),
               "first_at": min(ats), "last_at": max(ats),
               "total": fmt(total), "by_activity": {k: fmt(v) for k, v in sorted(by_act.items())},
               "by_activity_kind": {f"{k[0]}/{k[1]}": fmt(v) for k, v in sorted(agg.items())},
               "retrieval_by_run_dir_and_kind": {f"{k[0]}/{k[1]}": fmt(v) for k, v in sorted(ret_dir.items())},
               "redaction_rules": [r[0] + " -> " + r[2] for r in RULES], "redaction_counts": {k: v for k, v in counts.items() if v},
               "note": "usd values are exact Decimal sums of the per-line usd strings; per-line fields usd/tokens/calls/activity/kind/at/budgetId are unchanged in the copy; runDir and loadKey are redacted by the rules above"}
    outd = Path(a.derived) if a.derived else out
    write_new(outd / "spend-aggregate.json", (json.dumps(agg_doc, indent=2, sort_keys=True) + "\n").encode())
    print(json.dumps({k: agg_doc[k] for k in ("total", "by_activity", "redaction_counts")}, indent=1))


def cmd_calls(a):
    res = Path(a.results_dir)
    doc = {}
    for p in sorted(res.glob("results-*.jsonl")):
        c = Counter()
        emb = qv = n = 0
        for line in p.open(encoding="utf-8"):
            d = json.loads(line)
            n += 1
            c[d["status"]] += 1
            ac = d.get("aws_calls") or {}
            emb += ac.get("embedding", 0)
            qv += ac.get("query_vectors", 0)
        doc[p.stem.replace("results-", "")] = {"lines": n, "status": dict(c), "embedding_calls": emb, "query_vectors_calls": qv}
    doc["_totals"] = {"embedding_calls": sum(v["embedding_calls"] for k, v in doc.items() if k != "_totals"),
                      "query_vectors_calls": sum(v["query_vectors_calls"] for k, v in doc.items() if k != "_totals")}
    write_new(Path(a.out), (json.dumps(doc, indent=2, sort_keys=True) + "\n").encode())
    print(json.dumps(doc, indent=1))


SCANS = [("account_id_12_digits", re.compile(r"(?<![0-9A-Za-z.])\d{12}(?![0-9A-Za-z])")), ("arn_aws", re.compile(r"arn:aws")),
         ("vector_bucket", re.compile(r"scholarchain-dev-vectors")), ("access_key", re.compile(r"\b(?:AKIA|ASIA)[0-9A-Z]{12,}")),
         ("home_path", re.compile(r"Users(?:\\{1,4}|/)konum", re.I)), ("aws_host", re.compile(r"amazonaws\.com")),
         ("secret_token_word", re.compile(r"(?i)(secret|password|bearer|aws_session_token|x-amz-security-token|sessionToken)")),
         ("aws_profile_name", re.compile(r"profile=scholarchain|\"awsProfile\": \"scholarchain\"|\"aws_profile\": \"scholarchain\""))]


def cmd_scan(a):
    hits = Counter()
    for pth in a.paths:
        p = Path(pth)
        files = sorted(q for q in p.rglob("*") if q.is_file()) if p.is_dir() else [p]
        for f in files:
            t = f.read_text(encoding="utf-8", errors="replace")
            for name, rx in SCANS:
                n = len(rx.findall(t))
                if n:
                    hits[(str(f), name)] += n
    for (f, name), n in sorted(hits.items()):
        print(f"HIT {name} x{n} {f}")
    print("scan clean" if not hits else f"scan found {len(hits)} (file,pattern) groups")
    return 1 if hits else 0


def cmd_sums(a):
    """Write DIR/SHA256SUMS (sha256sum format, sorted by name, LF); refuses an existing SHA256SUMS."""
    for d in a.dirs:
        dp = Path(d)
        names = sorted(p.name for p in dp.iterdir() if p.is_file() and p.name != "SHA256SUMS")
        write_new(dp / "SHA256SUMS", "".join(f"{sha256_file(dp / n)}  {n}\n" for n in names).encode("utf-8"))
        print(f"{d}: {len(names)} files")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sp = ap.add_subparsers(dest="cmd", required=True)
    v = sp.add_parser("vector-load"); v.add_argument("--src", required=True); v.add_argument("--driver1", required=True); v.add_argument("--driver2", required=True); v.add_argument("--out", required=True)
    l = sp.add_parser("ledger"); l.add_argument("--src", required=True); l.add_argument("--out", required=True); l.add_argument("--derived")
    c = sp.add_parser("calls"); c.add_argument("--results-dir", required=True); c.add_argument("--out", required=True)
    m = sp.add_parser("sums"); m.add_argument("dirs", nargs="+")
    s = sp.add_parser("scan"); s.add_argument("paths", nargs="+")
    a = ap.parse_args()
    return {"vector-load": cmd_vector_load, "ledger": cmd_ledger, "calls": cmd_calls, "scan": cmd_scan, "sums": cmd_sums}[a.cmd](a) or 0


if __name__ == "__main__":
    sys.exit(main())
