#!/usr/bin/env python3
"""FIXTURE self-test for experiments/exp-a-emr/tools/plot_capacity.py. Not a result.
Run: python experiments/exp-a-emr/tests/test_plot_capacity.py
"""
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

TOOL = Path(__file__).resolve().parents[1] / "tools" / "plot_capacity.py"
METRICS = ["CoreNodesRunning", "CoreNodesRequested", "ContainerPending", "ContainerAllocated"]


def make_raw(d: Path):
    for i, m in enumerate(METRICS):
        pts = [{"Timestamp": f"2026-01-01T10:0{n}:00-06:00", "Maximum": float(n + i), "Unit": "Count"} for n in (2, 0, 1)]  # unsorted
        (d / f"cw-emr-H-{m}.json").write_text(json.dumps({"Label": m, "Datapoints": pts}))


class Plot(unittest.TestCase):
    def run_tool(self, d, out, *extra):
        return subprocess.run([sys.executable, str(TOOL), "--raw-dir", str(d), "--out-dir", str(out), *extra], capture_output=True, text=True)

    def test_tsv_sorted_and_raw_untouched(self):
        with tempfile.TemporaryDirectory() as t:
            d = Path(t) / "raw"
            d.mkdir()
            make_raw(d)
            before = {p.name: p.read_bytes() for p in d.iterdir()}
            r = self.run_tool(d, Path(t) / "out", "--no-image")
            self.assertEqual(r.returncode, 0, r.stderr)
            rows = (Path(t) / "out" / "capacity-series.tsv").read_text().splitlines()
            self.assertEqual(rows[0], "timestamp\t" + "\t".join(METRICS))
            self.assertEqual(rows[1].split("\t")[1:], ["0", "1", "2", "3"])
            self.assertEqual(rows[3].split("\t")[1:], ["2", "3", "4", "5"])
            self.assertEqual(before, {p.name: p.read_bytes() for p in d.iterdir()})

    def test_deterministic_images(self):
        try:
            import matplotlib  # noqa: F401
        except ImportError:
            self.skipTest("matplotlib not installed")
        with tempfile.TemporaryDirectory() as t:
            d = Path(t) / "raw"
            d.mkdir()
            make_raw(d)
            outs = []
            for n in ("a", "b"):
                o = Path(t) / n
                r = self.run_tool(d, o)
                self.assertEqual(r.returncode, 0, r.stderr)
                outs.append(o)
            for f in ("capacity-over-time.png", "capacity-over-time.svg", "capacity-series.tsv"):
                self.assertEqual((outs[0] / f).read_bytes(), (outs[1] / f).read_bytes(), f)


if __name__ == "__main__":
    unittest.main()
