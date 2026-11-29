#!/usr/bin/env python3
"""FIXTURE self-test of experiments/E/tools/build_relevance_labels.py on a tiny synthetic graph written with pyarrow.
No real data, no AWS, no model call. Run: python -m unittest discover -s experiments/E/tests -v
"""
import hashlib
import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools"))
import build_relevance_labels as B  # noqa: E402

try:
    import pyarrow as pa
    import pyarrow.parquet as pq
except ImportError:  # pragma: no cover
    pa = None

RUN = "run:v1:fixture"
W = {"startYear": 2015, "endYear": 2023}


def sh(text):
    return "sha256:" + hashlib.sha256(text.encode("utf-8")).hexdigest()


def fixture_tables(reverse=False):
    res = [{"researcherId": f"R{i}", "displayName": n} for i, n in enumerate(
        ["Alice Aa", "Bob Bb", "Cara Cc", "Dan Dd", "Eve Ee", "Finn Ff", "Gus Gg", "Hana Hh", "Ivy Ii", "Jon Jj", "Kim Kk 0001", "Kim Kk 0002", "Zed Zz"], 1)]
    # R11 and R12 share a stripped name (not unique); R13 has no profile; R11 (Kim Kk 0001) has no profile either
    summ = []
    def add(doc, ent, win, text):
        summ.append({"summaryId": f"chk:v1:{len(summ):04d}", "documentType": doc, "entityId": ent, "windowKey": win, "text": text,
                     "textHash": sh(text), "runId": RUN})
    for i in range(1, 11):
        add("researcher-profile", f"R{i}", "2015-2023", f"Researcher profile. Name: source_name=\"{res[i-1]['displayName']}\".")
    add("researcher-profile", "R1", "2015-2018", "Researcher profile. Name: source_name=\"Alice Aa\" early.")
    add("topic", "T1", None, "Topic Graph mining")
    add("topic", "T2", None, "Topic Databases")
    add("community", "C1", "2015-2023", "Community C1 members: source_name=\"Bob Bb\" (R2).")
    add("community", "C2", "2015-2023", "Community C2 members: nobody named")
    ws = [{"canonicalWorkId": f"W{i}", "year": 2016 + i} for i in range(1, 6)]
    ws.append({"canonicalWorkId": "W9", "year": 2010})   # outside the 2015-2023 window
    authored = [("R1", "W1"), ("R1", "W2"), ("R2", "W1"), ("R2", "W2"), ("R3", "W3"), ("R3", "W4"), ("R4", "W3"), ("R4", "W4"), ("R5", "W5"),
                ("R5", "W9"), ("R6", "W9"), ("R6", "W5")]
    has_topic = [("W1", "T1"), ("W2", "T1"), ("W3", "T1"), ("W4", "T1"), ("W5", "T2"), ("W9", "T2")]
    pub = [("W1", "V1"), ("W2", "V1"), ("W3", "V1"), ("W4", "V1"), ("W5", "V2")]
    def co(a, b, n, w=W):
        return {"edgeId": f"e:{a}:{b}:{w['startYear']}", "researcherA": a, "researcherB": b, "window": w, "jointPublicationCount": n}
    coauth = [co("R1", "R2", 1), co("R1", "R3", 2), co("R1", "R4", 5), co("R1", "R13", 1), co("R5", "R6", 1, {"startYear": 2015, "endYear": 2018})]
    metrics = [{"researcherId": "R1", "window": W, "communityId": "C1"}, {"researcherId": "R2", "window": W, "communityId": "C1"},
               {"researcherId": "R3", "window": W, "communityId": "C2"}, {"researcherId": "R4", "window": W, "communityId": None}]
    T = {"semantic/summaries": summ, "nodes/researchers": res, "nodes/topics": [{"topicId": "T1", "name": "Graph mining"}, {"topicId": "T2", "name": "Databases"}],
         "nodes/venues": [{"venueId": "V1", "name": "VLDB"}, {"venueId": "V2", "name": "Other"}], "nodes/works": ws,
         "edges/authored": [{"fromId": a, "toId": b} for a, b in authored], "edges/has_topic": [{"fromId": a, "toId": b} for a, b in has_topic],
         "edges/published_in": [{"fromId": a, "toId": b} for a, b in pub], "edges/coauthor": coauth, "metrics/researcher": metrics}
    if reverse:
        T = {k: list(reversed(v)) for k, v in T.items()}
    return T


def write_graph(root: Path, T: dict):
    for t, rows in T.items():
        d = root / t
        d.mkdir(parents=True)
        pq.write_table(pa.Table.from_pylist(rows), d / "part-00000.snappy.parquet")


