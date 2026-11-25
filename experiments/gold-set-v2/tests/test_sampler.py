"""Self-test of the GOLD-SET-V2 sampler on small fixtures. Run:
    python experiments/gold-set-v2/tests/test_sampler.py
"""
import csv
import hashlib
import importlib.util
import json
import os
import random
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("build_sheet", os.path.join(os.path.dirname(HERE), "scripts", "build_sheet.py"))
bs = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bs)


def rec(pid, kind="R", path="EXACT_ID", outcome="ACCEPTED", score=0.6, lid=None, rid=None, bkey="k", lsrc="dblp", rsrc="openalex"):
    return {"pairId": pid, "kind": kind, "path": path, "outcome": outcome, "score": score, "lsrc": lsrc, "rsrc": rsrc,
            "lid": lid or "L" + pid, "rid": rid or "R" + pid, "bkey": bkey, "lwork": "w" + pid, "rwork": "x" + pid,
            "cand0": "c" + pid, "candidateIds": ["c" + pid], "decisionId": "sha256:" + pid, "reasonCodes": []}


def stratum(sid="T-1", kind="R", path="EXACT_ID", outcome="ACCEPTED", lo=.5, hi=.7, alloc=3, census=False, sources=None):
    return bs.S(sid, kind, path, outcome, lo, hi, alloc, census, sources)


class Spec(unittest.TestCase):
    def test_allocation_totals(self):
        self.assertEqual(sum(s["alloc"] for s in bs.STRATA), 220)
        self.assertEqual(sum(s["alloc"] for s in bs.STRATA if s["kind"] == "R"), 160)
        self.assertEqual(sum(s["alloc"] for s in bs.STRATA if s["kind"] == "W"), 60)
        self.assertEqual(len(bs.STRATA), 31)
        self.assertEqual(len({s["id"] for s in bs.STRATA}), 31)

    def test_strata_are_disjoint_on_a_score_grid(self):
        grid = [i / 1000.0 for i in range(0, 1001)]
        for kind in "RW":
            for path in ("EXACT_ID", "DETERMINISTIC_BIBLIOGRAPHIC", "PROBABILISTIC"):
                for outcome in ("ACCEPTED", "REJECTED", "UNRESOLVED", "CONFLICT"):
                    for sc in grid:
                        r = rec("x", kind, path, outcome, sc, lsrc="crossref", rsrc="dblp")
                        self.assertLessEqual(sum(bs.in_stratum(s, r) for s in bs.STRATA), 1)

    def test_band_edges_half_open(self):
        s = stratum(lo=.2, hi=.5)
        self.assertFalse(bs.band_ok(s, 0.19999999))
        self.assertTrue(bs.band_ok(s, 0.2))
        self.assertTrue(bs.band_ok(s, 0.49999999))
        self.assertFalse(bs.band_ok(s, 0.5))
        top = stratum(lo=.95, hi=None)
        self.assertTrue(bs.band_ok(top, 1.0))
        self.assertFalse(bs.band_ok(top, 0.9499999))
        self.assertTrue(bs.band_ok(stratum(lo=None, hi=None), 0.0))

    def test_work_special_bands(self):
        by = {s["id"]: s for s in bs.STRATA}
        self.assertTrue(bs.band_ok(by["W-E-A-1"], .79) and not bs.band_ok(by["W-E-A-1"], .8))
        self.assertTrue(bs.band_ok(by["W-E-A-2"], .8) and not bs.band_ok(by["W-E-A-2"], .9))

    def test_source_pair_strata(self):
        by = {s["id"]: s for s in bs.STRATA}
        r = rec("a", "W", "EXACT_ID", "ACCEPTED", .97, lsrc="openalex", rsrc="crossref")
        self.assertTrue(bs.in_stratum(by["W-E-A-4c"], r))
        self.assertFalse(bs.in_stratum(by["W-E-A-4a"], r))
        self.assertFalse(bs.in_stratum(by["W-E-A-4b"], r))


