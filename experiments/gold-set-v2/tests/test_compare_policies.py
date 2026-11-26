"""Tests for experiments/gold-set-v2/scripts/compare_er_policies.py on SYNTHETIC labels, keys and decisions only.

  python -m unittest discover -s experiments/gold-set-v2/tests -p "test_compare_policies.py" -v

Every fixture lives in a temporary directory; nothing is ever written to experiments/gold-set-v2/labels/ (human-owned).
No AWS call, no model call, no pipeline run.
"""
import contextlib
import io
import json
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "scripts"))

import compare_er_policies as cmp  # noqa: E402

KEY = [  # pairId, kind, partition
    ("p1", "RESEARCHER", "HOLDOUT"), ("p2", "RESEARCHER", "CALIBRATION"), ("p3", "WORK", "HOLDOUT"),
    ("p4", "WORK", "HOLDOUT"), ("p5", "RESEARCHER", "CALIBRATION"), ("p6", "RESEARCHER", "HOLDOUT"), ("p7", "WORK", "CALIBRATION")]
#            v2 (outcome, path)                  v3 (outcome, path)
DEC = {
    "p1": (("UNRESOLVED", "PROBABILISTIC"), ("ACCEPTED", "EXACT_ID")),
    "p2": (("REJECTED", "EXACT_ID"), ("REJECTED", "EXACT_ID")),
    "p3": (("CONFLICT", "EXACT_ID"), ("ACCEPTED", "EXACT_ID")),
    "p4": (("REJECTED", "EXACT_ID"), ("ACCEPTED", "EXACT_ID")),
    "p5": (("ACCEPTED", "EXACT_ID"), ("REJECTED", "EXACT_ID")),
    "p6": (("ACCEPTED", "EXACT_ID"), ("ACCEPTED", "EXACT_ID")),
    "p7": (("ACCEPTED", "EXACT_ID"), ("ACCEPTED", "EXACT_ID")),
}
LABELS = {"p1": "SAME", "p2": "DIFFERENT", "p3": "SAME", "p4": "DIFFERENT", "p5": "UNSURE", "p6": "SAME"}  # p7 not labelled


def dec_line(pid, outcome, path, policy, run):
    return json.dumps({"schemaVersion": "er-decision-v2", "pairId": pid, "entityKind": "X", "matchPath": path, "score": 0.9,
                       "decision": {"decision": outcome, "reasonCodes": ["r-" + outcome.lower()], "rulesFired": ["rule:x"], "policyVersion": policy,
                                    "provenance": {"runId": run, "policyVersion": policy}}})


def write_fixture(root: Path, labels=LABELS, extra_noise=True):
    key = root / "key.jsonl"
    key.write_text("".join(json.dumps(dict(pairId=p, entityKind=k, partition=part)) + "\n" for p, k, part in KEY), encoding="utf-8")
    d2, d3 = root / "v2.jsonl", root / "v3run" / "er-out" / "decisions.jsonl"
    d3.parent.mkdir(parents=True)
    noise = [dec_line(f"noise{i}", "REJECTED", "EXACT_ID", "er-policy-v2", cmp.V2_RUN_ID) for i in range(3)] if extra_noise else []
    d2.write_text("\n".join(noise + [dec_line(p, *DEC[p][0], "er-policy-v2", cmp.V2_RUN_ID) for p in DEC]) + "\n", encoding="utf-8")
    noise3 = [dec_line(f"noise{i}", "REJECTED", "EXACT_ID", "er-policy-v3", "run:v1:v3fixture") for i in range(3)] if extra_noise else []
    d3.write_text("\n".join(noise3 + [dec_line(p, *DEC[p][1], "er-policy-v3", "run:v1:v3fixture") for p in DEC]) + "\n", encoding="utf-8")
    ld = root / "labels"
    if labels is not None:
        ld.mkdir()
        rows = ["pairId,label,labeler,note"] + [f"{p},{labels.get(p, '')},ab," for p, _, _ in KEY]
        (ld / "sheet.labeled.csv").write_text("\n".join(rows) + "\n", encoding="utf-8-sig")
    return key, d2, root / "v3run", ld


