"""Tests for the G2 M1 check (duplicate-DOI canonical works and COAUTHORED_WITH excess support), P16-CS2-X1.

  python -m unittest discover -s experiments/eval/tests -p "test_m1.py" -v

1. A tiny synthetic fixture with hand-computed answers (stdlib + pandas; skipped without pandas).
2. A synthetic parquet run directory through m1_main (--no-frozen-check path, refusal to overwrite). Needs pyarrow.
3. The FROZEN v2 run (run:v1:640666acad851b6bff49e24cb06fa7b7, .ops/, local-only): asserts the figures in
   docs/agent-runs/phase-16/m1-diagnosis.md. Skipped when the run directory is not present. The v2 figures are
   facts about the v2 run; they are NOT an expectation for any v3 run.
No AWS, no model call, no pipeline run.
"""
import argparse
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "scripts"))

import eval_g2_graph as g2  # noqa: E402

try:
    import pandas as pd
except ImportError:  # pragma: no cover
    pd = None
try:
    import pyarrow  # noqa: F401
    HAVE_ARROW = True
except ImportError:  # pragma: no cover
    HAVE_ARROW = False


def fixture():
    # DOI X: works A, B (size 2). DOI Y: works D, E, F (size 3). C has another DOI, G has none, H has an empty DOI.
    works = pd.DataFrame(dict(
        canonicalWorkId=["A", "B", "C", "D", "E", "F", "G", "H"],
        doi=["10.1/X", " 10.1/x ", "10.1/c", "10.1/y", "10.1/Y", "10.1/y", None, ""]))
    coauthor = pd.DataFrame(dict(edgeId=["e1", "e2", "e3", "e4", "e5"],
                                 windowKey=["W1", "W1", "W2", "W2", "W2"]))
    rows = [("e1", "A"), ("e1", "B"), ("e1", "C"),      # X twice -> +1
            ("e2", "A"), ("e2", "C"),                   # X once -> 0
            ("e3", "A"), ("e3", "B"), ("e3", "D"),      # X twice -> +1, Y once
            ("e4", "D"), ("e4", "E"), ("e4", "F"),      # Y three times -> +2
            ("e5", "G"), ("e5", "H")]                   # no usable DOI -> 0
    support = pd.DataFrame(dict(edgeId=[r[0] for r in rows], workId=[r[1] for r in rows]))
    return works, coauthor, support


@unittest.skipIf(pd is None, "pandas not installed")
class M1Synthetic(unittest.TestCase):
    def test_clusters_and_excess_works(self):
        r = g2.m1_duplicate_doi(*fixture())
        self.assertEqual(r["duplicate_doi_clusters"], 2)
        self.assertEqual(r["works_in_clusters"], 5)
        self.assertEqual(r["excess_works"], 3)  # (2-1) + (3-1)
        self.assertEqual(r["cluster_size_histogram"], {"2": 1, "3": 1})
        self.assertEqual([c["doi"] for c in r["clusters"]], ["10.1/x", "10.1/y"])  # normalised, sorted
        self.assertEqual(r["clusters"][1]["canonicalWorkIds"], ["D", "E", "F"])

    def test_inflation_per_window_and_all(self):
        t = g2.m1_duplicate_doi(*fixture())["coauthored_with_inflation"]
        self.assertEqual((t["W1"]["edge_rows"], t["W1"]["support_rows"], t["W1"]["inflated_rows"], t["W1"]["excess_support_rows"], t["W1"]["max_inflation"]),
                         (2, 5, 1, 1, 1))
        self.assertEqual((t["W2"]["edge_rows"], t["W2"]["support_rows"], t["W2"]["inflated_rows"], t["W2"]["excess_support_rows"], t["W2"]["max_inflation"]),
                         (3, 8, 2, 3, 2))
        self.assertEqual((t["ALL"]["edge_rows"], t["ALL"]["support_rows"], t["ALL"]["inflated_rows"], t["ALL"]["excess_support_rows"], t["ALL"]["max_inflation"]),
                         (5, 13, 3, 4, 2))
        self.assertAlmostEqual(t["ALL"]["inflated_row_share"], 3 / 5)
        self.assertAlmostEqual(t["ALL"]["excess_support_share"], 4 / 13)

    def test_no_duplicates_gives_zero_not_none(self):
        works, coauthor, support = fixture()
        works = works.assign(doi=["a", "b", "c", "d", "e", "f", None, None])
        r = g2.m1_duplicate_doi(works, coauthor, support)
        self.assertEqual((r["duplicate_doi_clusters"], r["works_in_clusters"], r["excess_works"]), (0, 0, 0))
        self.assertEqual((r["coauthored_with_inflation"]["ALL"]["inflated_rows"], r["coauthored_with_inflation"]["ALL"]["excess_support_rows"],
                          r["coauthored_with_inflation"]["ALL"]["max_inflation"]), (0, 0, 0))

    def test_support_row_of_unknown_edge_is_ignored(self):
        works, coauthor, support = fixture()
        support = pd.concat([support, pd.DataFrame(dict(edgeId=["ghost", "ghost"], workId=["A", "B"]))], ignore_index=True)
        self.assertEqual(g2.m1_duplicate_doi(works, coauthor, support)["coauthored_with_inflation"]["ALL"]["excess_support_rows"], 4)

    def test_run_id_from_dir(self):
        self.assertEqual(g2.run_id_from_dir("run=run_v1_640666acad851b6bff49e24cb06fa7b7"), "run:v1:640666acad851b6bff49e24cb06fa7b7")
        self.assertEqual(g2.run_id_from_dir("something-else"), "something-else")