PLAN = {"researcher_name": ("NAME", "R-NAME-1", 10), "researcher_coauthors": ("COAU", "R-COAUTH-1", 5), "topic_lookup": ("TLKP", "R-TOPIC-LOOKUP-1", 5),
        "topic_researchers": ("TRES", "R-TOPIC-RES-1", 5), "venue_researchers": ("VRES", "R-VENUE-RES-1", 5),
        "community_of_researcher": ("COMM", "R-COMMUNITY-1", 5), "path_endpoints": ("PATH", "R-PATH-1", 5)}


@unittest.skipIf(pa is None, "pyarrow not installed")
class Labels(unittest.TestCase):
    def setUp(self):
        self.t = tempfile.TemporaryDirectory()
        self.d = Path(self.t.name)

    def tearDown(self):
        self.t.cleanup()

    def build(self, name, reverse=False):
        g = self.d / f"graph-{name}"
        write_graph(g, fixture_tables(reverse))
        T, dig = B.load_graph(g)
        built = B.build(T, RUN, PLAN, [])
        out = self.d / f"labels-{name}"
        B.write_set(out, "graph", RUN, dig, *built)
        return out, built

    def files(self, out):
        return {p.name: p.read_bytes() for p in sorted(out.iterdir())}

    def test_same_input_byte_identical_and_input_order_independent(self):
        a, _ = self.build("a")
        b, _ = self.build("b")
        c, _ = self.build("c", reverse=True)
        fa = self.files(a)
        self.assertEqual(fa, self.files(b))
        self.assertEqual(fa["queries.jsonl"], self.files(c)["queries.jsonl"])
        self.assertEqual(fa["qrels.jsonl"], self.files(c)["qrels.jsonl"])
        self.assertEqual(fa["key-index.jsonl"], self.files(c)["key-index.jsonl"])
        self.assertNotIn(b"\r", b"".join(fa.values()))

    def test_refuses_to_overwrite(self):
        out, built = self.build("a")
        T, dig = B.load_graph(self.d / "graph-a")
        with self.assertRaises(B.InputError):
            B.write_set(out, "graph", RUN, dig, *B.build(T, RUN, PLAN, []))
        before = self.files(out)
        self.assertEqual(B.main(["--graph-run-dir", str(self.d / "graph-a"), "--out", str(out), "--demo-file", str(self.d / "none.json")]), 2)
        self.assertEqual(before, self.files(out))

    def test_cli_builds_into_new_dir(self):
        g = self.d / "g"
        write_graph(g, fixture_tables())
        # the CLI uses DEFAULT_PLAN; the tiny graph cannot fill it, so the counts are whatever exists (shortfalls are reported)
        self.assertEqual(B.main(["--graph-run-dir", str(g), "--out", str(self.d / "cli"), "--demo-file", str(self.d / "none.json")]), 0)
        m = json.loads((self.d / "cli/manifest.json").read_text(encoding="utf-8"))
        self.assertGreater(m["queries"]["per_type"]["venue_researchers"]["shortfall"], 0)

    def q(self, built, qtype):
        _, queries, qrels, *_ = built
        pairs = [(q, r) for q, r in zip(queries, qrels) if q["type"] == qtype]
        return pairs

    def grades(self, built, qtype, anchor):
        _, _, _, kidx, *_ = built
        ent = {k["key"]: (k["entity_id"], k["window_key"]) for k in kidx}
        for q, r in self.q(built, qtype):
            if anchor in [a["id"] for a in q["anchors"]]:
                return {ent[i["key"]]: i["grade"] for i in r["relevant"]}, q, r
        self.fail(f"no {qtype} query for {anchor}")

    def test_coauthor_derivation_hand_checked(self):
        _, built = self.build("a")
        g, q, r = self.grades(built, "researcher_coauthors", "R1")
        # R2 1 joint pub, R3 2, R4 5 (grade capped at 3); R13 has no profile vector; coauthors of other windows are not used
        self.assertEqual(g, {("R2", "2015-2023"): 1, ("R3", "2015-2023"): 2, ("R4", "2015-2023"): 3})
        self.assertEqual(q["target_index"], "researcher-profile-v1")
        self.assertEqual(q["filters"], {"windowKey": "2015-2023"})
        self.assertEqual(q["text"], "Who has Alice Aa co-authored papers with between 2015 and 2023?")
        self.assertEqual(r["label_class"], "structural")
        self.assertEqual(r["run_id"], RUN)
        self.assertEqual(r["rule_id"], "R-COAUTH-1")
        self.assertTrue(all("edgeIds" in i["derivation"] for i in r["relevant"]))
        self.assertEqual(len(self.q(built, "researcher_coauthors")), 1)

    def test_name_query_stripped_suffix_and_unique_names_only(self):
        _, built = self.build("a")
        names = {q["text"] for q, _ in self.q(built, "researcher_name")}
        self.assertTrue(all("Kim" not in n for n in names))          # non-unique stripped name is never used
        g, q, _ = self.grades(built, "researcher_name", "R1")
        self.assertEqual(g, {("R1", "2015-2023"): 3, ("R1", "2015-2018"): 3})
        self.assertEqual(q["leakage_probe"]["anchors"][0]["relevant_items_whose_text_contains_it"], 2)

    def test_topic_venue_derivations_use_only_window_works_and_two_work_minimum(self):
        _, built = self.build("a")
        g, _, _ = self.grades(built, "topic_researchers", "T1")
        self.assertEqual(g, {("R1", "2015-2023"): 2, ("R2", "2015-2023"): 2, ("R3", "2015-2023"): 2, ("R4", "2015-2023"): 2})
        self.assertEqual(len(self.q(built, "topic_researchers")), 1)   # T2: R5/R6 have only 1 work in the window (W9 is 2010)
        g, _, _ = self.grades(built, "venue_researchers", "V1")
        self.assertEqual(set(g), set(("R%d" % i, "2015-2023") for i in range(1, 5)))
        pairs = self.q(built, "topic_lookup")
        self.assertEqual(sorted(q["anchors"][0]["id"] for q, _ in pairs), ["T1", "T2"])

    def test_community_selection_filter_and_path_rule(self):
        _, built = self.build("a")
        who = sorted(q["anchors"][0]["id"] for q, _ in self.q(built, "community_of_researcher"))
        # R2's name is in the C1 summary text -> filtered; R1 is in C1 but not named -> kept; R3 in C2 -> kept; R4 has no community
        self.assertEqual(who, ["R1", "R3"])
        paths = self.q(built, "path_endpoints")
        self.assertEqual(len(paths), 3)                                 # (R2,R3) (R2,R4) (R3,R4), connector R1
        q, r = next((q, r) for q, r in paths if {a["id"] for a in q["anchors"]} == {"R2", "R3"})
        grades = sorted((i["derivation"]["role"], i["grade"]) for i in r["relevant"])
        self.assertEqual(grades, [("connector", 1), ("endpoint", 3), ("endpoint", 3)])

    def test_manifest_and_human_slot(self):
        out, _ = self.build("a")
        m = json.loads((out / "manifest.json").read_text(encoding="utf-8"))
        self.assertIsNone(m["reviewed_by"])
        self.assertEqual(m["human_labels"]["count"], 0)
        self.assertEqual((out / "human-labels.jsonl").read_bytes(), b"")
        self.assertEqual(m["queries"]["total"], sum(v["queries"] for v in m["queries"]["per_type"].values()))
        for line in (out / "SHA256SUMS").read_text().splitlines():
            digest, name = line.split("  ")
            self.assertEqual(hashlib.sha256((out / name).read_bytes()).hexdigest(), digest)
        self.assertNotIn("SHA256SUMS", [l.split("  ")[1] for l in (out / "SHA256SUMS").read_text().splitlines()])

    def test_allocate_and_text_hash_rejection(self):
        self.assertEqual(B.allocate(10, {"a": 3, "b": 20}), {"a": 3, "b": 7})
        self.assertEqual(B.allocate(5, {"a": 9, "b": 9}), {"a": 3, "b": 2})
        self.assertEqual(B.allocate(10, {"a": 1, "b": 2}), {"a": 1, "b": 2})
        T = fixture_tables()
        T["semantic/summaries"][0]["text"] = "edited after hashing"
        ctx = B.Ctx(T, RUN)
        self.assertEqual(ctx.bad_summaries, [T["semantic/summaries"][0]["summaryId"]])


    def test_duplicate_edges_exact_repeat_tolerated_conflict_and_duplicate_edge_id_refused(self):
        T = fixture_tables()
        base = B.build(dict(T), RUN, PLAN, [])
        T2 = fixture_tables()
        T2["edges/published_in"] = T2["edges/published_in"] + [dict(T2["edges/published_in"][0])]       # exact repeat: same result
        self.assertEqual(base[1:4], B.build(T2, RUN, PLAN, [])[1:4])
        T3 = fixture_tables()
        T3["edges/published_in"] = T3["edges/published_in"] + [{"fromId": "W1", "toId": "V2"}]          # W1 in two venues: refused
        with self.assertRaises(B.InputError):
            B.build(T3, RUN, PLAN, [])
        T4 = fixture_tables()
        T4["edges/coauthor"] = T4["edges/coauthor"] + [dict(T4["edges/coauthor"][0])]                    # repeated edgeId: refused
        with self.assertRaises(B.InputError):
            B.build(T4, RUN, PLAN, [])


if __name__ == "__main__":
    unittest.main()
