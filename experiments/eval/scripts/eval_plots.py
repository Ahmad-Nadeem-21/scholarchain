"""Plots for the Phase 16 evaluation, regenerated from raw/ and results/*.json only (matplotlib, Agg backend).

  python experiments/eval/scripts/eval_plots.py
Run the group scripts first (results/*.json must exist). If matplotlib is missing the script says so and exits 0.
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from evallib import RESULTS  # noqa: E402

try:
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    matplotlib.rcParams["svg.hashsalt"] = "scholarchain-phase16"  # deterministic SVG ids
except ImportError:  # pragma: no cover
    print("matplotlib not available: plots skipped")
    sys.exit(0)

from eval_g5_perf import series  # noqa: E402

OUT = RESULTS / "plots"


def save(fig, name):
    OUT.mkdir(parents=True, exist_ok=True)
    fig.savefig(OUT / f"{name}.png", dpi=130, bbox_inches="tight")
    fig.savefig(OUT / f"{name}.svg", bbox_inches="tight", metadata={"Date": None})
    plt.close(fig)


def capacity():
    fig, ax = plt.subplots(figsize=(8, 4))
    ax2 = ax.twinx()
    for name, style in (("CoreNodesRunning", "-"), ("CoreNodesRequested", "--")):
        s = series(name)
        ax.step([t for t, _ in s], [v for _, v in s], style, where="post", label=name)
    s = series("ContainerPending")
    ax2.plot([t for t, _ in s], [v for _, v in s], ":", color="gray", label="ContainerPending")
    ax.set_ylabel("core nodes")
    ax2.set_ylabel("pending containers")
    ax.set_title("EMR cluster H, 2026-11-22 (UTC-6): scale-out measured, scale-in not measured")
    h1, l1 = ax.get_legend_handles_labels()
    h2, l2 = ax2.get_legend_handles_labels()
    ax.legend(h1 + h2, l1 + l2, loc="upper left", fontsize=8)
    fig.autofmt_xdate()
    save(fig, "g5_emr_capacity")


def scaling():
    r = json.load(open(RESULTS / "g5_perf/g5_perf_results.json", encoding="utf-8"))["local_scaling_10k_vs_100k"]
    rows = [x for x in r["counters"] if x["ratio"] is not None and x["counter"] != "OVERSIZE_BLOCKS"]
    fig, ax = plt.subplots(figsize=(8, 4))
    ax.barh([f"{x['stage']} {x['counter']}" for x in rows], [x["ratio"] for x in rows])
    ax.axvline(10, color="red", linestyle="--", label="10x input")
    ax.axvline(r["hadoop_cli_elapsed_ms"]["ratio"], color="green", linestyle=":", label="Hadoop CLI time ratio")
    ax.set_xlabel("n100000 / n10000")
    ax.set_title("Local Hadoop, 100k vs 10k (ER and Spark not available at 100k)")
    ax.legend(fontsize=8)
    save(fig, "g5_local_scaling_ratio")


def sweep():
    r = json.load(open(RESULTS / "g1_er/g1_er_results.json", encoding="utf-8"))["threshold_sensitivity_researcher_probabilistic"]
    fig, ax = plt.subplots(figsize=(7, 4))
    for part, ls in (("partition_holdout", "-"), ("partition_calibration", "--")):
        s = r[part]
        ax.plot([x["accept_threshold"] for x in s], [x["precision"] for x in s], ls, marker="o", label=f"precision {part[10:]}")
        ax.plot([x["accept_threshold"] for x in s], [x["recall"] for x in s], ls, marker="s", label=f"recall {part[10:]}")
    ax.set_xlabel("accept threshold")
    ax.set_title("PRELIMINARY: researcher threshold sensitivity (synthetic-sample gold, N=168 set)")
    ax.legend(fontsize=7)
    save(fig, "g1_threshold_sensitivity_PRELIMINARY")


def factory():
    r = json.load(open(RESULTS / "g6_factory/g6_factory_results.json", encoding="utf-8"))["per_phase"]
    fig, ax = plt.subplots(figsize=(9, 4))
    x = range(len(r))
    ax.bar(x, [p["approve"] for p in r], label="APPROVE")
    ax.bar(x, [p["request_changes"] for p in r], bottom=[p["approve"] for p in r], label="REQUEST_CHANGES")
    ax.set_xticks(list(x))
    ax.set_xticklabels([p["phase"][-2:] for p in r])
    ax.set_xlabel("phase")
    ax.set_ylabel("reviewer reports with parsed verdict")
    ax.set_title("Reviewer verdicts per phase (regex-parsed)")
    ax.legend()
    save(fig, "g6_reviewer_verdicts")


if __name__ == "__main__":
    for fn in (capacity, scaling, sweep, factory):
        fn()
    print("plots written to", OUT)