@unittest.skipIf(pd is None or not HAVE_ARROW, "pandas/pyarrow not installed")
class M1CliOnSyntheticRun(unittest.TestCase):
    def make_run(self, root: Path) -> Path:
        run = root / ("run=run_v1_" + "ab" * 16)
        works, coauthor, support = fixture()
        for d, df in (("nodes/works", works), ("edges/coauthor", coauthor), ("edges/coauthor_support", support)):
            (run / d).mkdir(parents=True)
            df.to_parquet(run / d / "part-0.parquet")
        return run

    def args(self, run, out, label="fx"):
        return argparse.Namespace(run_dir=str(run), m1_out=str(out), label=label, no_frozen_check=True, file_index=None)

    def test_writes_new_files_indexes_run_and_never_overwrites(self):
        with tempfile.TemporaryDirectory() as td:
            td = Path(td)
            run = self.make_run(td)
            out = td / "out" / "raw"
            g2.m1_main(self.args(run, out))
            self.assertTrue((out / "g2_m1_results.json").exists())
            self.assertTrue((out / "g2_m1_tables.md").exists())
            idx = (out / "run-file-index.tsv").read_text(encoding="utf-8").splitlines()
            self.assertEqual(idx[0], "path\tsize\tsha256")
            self.assertEqual(len(idx), 1 + 3)
            import json
            res = json.loads((out / "g2_m1_results.json").read_text(encoding="utf-8"))
            self.assertEqual(res["run_id"], "run:v1:" + "ab" * 16)
            self.assertEqual(res["coauthored_with_inflation"]["ALL"]["excess_support_rows"], 4)
            self.assertNotIn("\r", (out / "g2_m1_tables.md").read_text(encoding="utf-8"))
            before = (out / "g2_m1_results.json").read_bytes()
            with self.assertRaises(SystemExit) as cm:
                g2.m1_main(self.args(run, out))
            self.assertIn("REFUSE", str(cm.exception))
            self.assertEqual((out / "g2_m1_results.json").read_bytes(), before)

    def test_missing_run_dir_exits(self):
        with tempfile.TemporaryDirectory() as td:
            with self.assertRaises(SystemExit):
                g2.m1_main(self.args(Path(td) / "nope", Path(td) / "o"))


FROZEN_RUN = g2.DEFAULT_RUN
FROZEN_INDEX = g2.RAW / "g2_graph/spark-v2-run-file-index.tsv"


@unittest.skipIf(pd is None or not HAVE_ARROW or not FROZEN_RUN.exists(), "frozen v2 run directory (.ops/, local-only) not present")
class M1FrozenV2(unittest.TestCase):
    """The v2 run is verified byte-for-byte against the frozen index first, so these are figures of THE v2 inputs."""

    @classmethod
    def setUpClass(cls):
        n, bad = g2.verify_run(FROZEN_RUN, FROZEN_INDEX)
        if bad:
            raise unittest.SkipTest(f"local v2 run differs from the frozen index ({len(bad)} files); figures not asserted")
        cls.r = g2.m1_duplicate_doi(g2.load(FROZEN_RUN, "nodes/works", ["canonicalWorkId", "doi"]),
                                    g2.load(FROZEN_RUN, "edges/coauthor", ["edgeId", "windowKey"]),
                                    g2.load(FROZEN_RUN, "edges/coauthor_support", ["edgeId", "workId"]))

    def test_v2_duplicate_clusters(self):
        self.assertEqual((self.r["duplicate_doi_clusters"], self.r["works_in_clusters"], self.r["excess_works"]), (5, 20, 15))
        self.assertEqual(self.r["cluster_size_histogram"], {"4": 5})
        self.assertIn("10.1109/sc.2016.37", [c["doi"] for c in self.r["clusters"]])

    def test_v2_inflation_table(self):
        t = self.r["coauthored_with_inflation"]
        self.assertEqual((t["ALL"]["edge_rows"], t["ALL"]["inflated_rows"], t["ALL"]["support_rows"], t["ALL"]["excess_support_rows"], t["ALL"]["max_inflation"]),
                         (175807, 1182, 187640, 2364, 2))
        self.assertEqual({k: (v["inflated_rows"], v["excess_support_rows"], v["max_inflation"]) for k, v in t.items() if k != "ALL"},
                         {"2015-2018": (561, 1122, 2), "2015-2023": (591, 1182, 2), "2019-2023": (30, 60, 2)})


if __name__ == "__main__":
    unittest.main()
