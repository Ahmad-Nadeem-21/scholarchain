#!/usr/bin/env python3
"""Experiment A: compute the EMR-phase cost figure for the D-03 item 9 stop rule from the saved
`aws emr describe-cluster` exports of cluster H and cluster S. Local only; reads files, writes one new
JSON file (exclusive create, raw, checksummed by the human afterwards). Makes no AWS call.

The stop rule compares ONE number with USD 3.00. Which number is an OPEN HUMAN DECISION; this tool prints both
definitions side by side and recommends neither:
  emr_clusters_only    sum over clusters of NormalizedInstanceHours / units_per_instance_hour * (ec2 + emr surcharge)
  session_cumulative   emr_clusters_only + baseline_per_hour * hours_since_deploy + route53_zone (+ other fixed costs given)
Unit prices are arguments with UNVERIFIED defaults (M8 table, agent-report-14/45): m5.xlarge EC2 0.192, EMR 0.048
per instance-hour, session baseline 0.36 per hour (measured, decisions D-01), Route 53 zone 0.50 (measured).
NormalizedInstanceHours counts m5.xlarge as 8 units (xlarge = 8): units_per_instance_hour default 8. UNVERIFIED:
check one cluster against the console before relying on the figure. EBS and the S3/Neptune extras are not in
emr_clusters_only.

Usage:
  python experiments/A/tools/emr_phase_cost.py --cluster H=experiments/A/raw/S1/emr/describe-cluster-H.json \
      --cluster S=experiments/A/raw/S1/emr/describe-cluster-S.json --hours-since-deploy 3.6 \
      --out experiments/A/raw/S1/cost/emr-phase-cost.json --label REAL-DATA
Exit codes: 0 ok; 2 input error.
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

LABELS = ("REAL-DATA", "FIXTURE")


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--cluster", action="append", required=True, help="NAME=path to describe-cluster JSON (repeat)")
    ap.add_argument("--hours-since-deploy", type=float, required=True)
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--label", required=True, choices=LABELS)
    ap.add_argument("--ec2-per-instance-hour", type=float, default=0.192)
    ap.add_argument("--emr-per-instance-hour", type=float, default=0.048)
    ap.add_argument("--units-per-instance-hour", type=float, default=8.0)
    ap.add_argument("--baseline-per-hour", type=float, default=0.36)
    ap.add_argument("--route53-zone", type=float, default=0.50)
    ap.add_argument("--other-fixed", type=float, default=0.0)
    ap.add_argument("--stop-rule-usd", type=float, default=3.00)
    a = ap.parse_args(argv)
    if a.hours_since_deploy < 0:
        print("error: --hours-since-deploy must not be negative", file=sys.stderr)
        return 2
    names = [spec.partition("=")[0] for spec in a.cluster]
    if len(set(names)) != len(names):
        print("error: duplicate --cluster name", file=sys.stderr)
        return 2
    per = {}
    for spec in a.cluster:
        name, _, path = spec.partition("=")
        if not path:
            print("error: --cluster NAME=path", file=sys.stderr)
            return 2
        try:
            c = json.loads(Path(path).read_text(encoding="utf-8")).get("Cluster", {})
            nih = c["NormalizedInstanceHours"]
        except (OSError, KeyError, ValueError):
            print(f"error: {path} is not a describe-cluster export with NormalizedInstanceHours", file=sys.stderr)
            return 2
        inst_h = nih / a.units_per_instance_hour
        per[name] = {"normalized_instance_hours": nih, "instance_hours": round(inst_h, 3),
                     "state": c.get("Status", {}).get("State"), "release": c.get("ReleaseLabel"),
                     "usd": round(inst_h * (a.ec2_per_instance_hour + a.emr_per_instance_hour), 3)}
    emr = round(sum(v["usd"] for v in per.values()), 2)
    cum = round(emr + a.baseline_per_hour * a.hours_since_deploy + a.route53_zone + a.other_fixed, 2)
    out = {"label": a.label, "kind": "ESTIMATE (unit prices UNVERIFIED)", "clusters": per,
           "prices": {"ec2": a.ec2_per_instance_hour, "emr": a.emr_per_instance_hour, "units_per_instance_hour": a.units_per_instance_hour,
                      "baseline_per_hour": a.baseline_per_hour, "route53_zone": a.route53_zone, "other_fixed": a.other_fixed},
           "hours_since_deploy": a.hours_since_deploy, "stop_rule_usd": a.stop_rule_usd,
           "definitions": {"emr_clusters_only": emr, "session_cumulative": cum},
           "stop_rule_exceeded": {"emr_clusters_only": emr > a.stop_rule_usd, "session_cumulative": cum > a.stop_rule_usd},
           "open_decision": "the human states which definition applies before start-loaders; this file recommends none",
           "inputs": [spec.partition("=")[2] for spec in a.cluster]}
    a.out.parent.mkdir(parents=True, exist_ok=True)
    with a.out.open("x", encoding="utf-8") as f:
        json.dump(out, f, indent=2)
        f.write("\n")
    print(json.dumps(out["definitions"]), json.dumps(out["stop_rule_exceeded"]))
    return 0


if __name__ == "__main__":
    sys.exit(main())