class Selection(unittest.TestCase):
    def test_hash_order_and_allocation(self):
        recs = [rec("p%03d" % i, bkey="b%d" % i) for i in range(40)]
        out = bs.select(recs, [stratum(alloc=5)])["T-1"]
        want = sorted((r["pairId"] for r in recs), key=lambda p: (bs.rank_hash(p), p))[:5]
        self.assertEqual([r["pairId"] for r in out["drawn"]], want)

    def test_input_order_and_rerun_independent(self):
        recs = [rec("p%03d" % i, bkey="b%d" % i) for i in range(60)]
        a = bs.select(list(recs), [stratum(alloc=7)])["T-1"]["drawn"]
        sh = list(recs)
        random.Random(1).shuffle(sh)
        b = bs.select(sh, [stratum(alloc=7)])["T-1"]["drawn"]
        self.assertEqual([r["pairId"] for r in a], [r["pairId"] for r in b])

    def test_short_census_not_padded(self):
        recs = [rec("p%d" % i, bkey="b%d" % i) for i in range(3)]
        out = bs.select(recs, [stratum(alloc=10, census=True)])["T-1"]
        self.assertEqual((out["population"], len(out["drawn"])), (3, 3))

    def test_split_even_holdout_odd_calibration_remainder_holdout(self):
        recs = [rec("p%d" % i, bkey="b%d" % i) for i in range(20)]
        d = bs.select(recs, [stratum(alloc=5)])["T-1"]["drawn"]
        self.assertEqual([r["_partition"] for r in d], ["HOLDOUT", "CALIBRATION", "HOLDOUT", "CALIBRATION", "HOLDOUT"])
        self.assertEqual(sum(r["_partition"] == "HOLDOUT" for r in d), 3)

    def test_researcher_diversity_large_stratum(self):
        # population >= 100: no repeated mention ID, at most 2 per blockingKey
        recs = [rec("p%03d" % i, lid="m%d" % (i % 7), rid="n%d" % i, bkey="b%d" % (i % 3)) for i in range(150)]
        d = bs.select(recs, [stratum(alloc=20)])["T-1"]
        self.assertTrue(d["diversity_applied"])
        ments = [m for r in d["drawn"] for m in (r["lid"], r["rid"])]
        self.assertEqual(len(ments), len(set(ments)))
        for k in ("b0", "b1", "b2"):
            self.assertLessEqual(sum(r["bkey"] == k for r in d["drawn"]), 2)
        self.assertEqual(len(d["drawn"]), 6)  # 3 blocking keys x 2, short of allocation, no backfill

    def test_researcher_small_stratum_exempt(self):
        recs = [rec("p%02d" % i, lid="same", rid="n%d" % i, bkey="b") for i in range(20)]
        d = bs.select(recs, [stratum(alloc=5)])["T-1"]
        self.assertFalse(d["diversity_applied"])
        self.assertEqual(len(d["drawn"]), 5)

    def test_smallest_population_first_and_cross_stratum_mentions(self):
        small = [rec("s%d" % i, outcome="REJECTED", lid="shared%d" % i, rid="sr%d" % i, bkey="bs%d" % i) for i in range(4)]
        big = [rec("g%03d" % i, lid="shared%d" % (i % 4), rid="gr%d" % i, bkey="bg%d" % i) for i in range(200)]
        st = [stratum("BIG", alloc=30), stratum("SMALL", outcome="REJECTED", alloc=4, census=True)]
        out = bs.select(small + big, st)
        self.assertEqual(out["SMALL"]["processing_rank"], 1)
        self.assertEqual(out["BIG"]["processing_rank"], 2)
        used = {m for r in out["SMALL"]["drawn"] for m in (r["lid"], r["rid"])}
        self.assertFalse(used & {m for r in out["BIG"]["drawn"] for m in (r["lid"], r["rid"])})

    def test_work_doi_cap_one_and_two_in_conflict(self):
        w = [rec("w%02d" % i, "W", bkey="doi%d" % (i % 4)) for i in range(40)]
        out = bs.select(w, [stratum("W-X", "W", lo=None, hi=None, alloc=20)])["W-X"]["drawn"]
        self.assertEqual(len(out), 4)
        c = [rec("c%02d" % i, "W", outcome="CONFLICT", bkey="doi%d" % (i % 4)) for i in range(40)]
        out = bs.select(c, [stratum("W-E-C", "W", outcome="CONFLICT", lo=None, hi=None, alloc=20)])["W-E-C"]["drawn"]
        self.assertEqual(len(out), 8)


class Exclusions(unittest.TestCase):
    def test_all_three_exclusions(self):
        recs = [rec("keep"), rec("bigkey"), rec("notitle"), rec("v1"), rec("wk", "W")]
        cmap = {"ckeep": ("MENTION_MENTION", "ok"), "cbigkey": ("MENTION_MENTION", "big"), "cnotitle": ("MENTION_MENTION", "ok2"),
                "cv1": ("MENTION_MENTION", "ok3"), "cwk": ("WORK_WORK", "big")}
        counts = {("MENTION_MENTION", "ok"): 1, ("MENTION_MENTION", "big"): 3, ("MENTION_MENTION", "ok2"): 1,
                  ("MENTION_MENTION", "ok3"): 1, ("WORK_WORK", "big"): 99}
        empty = {"wkeep": False, "xkeep": False, "wbigkey": False, "xbigkey": False, "wnotitle": True, "xnotitle": False,
                 "wv1": False, "xv1": False, "wwk": False, "xwk": False}
        el, ex, big = bs.apply_exclusions(recs, cmap, counts, empty, {"v1"}, key_limit=3)
        self.assertEqual(sorted(r["pairId"] for r in el), ["keep", "wk"])  # WORK pair in a big DOI group is kept
        self.assertEqual(ex["researcher_blocking_key_ge_3"], 1)
        self.assertEqual(ex["empty_title"], 1)
        self.assertEqual(ex["in_gold_set_v1_queue"], 1)
        self.assertEqual(big, 1)


