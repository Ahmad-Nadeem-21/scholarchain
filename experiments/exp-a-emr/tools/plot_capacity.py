#!/usr/bin/env python3
"""Render EMR capacity over time from frozen CloudWatch exports (raw JSON only).

Usage:
  python experiments/exp-a-emr/tools/plot_capacity.py \
      --raw-dir experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/S1 \
      --out-dir experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z \
      --title "..."   (optional)

Reads cw-emr-H-{CoreNodesRunning,CoreNodesRequested,ContainerPending,ContainerAllocated}.json
(each {"Label", "Datapoints":[{"Timestamp","Maximum","Unit"}]}), sorts datapoints by timestamp,
and writes capacity-over-time.png, capacity-over-time.svg and capacity-series.tsv.
Output is deterministic for fixed inputs and library versions (no dates or tool versions embedded
in the files; fixed SVG hash salt). Timestamps are used as exported (their own UTC offset).
It never writes into --raw-dir and never calls AWS.
"""
import argparse
import json
import sys
from datetime import datetime
from pathlib import Path

METRICS = ["CoreNodesRunning", "CoreNodesRequested", "ContainerPending", "ContainerAllocated"]


def load_series(raw_dir: Path, metric: str):
    j = json.loads((raw_dir / f"cw-emr-H-{metric}.json").read_text(encoding="utf-8"))
    if j.get("Label") != metric:
        raise SystemExit(f"{metric}: unexpected Label {j.get('Label')!r}")
    pts = sorted((datetime.fromisoformat(d["Timestamp"]), float(d["Maximum"])) for d in j["Datapoints"])
    return pts


def build(raw_dir: Path):
    series = {m: load_series(raw_dir, m) for m in METRICS}
    times = sorted({t for s in series.values() for t, _ in s})
    lookup = {m: dict(s) for m, s in series.items()}
    return series, times, lookup


def write_tsv(path: Path, times, lookup):
    lines = ["timestamp\t" + "\t".join(METRICS)]
    for t in times:
        row = [t.isoformat()]
        for m in METRICS:
            v = lookup[m].get(t)
            row.append("" if v is None else ("%g" % v))
        lines.append("\t".join(row))
    path.write_bytes(("\n".join(lines) + "\n").encode("utf-8"))


def render(series, out_dir: Path, title: str):
    import matplotlib
    matplotlib.use("Agg")
    matplotlib.rcParams["svg.hashsalt"] = "scholarchain-capacity-v1"
    matplotlib.rcParams["svg.fonttype"] = "none"
    import matplotlib.dates as mdates
    import matplotlib.pyplot as plt

    fig, (ax1, ax2) = plt.subplots(2, 1, figsize=(10, 6), sharex=True)
    for m, style in (("CoreNodesRunning", "-"), ("CoreNodesRequested", "--")):
        xs, ys = zip(*series[m])
        ax1.step(xs, ys, where="post", linestyle=style, marker="o", markersize=3, label=m)
    ax1.set_ylabel("core nodes (Maximum, 60 s)")
    ax1.set_ylim(0, 5)
    ax1.legend(loc="upper left")
    ax1.grid(True, alpha=0.3)
    ax1.set_title(title)
    for m, style in (("ContainerPending", "-"), ("ContainerAllocated", "--")):
        xs, ys = zip(*series[m])
        ax2.step(xs, ys, where="post", linestyle=style, marker="o", markersize=3, label=m)
    ax2.set_ylabel("containers (Maximum, 60 s)")
    ax2.legend(loc="upper left")
    ax2.grid(True, alpha=0.3)
    first = series[METRICS[0]][0][0]
    ax2.xaxis.set_major_formatter(mdates.DateFormatter("%H:%M", tz=first.tzinfo))
    ax2.set_xlabel("time of day (offset as exported: %s)" % first.strftime("%z"))
    fig.tight_layout()
    fig.savefig(out_dir / "capacity-over-time.png", dpi=120, metadata={"Software": None})
    fig.savefig(out_dir / "capacity-over-time.svg", metadata={"Date": None, "Creator": None})
    plt.close(fig)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--raw-dir", required=True, type=Path)
    ap.add_argument("--out-dir", required=True, type=Path)
    ap.add_argument("--title", default="EMR cluster H capacity (CloudWatch AWS/ElasticMapReduce, Maximum per 60 s)")
    ap.add_argument("--no-image", action="store_true", help="write only the TSV (no plotting library needed)")
    a = ap.parse_args(argv)
    series, times, lookup = build(a.raw_dir)
    a.out_dir.mkdir(parents=True, exist_ok=True)
    write_tsv(a.out_dir / "capacity-series.tsv", times, lookup)
    if not a.no_image:
        render(series, a.out_dir, a.title)
    return 0


if __name__ == "__main__":
    sys.exit(main())