def run_main(argv):
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        rc = cmp.main(argv)
    return rc, out.getvalue(), err.getvalue()


def argv_for(root, key, d2, v3, ld, *more):
    return ["--v3-run-dir", str(v3), "--v2-decisions", str(d2), "--labels-dir", str(ld), "--key", str(key),
            "--out", str(root / "out"), "--skip-v2-sha", *more]


class NoLabels(unittest.TestCase):
    def test_absent_labels_dir_exits_cleanly_and_computes_nothing(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            key, d2, v3, ld = write_fixture(root, labels=None)
            rc, out, err = run_main(argv_for(root, key, d2, v3, ld))
            self.assertEqual(rc, 0)
            self.assertIn("labels not present", out)
            self.assertFalse((root / "out").exists())

    def test_empty_labels_dir_and_unrelated_files(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            key, d2, v3, ld = write_fixture(root, labels=None)
            ld.mkdir()
            (ld / "README.md").write_text("x", encoding="utf-8")
            (ld / ".gitkeep").write_text("", encoding="utf-8")
            rc, out, _ = run_main(argv_for(root, key, d2, v3, ld))
            self.assertEqual((rc, "labels not present" in out, (root / "out").exists()), (0, True, False))

    def test_sheet_with_every_label_blank_counts_as_not_present(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            key, d2, v3, ld = write_fixture(root, labels={})
            rc, out, _ = run_main(argv_for(root, key, d2, v3, ld))
            self.assertEqual((rc, "labels not present" in out, (root / "out").exists()), (0, True, False))

    def test_does_not_even_need_decision_files_when_labels_absent(self):
        with tempfile.TemporaryDirectory() as td:
            rc, out, _ = run_main(["--v3-run-dir", td + "/nope", "--labels-dir", td + "/nolabels"])
            self.assertEqual((rc, "labels not present" in out), (0, True))


class Computation(unittest.TestCase):
    def setUp(self):
        self._td = tempfile.TemporaryDirectory()
        self.root = Path(self._td.name)
        self.key, self.d2, self.v3, self.ld = write_fixture(self.root)

    def tearDown(self):
        self._td.cleanup()

    def result(self, *more):
        rc, out, err = run_main(argv_for(self.root, self.key, self.d2, self.v3, self.ld, "--allow-partial", *more))
        self.assertEqual(rc, 0, err)
        return json.loads((self.root / "out" / "gold_v2_vs_v3.json").read_text(encoding="utf-8"))

    def test_partial_labels_refused_without_flag(self):
        rc, _, err = run_main(argv_for(self.root, self.key, self.d2, self.v3, self.ld))
        self.assertEqual(rc, 3)
        self.assertIn("blank label", err)
        self.assertFalse((self.root / "out").exists())

    def test_per_policy_metrics(self):
        r = self.result()
        self.assertEqual(r["labelled_pairs"], 6)
        self.assertEqual(r["label_counts"], {"MATCH": 3, "NON_MATCH": 2, "AMBIGUOUS": 1})
        a2, a3 = r["v2"]["ALL"], r["v3"]["ALL"]
        self.assertEqual((a2["tp"], a2["fp"], a2["tn"], a2["fn"], a2["ambiguous"]), (1, 0, 2, 0, 1))
        self.assertEqual((a3["tp"], a3["fp"], a3["tn"], a3["fn"], a3["ambiguous"]), (3, 1, 1, 0, 1))
        self.assertAlmostEqual(a2["precision"], 1.0)
        self.assertAlmostEqual(a2["recall"], 1 / 3)
        self.assertAlmostEqual(a3["precision"], 3 / 4)
        self.assertAlmostEqual(a3["recall"], 1.0)
        self.assertAlmostEqual(a3["f1"], 2 * 0.75 * 1.0 / 1.75)
        self.assertAlmostEqual(a2["unresolved_rate"], 1 / 5)   # p1 of 5 MATCH/NON_MATCH pairs
        self.assertAlmostEqual(a2["conflict_rate"], 1 / 5)     # p3
        self.assertAlmostEqual(a3["unresolved_rate"], 0.0)

    def test_confusion_table(self):
        c = self.result()["v2"]["ALL"]["confusion"]
        self.assertEqual(c["MATCH"], {"ACCEPTED": 1, "REJECTED": 0, "UNRESOLVED": 1, "CONFLICT": 1, "ABSENT": 0})
        self.assertEqual(c["NON_MATCH"], {"ACCEPTED": 0, "REJECTED": 2, "UNRESOLVED": 0, "CONFLICT": 0, "ABSENT": 0})
        self.assertEqual(c["AMBIGUOUS"]["ACCEPTED"], 1)

    def test_slices_by_path_kind_and_partition(self):
        r = self.result()
        self.assertEqual(r["v2"]["path=PROBABILISTIC"]["n"], 1)           # p1 only, by v2's own path
        self.assertEqual(r["v3"]["path=EXACT_ID"]["n"], 6)               # v3 sends p1 to EXACT_ID
        self.assertEqual(r["v3"]["kind=WORK"]["n"], 2)
        self.assertEqual(r["v3"]["partition=HOLDOUT"]["n"], 4)           # p1 p3 p4 p6 (p7 unlabelled)
        self.assertEqual(r["v3"]["kind=WORK|path=EXACT_ID"]["fp"], 1)    # p4

    def test_changed_pairs_and_effects(self):
        ch = {c["pairId"]: c for c in self.result()["changed"]}
        self.assertEqual(sorted(ch), ["p1", "p3", "p4", "p5"])           # p2 and p6 unchanged; p7 unlabelled so not listed
        self.assertEqual(ch["p1"]["effect"], "improved")                  # abstain -> right
        self.assertEqual(ch["p3"]["effect"], "improved")
        self.assertEqual(ch["p4"]["effect"], "regressed")                 # right -> wrong
        self.assertEqual(ch["p5"]["effect"], "neutral (gold AMBIGUOUS)")
        self.assertEqual((ch["p1"]["v2_path"], ch["p1"]["v3_path"]), ("PROBABILISTIC", "EXACT_ID"))
        self.assertEqual(ch["p3"]["v3_reasons"], ["r-accepted"])
        r = self.result_summary = json.loads((self.root / "out" / "gold_v2_vs_v3.json").read_text(encoding="utf-8"))["changed_summary"]
        self.assertEqual((r["improved"], r["regressed"], r["total"]), (2, 1, 4))

    def test_outputs_metadata_and_checksums(self):
        r = self.result()
        self.assertEqual(r["meta"]["blank_labels"], 1)
        self.assertTrue(r["meta"]["partial"])
        self.assertEqual(r["meta"]["v3"]["policyVersion"], "er-policy-v3")
        self.assertEqual(r["meta"]["v2"]["runId"], cmp.V2_RUN_ID)
        self.assertIn("sheet.labeled.csv", r["meta"]["label_files"])
        sums = (self.root / "out" / "SHA256SUMS").read_text(encoding="utf-8").splitlines()
        self.assertEqual(len(sums), 2)
        self.assertTrue((self.root / "out" / "gold_v2_vs_v3.md").read_text(encoding="utf-8").startswith("# GOLD-SET-V2"))

    def test_missing_decision_counts_as_absent_not_dropped(self):
        lines = self.v3.joinpath("er-out", "decisions.jsonl").read_text(encoding="utf-8").splitlines()
        self.v3.joinpath("er-out", "decisions.jsonl").write_text("\n".join(x for x in lines if '"p3"' not in x) + "\n", encoding="utf-8")
        r = self.result()
        self.assertEqual(r["v3"]["ALL"]["absent"], 1)
        self.assertEqual(r["v3"]["ALL"]["confusion"]["MATCH"]["ABSENT"], 1)
        self.assertEqual(r["meta"]["pairs_missing_from_v3"], ["p3"])
        self.assertEqual(r["v3"]["ALL"]["match"], 3)                      # still counted in recall's denominator

    def test_refuses_to_overwrite_existing_output(self):
        (self.root / "out").mkdir()
        rc, _, err = run_main(argv_for(self.root, self.key, self.d2, self.v3, self.ld, "--allow-partial"))
        self.assertEqual(rc, 4)
        self.assertIn("already exists", err)
        self.assertEqual(list((self.root / "out").iterdir()), [])

    def test_refuses_wrong_policy_version_in_v3_file(self):
        p = self.v3 / "er-out" / "decisions.jsonl"
        p.write_text(p.read_text(encoding="utf-8").replace("er-policy-v3", "er-policy-v2"), encoding="utf-8")
        rc, _, err = run_main(argv_for(self.root, self.key, self.d2, self.v3, self.ld, "--allow-partial"))
        self.assertEqual(rc, 8)
        self.assertIn("er-policy-v3", err)

    def test_refuses_wrong_v2_run(self):
        self.d2.write_text(self.d2.read_text(encoding="utf-8").replace(cmp.V2_RUN_ID, "run:v1:other"), encoding="utf-8")
        rc, _, _ = run_main(argv_for(self.root, self.key, self.d2, self.v3, self.ld, "--allow-partial"))
        self.assertEqual(rc, 7)

    def test_v3_path_may_be_the_file_or_er_out_dir(self):
        f = self.v3 / "er-out" / "decisions.jsonl"
        self.assertEqual(cmp.resolve_v3_file(f), f)
        self.assertEqual(cmp.resolve_v3_file(f.parent), f)
        self.assertEqual(cmp.resolve_v3_file(self.v3), f)


class LabelParsing(unittest.TestCase):
    def test_bad_label_value_is_an_error(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            key, d2, v3, ld = write_fixture(root, labels={"p1": "MAYBE"})
            rc, _, err = run_main(argv_for(root, key, d2, v3, ld, "--allow-partial"))
            self.assertEqual(rc, 2)
            self.assertIn("MAYBE", err)

    def test_conflicting_duplicate_labels_across_files_are_an_error(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            key, d2, v3, ld = write_fixture(root)
            (ld / "second.jsonl").write_text(json.dumps({"pairId": "p1", "label": "DIFFERENT"}) + "\n", encoding="utf-8")
            rc, _, err = run_main(argv_for(root, key, d2, v3, ld, "--allow-partial"))
            self.assertEqual(rc, 2)
            self.assertIn("p1", err)

    def test_jsonl_labels_and_mapped_names_accepted(self):
        with tempfile.TemporaryDirectory() as td:
            ld = Path(td)
            (ld / "a.jsonl").write_text(json.dumps({"pairId": "x", "label": "match"}) + "\n" + json.dumps({"pairId": "y", "label": "Unsure"}) + "\n", encoding="utf-8")
            labels, blank, _ = cmp.load_labels(cmp.find_label_files(ld))
            self.assertEqual(labels, {"x": "MATCH", "y": "AMBIGUOUS"})
            self.assertEqual(blank, [])

    def test_label_for_pair_not_in_key_is_an_error(self):
        with self.assertRaises(cmp.LabelsError):
            cmp.compare({"zzz": "MATCH"}, {}, {}, {})

    def test_never_reads_the_real_labels_directory_in_tests(self):
        self.assertNotIn("tests", str(cmp.DEFAULT_LABELS))
        self.assertEqual(cmp.DEFAULT_LABELS.name, "labels")


if __name__ == "__main__":
    unittest.main()
