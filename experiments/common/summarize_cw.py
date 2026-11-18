#!/usr/bin/env python3
"""Time-series summariser (experiment-engineer) for CloudWatch exports and polled state. Local only,
standard library only; raw inputs are only read.

Inputs (any number of each)
  --cw FILE     JSON from `aws cloudwatch get-metric-data` ({"MetricDataResults":[{"Id","Label","Timestamps","Values"}]})
  --poll FILE   JSON Lines {"utc": "...Z", "data": ...} written by the POLL commands in
                experiments/common/cw_export_commands.txt. `data` is flattened to numeric series: a list of
                objects with an "n" key becomes <n>.<field>; numeric strings (SQS attributes) are converted.
Outputs (in --out)
  series_summary.csv   per series: samples, first/last UTC, min, max, UTC of first max, last value
  series_events.csv    per series: every change of value between consecutive samples (UTC, from, to)
  derived_events.json  with --drain A,B: first UTC after the peak of A+B at which both are 0 ("drained_at"),
                       the UTC of the peak, and the seconds between them; with --first-above S:T: first UTC
                       at which series S exceeds T (e.g. time to first task)
Series names for --cw are the Labels; for --poll the flattened paths.
Label (M5) is required: --label REAL-DATA or FIXTURE, copied into every file.
"""
from __future__ import annotations

import argparse
import csv
import json
import sys
from datetime import datetime, timezone
from pathlib import Path

LABELS = ("REAL-DATA", "FIXTURE")


def t(s) -> datetime:
    d = datetime.fromisoformat(str(s).replace("Z", "+00:00"))
    return d if d.tzinfo else d.replace(tzinfo=timezone.utc)


def num(v):
    if isinstance(v, bool):
        return None
    if isinstance(v, (int, float)):
        return float(v)
    if isinstance(v, str):
        try:
            return float(v)
        except ValueError:
            return None
    return None


def flatten(obj, prefix, out):
    if isinstance(obj, dict):
        for k, v in obj.items():
            flatten(v, f"{prefix}{k}.", out)
    elif isinstance(obj, list):
        for i, v in enumerate(obj):
            key = v.get("n") if isinstance(v, dict) and "n" in v else i
            flatten({k: x for k, x in v.items() if k != "n"} if isinstance(v, dict) and "n" in v else v, f"{prefix}{key}.", out)
    else:
        x = num(obj)
        if x is not None:
            out[prefix[:-1]] = x


def load(cw_files, poll_files):
    series: dict[str, list[tuple[datetime, float]]] = {}
    for f in cw_files:
        for r in json.loads(Path(f).read_text(encoding="utf-8")).get("MetricDataResults", []):
            name = r.get("Label") or r.get("Id")
            pts = sorted(zip((t(x) for x in r.get("Timestamps", [])), r.get("Values", [])))
            series.setdefault(name, []).extend(pts)
    for f in poll_files:
        for line in Path(f).read_text(encoding="utf-8").splitlines():
            if not line.strip():
                continue
            rec = json.loads(line)
            flat: dict[str, float] = {}
            flatten(rec.get("data"), "", flat)
            for k, v in flat.items():
                series.setdefault(k, []).append((t(rec["utc"]), v))
    return {k: sorted(v) for k, v in series.items()}


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--cw", action="append", default=[])
    ap.add_argument("--poll", action="append", default=[])
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--label", required=True, choices=LABELS)
    ap.add_argument("--drain", help="A,B series names whose sum must return to 0")
    ap.add_argument("--first-above", action="append", default=[], help="SERIES:THRESHOLD")
    a = ap.parse_args(argv)
    if not (a.cw or a.poll):
        print("error: give at least one --cw or --poll file", file=sys.stderr)
        return 2
    for f in a.cw + a.poll:
        if Path(f).resolve() in a.out.resolve().parents or Path(f).resolve().parent == a.out.resolve():
            print("error: --out must not be the raw directory of an input", file=sys.stderr)
            return 2
    series = load(a.cw, a.poll)
    a.out.mkdir(parents=True, exist_ok=True)
    with (a.out / "series_summary.csv").open("w", encoding="utf-8", newline="") as f1, \
            (a.out / "series_events.csv").open("w", encoding="utf-8", newline="") as f2:
        w1, w2 = csv.writer(f1, lineterminator="\n"), csv.writer(f2, lineterminator="\n")
        w1.writerow(["label", "series", "samples", "first_utc", "last_utc", "min", "max", "first_max_utc", "last_value"])
        w2.writerow(["label", "series", "utc", "from", "to"])
        for name, pts in sorted(series.items()):
            vals = [v for _, v in pts]
            mx = max(vals)
            w1.writerow([a.label, name, len(pts), pts[0][0].isoformat(), pts[-1][0].isoformat(), min(vals), mx,
                         next(ts for ts, v in pts if v == mx).isoformat(), vals[-1]])
            for (_, v0), (ts, v1) in zip(pts, pts[1:]):
                if v1 != v0:
                    w2.writerow([a.label, name, ts.isoformat(), v0, v1])
    derived = {"label": a.label, "generated_by": "experiments/common/summarize_cw.py"}
    if a.drain:
        na, nb = a.drain.split(",")
        sa, sb = dict(series[na]), dict(series[nb])
        times = sorted(set(sa) & set(sb))
        tot = [(ts, sa[ts] + sb[ts]) for ts in times]
        peak_ts, peak = max(tot, key=lambda x: x[1])
        drained = next((ts for ts, v in tot if ts > peak_ts and v == 0), None)
        derived["drain"] = {"series": [na, nb], "peak_total": peak, "peak_utc": peak_ts.isoformat(),
                            "drained_at": drained.isoformat() if drained else None,
                            "seconds_peak_to_drained": (drained - peak_ts).total_seconds() if drained else None,
                            "note": "sampling resolution bounds the accuracy; peak/zero are first occurrences in the samples"}
    for spec in a.first_above:
        name, thr = spec.rsplit(":", 1)
        hit = next((ts for ts, v in series[name] if v > float(thr)), None)
        derived.setdefault("first_above", {})[spec] = hit.isoformat() if hit else None
    (a.out / "derived_events.json").write_text(json.dumps(derived, indent=2) + "\n", encoding="utf-8")
    print(f"series={len(series)} label={a.label}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