class EndToEnd(unittest.TestCase):
    def _fixture(self, root):
        def w(p, lines):
            os.makedirs(os.path.dirname(p), exist_ok=True)
            with open(p, "w", encoding="utf-8") as fh:
                fh.write("\n".join(json.dumps(x) for x in lines) + "\n")
        works, decs, cands = [], [], []
        for i in range(12):
            for side, src in (("a", "dblp"), ("b", "openalex")):
                wid = "%s:w%d%s" % (src, i, side)
                works.append({"workId": wid, "source": src, "sourceRecordId": "w%d%s" % (i, side), "recordType": "article",
                              "title": "Title %d" % i, "year": 2020, "venueName": "V", "doi": None, "arxivId": None, "eeLinks": [],
                              "authors": [{"mentionId": "m%d%s" % (i, side), "position": 1, "rawName": "Ana Perez", "normalizedName": "ana perez",
                                           "sourceAuthorId": None, "orcid": "0000-0001-0000-000%d" % (i % 10) if side == "a" else None,
                                           "affiliationNames": ["Uni"], "provenance": {"sourceDataset": src, "snapshot": "s", "sourceRecordId": "w%d%s" % (i, side)}},
                                          {"mentionId": "c%d%s" % (i, side), "position": 2, "rawName": "Bo Li", "normalizedName": "bo li",
                                           "provenance": {"sourceDataset": src, "snapshot": "s", "sourceRecordId": "w%d%s" % (i, side)}}],
                              "provenance": {"sourceDataset": src, "snapshot": "s"}})
            pid = "erp:v1:%02d" % i
            cands.append({"candidateId": "mc:%d" % i, "candidateType": "MENTION_MENTION", "blockingKey": "k%d" % (i % 6)})
            decs.append({"pairId": pid, "entityKind": "RESEARCHER", "matchPath": "EXACT_ID", "candidateIds": ["mc:%d" % i],
                         "pair": {"leftId": "m%da" % i, "rightId": "m%db" % i},
                         "left": {"workId": "dblp:w%da" % i, "sourceDataset": "dblp"}, "right": {"workId": "openalex:w%db" % i, "sourceDataset": "openalex"},
                         "score": 0.55 + 0.01 * i, "decision": {"decision": "ACCEPTED", "reasonCodes": ["rc"], "provenance": {"contentHash": "sha256:%02d" % i}}})
        w(os.path.join(root, "er-in", "works", "x", "part-r-0"), works)
        w(os.path.join(root, "er-in", "candidates", "part-r-0"), cands)
        w(os.path.join(root, "er-in", "profiles", "p", "part-r-0"),
          [{"profileKey": "orcid-record:0000-0001-0000-0001", "namespace": "orcid", "sourceAuthorId": "0000-0001-0000-0001", "displayName": "Ana Perez"}])
        w(os.path.join(root, "queue", "er-review-queue-v2.jsonl"), [{"queueItemId": "erp:v1:03"}])
        w(os.path.join(root, "dec.jsonl"), decs)
        return os.path.join(root, "dec.jsonl")

    def test_run_twice_identical_and_blind(self):
        st = [stratum("E-1", alloc=4, lo=.5, hi=.7)]
        outs = []
        with tempfile.TemporaryDirectory() as td:
            dec = self._fixture(td)
            for name in ("o1", "o2"):
                bs.run(dec, os.path.join(td, "er-in"), os.path.join(td, "queue"), os.path.join(td, name), strata=st,
                       expect_sha=None, expect_bytes=None, key_limit=1000, sums=False, log=lambda *_: None)
                outs.append({f: open(os.path.join(td, name, f), "rb").read() for f in os.listdir(os.path.join(td, name))})
            self.assertEqual(outs[0], outs[1])
            with open(os.path.join(td, "o1", "GOLD-SET-V2-sheet.csv"), encoding="utf-8-sig", newline="") as fh:
                rows = list(csv.DictReader(fh))
            self.assertEqual(len(rows), 4)
            self.assertNotIn("erp:v1:03", [r["pairId"] for r in rows])  # v1 queue excluded
            for c in rows[0]:
                for bad in bs.FORBIDDEN_COLUMN_WORDS:
                    self.assertNotIn(bad, c.lower())
            self.assertTrue(all(r["label"] == "" for r in rows))
            self.assertIn("[[Ana Perez]]", rows[0]["L_authors"])
            self.assertEqual(rows[0]["shared_coauthor_count"], "1")  # "Bo Li" shared, the mentions themselves excluded
            key = [json.loads(x) for x in open(os.path.join(td, "o1", "GOLD-SET-V2-key.jsonl"), encoding="utf-8")]
            self.assertEqual(sorted(k["pairId"] for k in key), sorted(r["pairId"] for r in rows))
            self.assertEqual(sorted(k["partition"] for k in key), ["CALIBRATION", "CALIBRATION", "HOLDOUT", "HOLDOUT"])

    def test_sha_mismatch_refused(self):
        with tempfile.TemporaryDirectory() as td:
            dec = self._fixture(td)
            with self.assertRaises(SystemExit):
                bs.read_decisions(dec, "0" * 64)
            _r, _s, sha, _n = bs.read_decisions(dec, None)
            self.assertEqual(sha, hashlib.sha256(open(dec, "rb").read()).hexdigest())


if __name__ == "__main__":
    unittest.main(verbosity=2)
