"""Self-test of the Phase 16 v2 finalization helpers (scripts/eval_p16v2_final.py, scripts/sums.py).

  python -m unittest discover -s experiments/eval/tests -v
Stdlib only. No AWS, no model call, no JVM.
"""
import json
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "scripts"))

import eval_p16v2_final as f  # noqa: E402
import sums  # noqa: E402

EVAL = HERE.parent


class Redaction(unittest.TestCase):
    def test_account_id_and_user_name_redacted_and_counted(self):
        text, n = f.redact('bucket "scholarchain-dev-vectors-123456789012/idx" at C:\\Users\\Konum\\x and /c/Users/konum/y; count 1234567890123')
        self.assertNotIn("123456789012/", text)
        self.assertIn("<REDACTED:ACCOUNT-ID>", text)
        self.assertNotIn("onum", text)
        self.assertEqual(n, {"account_id_12_digits": 1, "user_name": 2})
        self.assertIn("1234567890123", text)  # 13 digits is not an account id


class ExcerptParsing(unittest.TestCase):
    def test_summary_and_failures(self):
        txt = "\n".join(["# header", "10:[info] Total number of tests run: 5", "11:[info] Suites: completed 2, aborted 0",
                         "12:[info] Tests: succeeded 4, failed 1, canceled 0, ignored 0, pending 0",
                         "13:[info] - a test *** FAILED *** (7 milliseconds)", "20:[error] Failed tests:", "21:[error] \tscholarchain.X.FooSpec",
                         "22:[error] (crossModuleTests / Test / test) sbt.TestsFailedException: Tests unsuccessful",
                         "23:[error] Total time: 4869 s (01:21:09.0), completed Nov 28, 2026, 4:34:22 AM"]) + "\n"
        with tempfile.TemporaryDirectory() as t:
            p = Path(t) / "e.txt"
            p.write_text(txt, encoding="utf-8")
            r = f.parse_excerpt(p)
        self.assertEqual(r["module_runs"], [{"line": 10, "run": 5, "suites": 2, "succeeded": 4, "failed": 1, "canceled": 0}])
        self.assertEqual(r["failed_suites"], ["scholarchain.X.FooSpec"])
        self.assertEqual(len(r["failed_test_lines"]), 1)
        self.assertEqual(r["total_time"]["seconds"], 4869)
        self.assertIn("TestsFailedException", r["sbt_error"][0])


class Sums(unittest.TestCase):
    def test_write_refuses_overwrite_and_check_detects_change(self):
        with tempfile.TemporaryDirectory() as t:
            d = Path(t)
            (d / "a.txt").write_text("a", encoding="utf-8")
            self.assertEqual(sums.main([str(d)]), 0)
            self.assertEqual(sums.main([str(d)]), 2)  # refuses to overwrite
            self.assertEqual(sums.main([str(d), "--check"]), 0)
            (d / "a.txt").write_text("b", encoding="utf-8")
            self.assertEqual(sums.main([str(d), "--check"]), 1)
            (d / "a.txt").write_text("a", encoding="utf-8")
            (d / "new.txt").write_text("x", encoding="utf-8")  # an unlisted file is also a difference
            self.assertEqual(sums.main([str(d), "--check"]), 1)

    def test_index_verification_stops_on_change(self):
        with tempfile.TemporaryDirectory() as t:
            sample = Path(t) / "idx.tsv"
            target = f.REPO / "experiments/eval/g2-v3/raw/v3-run-file-index.tsv"
            sample.write_text("path\tbytes\tsha256\nexperiments/eval/g2-v3/raw/v3-run-file-index.tsv\t%d\t%s\n" % (target.stat().st_size, "0" * 64), encoding="utf-8")
            with self.assertRaises(SystemExit) as cm:
                f.verify_index(sample)
            self.assertIn("EVIDENCE CHANGED", str(cm.exception))


class FrozenOutputs(unittest.TestCase):
    """Checks on the committed derived files (skipped when a directory has not been generated yet)."""

    def need(self, rel):
        p = EVAL / rel
        if not p.exists():
            self.skipTest(f"{rel} not generated")
        return json.load(open(p, encoding="utf-8"))

    def test_g4_label(self):
        j = self.need("g4-final/results/g4_answers_final_label.json")
        self.assertEqual(j["status"], "FINAL (as-is)")
        self.assertIn("SPIKE-BASED", j["label"]["basis"])
        self.assertEqual((j["label"]["benchmark_questions"], j["label"]["benchmark_target"]), (28, 30))
        self.assertTrue(j["label"]["human_ratings"].startswith("NOT PERFORMED"))

    def test_g6_phase16_totals_are_sums_of_the_listed_reviews(self):
        j = self.need("g6-v2/results/g6_phase16_results.json")
        for k in ("critical", "major", "minor", "nit"):
            self.assertEqual(j["review_totals"]["phase_16_all"][k], sum(r[k] for r in j["reviews"]))
        self.assertEqual(j["review_totals"]["phase_16_all"]["review_files"], len(j["reviews"]))
        self.assertEqual(j["repair_iterations"]["v2_open"], ["RL8"])

    def test_g7_pending_placeholder_is_not_a_result(self):
        j = self.need("g7-v2/results/g7_v2_results.json")
        c = j["current_full_sbt_check"]
        self.assertEqual(c["status"], "PENDING")
        self.assertIsNone(c["result"])
        self.assertIsNone(c["tests_run"])

    def test_g5_no_20g_data_point(self):
        j = self.need("g5-v3/results/g5_perf_v3_results.json")
        runs = {r["run"]: r for r in j["n100000_v3_runs"]}
        self.assertEqual(runs["n100000 baseline (8g)"]["er_seconds"], 426)
        self.assertEqual(runs["n100000 HEAP-SENSITIVITY 12g"]["er_seconds"], 744)
        for k in ("n100000 HEAP-SENSITIVITY 20g attempt 1", "n100000 HEAP-SENSITIVITY 20g attempt 2"):
            self.assertIsNone(runs[k]["er_seconds"])
            self.assertTrue(runs[k]["outcome"].startswith("STOPPED BY HUMAN"))


if __name__ == "__main__":
    unittest.main()
