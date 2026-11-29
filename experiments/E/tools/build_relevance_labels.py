#!/usr/bin/env python3
"""Experiment E relevance-label builder (experiment-engineer). Local, no AWS, no model call, stdlib + pyarrow.

Derives a versioned STRUCTURAL relevance-label set (queries + qrels) mechanically from the graph tables of one
Spark run. The same inputs always give byte-identical output files (no clock, no randomness: selection is by
sha256 order under a fixed seed string). Refuses to write into an existing non-empty directory.

Usage:
  python experiments/E/tools/build_relevance_labels.py \
      --graph-run-dir .ops/er-v3-n10000-20261126T043241Z/graph/env=dev/scope=bounded/size=n10000/run=run_v1_e4dbc0e76bf8faffed2a4588476375e5 \
      --out experiments/E/labels/E-RELEVANCE-v1

Query text comes from node tables (displayName, topic name, venue name); the indexed text is the summary text in
semantic/summaries. Relevance comes from graph edges, never from parsing summary text. Summary text is read for two
purposes only: (1) the key index (summaryId, type, entity, window; the vector key is summaryId verbatim,
modules/storage/.../SummaryRecord.scala vectorKey), and (2) a leakage probe and one selection filter (R-COMMUNITY-1:
the queried researcher must not be named in the community summary text). See the manifest for the residual risk.

Exit codes: 0 ok; 2 usage/input error (output exists, run mismatch, missing table).
"""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from collections import defaultdict
from pathlib import Path

VERSION = "E-RELEVANCE-v1"
RULESET = "E-RULES-v1"
SEED = "E-RELEVANCE-v1/seed=20261126"
WINDOW_ALL = "2015-2023"
WINDOWS = ("2015-2018", "2019-2023", "2015-2023")
YEAR_LO, YEAR_HI = 2015, 2023
LABEL_CLASS = "structural"

INDEX = {  # document type -> index wire name (modules/storage VectorIndexType)
    "researcher-profile": "researcher-profile-v1",
    "community": "collaboration-community-v1",
    "paper": "paper-abstract-v1",
    "collaboration-path": "collaboration-path-v1",
    "topic": "topic-institution-summary-v1",
}

# type -> (code, rule id, count). The counts are the plan; a stratum with too few candidates yields fewer (reported).
DEFAULT_PLAN = {
    "researcher_name": ("NAME", "R-NAME-1", 60),
    "researcher_coauthors": ("COAU", "R-COAUTH-1", 60),
    "topic_lookup": ("TLKP", "R-TOPIC-LOOKUP-1", 30),
    "topic_researchers": ("TRES", "R-TOPIC-RES-1", 40),
    "venue_researchers": ("VRES", "R-VENUE-RES-1", 40),
    "community_of_researcher": ("COMM", "R-COMMUNITY-1", 40),
    "path_endpoints": ("PATH", "R-PATH-1", 30),
}
DEFAULT_DEMO_FILES = ("experiments/D/questions-d-v1.json", "tests/resources/phase9/benchmark-part1.json",
                      "tests/resources/phase9/benchmark-part2.json")


class InputError(Exception):
    pass


# ---------------------------------------------------------------- helpers
def h(*parts: str) -> str:
    return hashlib.sha256("|".join(parts).encode("utf-8")).hexdigest()


def sha256_file(p: Path) -> str:
    d = hashlib.sha256()
    with p.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            d.update(chunk)
    return d.hexdigest()


def strip_suffix(name: str) -> str:
    """Remove the DBLP disambiguation number ('Kang Chen 0001' -> 'Kang Chen')."""
    return re.sub(r"\s\d{4}$", "", name or "").strip()


def dumps(o) -> str:
    return json.dumps(o, sort_keys=True, ensure_ascii=False, separators=(",", ":"))


def allocate(n: int, sizes: dict[str, int]) -> dict[str, int]:
    """Split n over the strata (sorted by name) evenly, remainder to the first strata; then move any shortfall
    (stratum smaller than its share) to strata with spare candidates, in name order. Deterministic."""
    names = sorted(sizes)
    if not names:
        return {}
    base, rem = divmod(n, len(names))
    want = {s: base + (1 if i < rem else 0) for i, s in enumerate(names)}
    got = {s: min(want[s], sizes[s]) for s in names}
    left = n - sum(got.values())
    for s in names:
        if left <= 0:
            break
        add = min(left, sizes[s] - got[s])
        got[s] += add
        left -= add
    return got


def pick(cands: list[dict], qtype: str, n: int) -> tuple[list[dict], dict]:
    """cands: dicts with 'id' and 'stratum'. Stratified, hash-ordered selection."""
    by: dict[str, list[dict]] = defaultdict(list)
    for c in cands:
        by[c["stratum"]].append(c)
    for s in by:
        by[s].sort(key=lambda c: h(SEED, qtype, c["id"]))
    take = allocate(n, {s: len(v) for s, v in by.items()})
    chosen = [c for s in sorted(by) for c in by[s][: take[s]]]
    info = {"requested": n, "selected": len(chosen),
            "candidates_per_stratum": {s: len(by[s]) for s in sorted(by)},
            "selected_per_stratum": {s: take[s] for s in sorted(by)},
            "shortfall": n - len(chosen)}
    chosen.sort(key=lambda c: h(SEED, "order", qtype, c["id"]))
    return chosen, info


def bucket(n: int) -> str:
    return "rel=3-5" if n <= 5 else ("rel=6-10" if n <= 10 else "rel=11-20")


# ---------------------------------------------------------------- loading
NEEDED = {
    "semantic/summaries": ["summaryId", "documentType", "entityId", "windowKey", "text", "textHash", "runId"],
    "nodes/researchers": ["researcherId", "displayName"],
    "nodes/topics": ["topicId", "name"],
    "nodes/venues": ["venueId", "name"],
    "nodes/works": ["canonicalWorkId", "year"],
    "edges/authored": ["fromId", "toId"],
    "edges/has_topic": ["fromId", "toId"],
    "edges/published_in": ["fromId", "toId"],
    "edges/coauthor": ["edgeId", "researcherA", "researcherB", "window", "jointPublicationCount"],
    "metrics/researcher": ["researcherId", "window", "communityId"],
}


def load_graph(run_dir: Path) -> tuple[dict, dict]:
    import pyarrow.dataset as ds
    tables, digests = {}, {}
    for t, cols in NEEDED.items():
        d = run_dir / t
        if not d.is_dir():
            raise InputError(f"missing table {t} under {run_dir}")
        files = sorted(p for p in d.rglob("*.parquet"))
        if not files:
            raise InputError(f"no parquet files in {d}")
        tables[t] = ds.dataset([str(p) for p in files], format="parquet").to_table(columns=cols).to_pylist()
        dg = hashlib.sha256()
        for p in files:  # the digest depends on file names relative to the table and on their bytes
            dg.update(p.relative_to(d).as_posix().encode() + b"\0" + sha256_file(p).encode() + b"\n")
        digests[t] = {"files": len(files), "rows": len(tables[t]), "sha256_of_name_and_file_sha256_lines": dg.hexdigest()}
    return tables, digests


def wkey(w: dict) -> str:
    return f"{w['startYear']}-{w['endYear']}"


# ---------------------------------------------------------------- derivation
class Ctx:
    def __init__(self, T: dict, run_id: str):
        self.run_id = run_id
        S = []
        self.bad_summaries = []
        for r in T["semantic/summaries"]:
            if r["textHash"] != "sha256:" + hashlib.sha256(r["text"].encode("utf-8")).hexdigest():
                self.bad_summaries.append(r["summaryId"])  # the loader would reject these; they are not indexable
                continue
            S.append(r)
        self.summaries = sorted(S, key=lambda r: r["summaryId"])
        ids = [r["summaryId"] for r in self.summaries]
        if len(ids) != len(set(ids)):
            raise InputError("duplicate summaryId in semantic/summaries")
        self.key = {}   # (documentType, entityId, windowKey|None) -> summaryId
        self.text = {}
        for r in self.summaries:
            k = (r["documentType"], r["entityId"], r["windowKey"])
            if k in self.key:
                raise InputError(f"two summaries for {k}")
            self.key[k] = r["summaryId"]
            self.text[r["summaryId"]] = r["text"]
        self.name = {r["researcherId"]: r["displayName"] for r in T["nodes/researchers"] if r["displayName"]}
        cnt = defaultdict(int)
        for n in self.name.values():
            cnt[strip_suffix(n)] += 1
        self.unique_name = {rid: strip_suffix(n) for rid, n in self.name.items() if cnt[strip_suffix(n)] == 1}
        self.topic_name = {r["topicId"]: r["name"] for r in T["nodes/topics"] if r["name"]}
        tc = defaultdict(int)
        for n in self.topic_name.values():
            tc[n] += 1
        self.unique_topic = {t: n for t, n in self.topic_name.items() if tc[n] == 1}
        self.venue_name = {r["venueId"]: r["name"] for r in T["nodes/venues"] if r["name"]}
        vc = defaultdict(int)
        for n in self.venue_name.values():
            vc[n] += 1
        self.unique_venue = {v: n for v, n in self.venue_name.items() if vc[n] == 1}
        year = {r["canonicalWorkId"]: r["year"] for r in T["nodes/works"]}
        in_win = {w for w, y in year.items() if y is not None and YEAR_LO <= y <= YEAR_HI}
        self.works_of = defaultdict(set)      # researcher -> works in 2015-2023
        for e in T["edges/authored"]:
            if e["toId"] in in_win:
                self.works_of[e["fromId"]].add(e["toId"])
        self.topics_of_work = defaultdict(set)
        for e in T["edges/has_topic"]:
            self.topics_of_work[e["fromId"]].add(e["toId"])
        # Duplicate edges: an exact repeat of a (work, venue) pair is harmless and kept once; a work with two DIFFERENT venues is ambiguous
        # and refused (InputError), never resolved by row order. A repeated coauthor edgeId would double-count joint publications: refused.
        self.venue_of_work = {}
        for e in T["edges/published_in"]:
            if self.venue_of_work.setdefault(e["fromId"], e["toId"]) != e["toId"]:
                raise InputError(f"work {e['fromId']} has conflicting published_in edges ({self.venue_of_work[e['fromId']]} and {e['toId']})")
        seen_edge_ids = set()
        for e in T["edges/coauthor"]:
            if e["edgeId"] in seen_edge_ids:
                raise InputError(f"duplicate coauthor edgeId {e['edgeId']}")
            seen_edge_ids.add(e["edgeId"])
        self.topic_works = defaultdict(set)
        for w, ts in self.topics_of_work.items():
            for t in ts:
                self.topic_works[t].add(w)
        self.co = defaultdict(dict)           # researcher -> {coauthor: (jointPublications, [edgeIds])} in 2015-2023
        for e in T["edges/coauthor"]:
            if wkey(e["window"]) != WINDOW_ALL:
                continue
            for a, b in ((e["researcherA"], e["researcherB"]), (e["researcherB"], e["researcherA"])):
                n, ids = self.co[a].get(b, (0, []))
                self.co[a][b] = (n + e["jointPublicationCount"], sorted(ids + [e["edgeId"]]))
        self.community = {}                   # (researcher, windowKey) -> communityId
        for r in T["metrics/researcher"]:
            if r["communityId"]:
                self.community[(r["researcherId"], wkey(r["window"]))] = r["communityId"]

    def profile(self, rid: str, w: str):
        return self.key.get(("researcher-profile", rid, w))

    def item(self, key: str, grade: int, derivation: dict) -> dict:
        return {"key": key, "grade": grade, "derivation": derivation}


def mk(ctx, qtype, rule, qid_hint, text, target_doc, window, anchors, stratum, relevant, derived_from):
    return {"hint": qid_hint, "type": qtype, "rule": rule, "text": text, "target_doc": target_doc, "window": window,
            "anchors": anchors, "stratum": stratum, "relevant": relevant, "derived_from": derived_from, "id": qid_hint}


def cand_name(ctx: Ctx):
    out = []
    for rid in sorted(ctx.unique_name):
        keys = [(w, ctx.profile(rid, w)) for w in WINDOWS if ctx.profile(rid, w)]
        if not keys:
            continue
        rel = [ctx.item(k, 3, {"table": "semantic/summaries", "documentType": "researcher-profile", "entityId": rid, "windowKey": w})
               for w, k in keys]
        nm = ctx.unique_name[rid]
        out.append(mk(ctx, "researcher_name", "R-NAME-1", rid, f"Tell me about the researcher {nm}", "researcher-profile", None,
                      [{"kind": "researcher", "id": rid, "string": nm}], f"profile_windows={len(keys)}", rel,
                      {"tables": ["nodes/researchers", "semantic/summaries"], "ids": [rid]}))
    return out


def cand_coauthors(ctx: Ctx):
    out = []
    for rid in sorted(ctx.unique_name):
        rel = []
        for y in sorted(ctx.co.get(rid, {})):
            k = ctx.profile(y, WINDOW_ALL)
            if not k or y == rid:
                continue
            n, eids = ctx.co[rid][y]
            rel.append(ctx.item(k, min(n, 3), {"table": "edges/coauthor", "window": WINDOW_ALL, "coauthor": y,
                                               "jointPublicationCount": n, "edgeIds": eids[:5]}))
        if 3 <= len(rel) <= 20:
            nm = ctx.unique_name[rid]
            out.append(mk(ctx, "researcher_coauthors", "R-COAUTH-1", rid,
                          f"Who has {nm} co-authored papers with between {YEAR_LO} and {YEAR_HI}?", "researcher-profile", WINDOW_ALL,
                          [{"kind": "researcher", "id": rid, "string": nm}], bucket(len(rel)), rel,
                          {"tables": ["edges/coauthor", "semantic/summaries"], "ids": [rid]}))
    return out


def cand_topic_lookup(ctx: Ctx):
    out = []
    for tid in sorted(ctx.unique_topic):
        k = ctx.key.get(("topic", tid, None))
        if not k:
            continue
        nw = len(ctx.topic_works.get(tid, ()))
        out.append(mk(ctx, "topic_lookup", "R-TOPIC-LOOKUP-1", tid, f"Describe the research topic: {ctx.unique_topic[tid]}",
                      "topic", None, [{"kind": "topic", "id": tid, "string": ctx.unique_topic[tid]}],
                      "works=1-2" if nw <= 2 else ("works=3-9" if nw <= 9 else "works=10+"),
                      [ctx.item(k, 3, {"table": "semantic/summaries", "documentType": "topic", "entityId": tid, "worksOnTopic": nw})],
                      {"tables": ["nodes/topics", "edges/has_topic", "semantic/summaries"], "ids": [tid]}))
    return out


def researchers_by_works(ctx: Ctx, entity_works: set[str]):
    """researcher -> sorted works in `entity_works` authored in 2015-2023."""
    out = {}
    for rid, ws in ctx.works_of.items():
        m = sorted(ws & entity_works)
        if m:
            out[rid] = m
    return out


def cand_topic_researchers(ctx: Ctx):
    out = []
    for tid in sorted(ctx.unique_topic):
        by = researchers_by_works(ctx, ctx.topic_works.get(tid, set()))
        rel = []
        for rid in sorted(by):
            k = ctx.profile(rid, WINDOW_ALL)
            if k and len(by[rid]) >= 2:
                rel.append(ctx.item(k, min(len(by[rid]), 3), {"table": "edges/authored+edges/has_topic", "window": WINDOW_ALL, "researcher": rid,
                                                              "worksOnTopic": len(by[rid]), "workIds": by[rid][:5]}))
        if 3 <= len(rel) <= 20:
            out.append(mk(ctx, "topic_researchers", "R-TOPIC-RES-1", tid, f"Which researchers work on {ctx.unique_topic[tid]}?",
                          "researcher-profile", WINDOW_ALL, [{"kind": "topic", "id": tid, "string": ctx.unique_topic[tid]}],
                          bucket(len(rel)), rel, {"tables": ["edges/authored", "edges/has_topic", "nodes/works", "semantic/summaries"], "ids": [tid]}))
    return out


def cand_venue_researchers(ctx: Ctx):
    vworks = defaultdict(set)
    for w, v in ctx.venue_of_work.items():
        vworks[v].add(w)
    out = []
    for vid in sorted(ctx.unique_venue):
        by = researchers_by_works(ctx, vworks.get(vid, set()))
        rel = []
        for rid in sorted(by):
            k = ctx.profile(rid, WINDOW_ALL)
            if k and len(by[rid]) >= 2:
                rel.append(ctx.item(k, min(len(by[rid]), 3), {"table": "edges/authored+edges/published_in", "window": WINDOW_ALL, "researcher": rid,
                                                              "worksAtVenue": len(by[rid]), "workIds": by[rid][:5]}))
        if 3 <= len(rel) <= 20:
            out.append(mk(ctx, "venue_researchers", "R-VENUE-RES-1", vid, f"Which researchers publish at {ctx.unique_venue[vid]}?",
                          "researcher-profile", WINDOW_ALL, [{"kind": "venue", "id": vid, "string": ctx.unique_venue[vid]}],
                          bucket(len(rel)), rel, {"tables": ["edges/authored", "edges/published_in", "nodes/works", "semantic/summaries"], "ids": [vid]}))
    return out


def cand_community(ctx: Ctx):
    out = []
    for rid in sorted(ctx.unique_name):
        nm = ctx.unique_name[rid]
        for w in WINDOWS:
            c = ctx.community.get((rid, w))
            k = ctx.key.get(("community", c, w)) if c else None
            if not k:
                continue
            txt = ctx.text[k]
            if nm in txt or rid in txt:      # selection filter: the queried researcher is not named in the indexed text
                continue
            sw = w.split("-")
            out.append(mk(ctx, "community_of_researcher", "R-COMMUNITY-1", f"{rid}@{w}",
                          f"Which collaboration community is {nm} part of between {sw[0]} and {sw[1]}?", "community", w,
                          [{"kind": "researcher", "id": rid, "string": nm}], f"window={w}",
                          [ctx.item(k, 3, {"table": "metrics/researcher", "researcher": rid, "window": w, "communityId": c})],
                          {"tables": ["metrics/researcher", "semantic/summaries"], "ids": [rid, c]}))
    return out


def cand_path(ctx: Ctx):
    prof = sorted(r for r in ctx.unique_name if ctx.profile(r, WINDOW_ALL))
    pset = set(prof)
    out = []
    for i, a in enumerate(prof):
        na = set(ctx.co.get(a, {}))
        if not na:
            continue
        for b in prof[i + 1:]:
            if b in na:
                continue
            conn = sorted(na & set(ctx.co.get(b, {})))
            if not 1 <= len(conn) <= 3:
                continue
            rel = [ctx.item(ctx.profile(a, WINDOW_ALL), 3, {"role": "endpoint", "researcher": a}),
                   ctx.item(ctx.profile(b, WINDOW_ALL), 3, {"role": "endpoint", "researcher": b})]
            for c in conn:
                k = ctx.profile(c, WINDOW_ALL)
                if k:
                    rel.append(ctx.item(k, 1, {"role": "connector", "researcher": c, "table": "edges/coauthor", "window": WINDOW_ALL,
                                               "edgeIds": [ctx.co[a][c][1][0], ctx.co[b][c][1][0]]}))
            out.append(mk(ctx, "path_endpoints", "R-PATH-1", f"{a}~{b}",
                          f"How are {ctx.unique_name[a]} and {ctx.unique_name[b]} connected through collaboration between {YEAR_LO} and {YEAR_HI}?",
                          "researcher-profile", WINDOW_ALL,
                          [{"kind": "researcher", "id": a, "string": ctx.unique_name[a]}, {"kind": "researcher", "id": b, "string": ctx.unique_name[b]}],
                          "connectors=1" if len(conn) == 1 else "connectors=2-3", rel,
                          {"tables": ["edges/coauthor", "semantic/summaries"], "ids": [a, b], "connectorIds": conn,
                           "connectorsWithoutProfileVector": sum(1 for c in conn if not ctx.profile(c, WINDOW_ALL))}))
    return out


CAND = {"researcher_name": cand_name, "researcher_coauthors": cand_coauthors, "topic_lookup": cand_topic_lookup,
        "topic_researchers": cand_topic_researchers, "venue_researchers": cand_venue_researchers,
        "community_of_researcher": cand_community, "path_endpoints": cand_path}


def demo_overlap(queries: list[dict], files: list[Path]) -> dict:
    texts, used = [], {}
    def walk(o):
        if isinstance(o, str):
            texts.append(o.lower())
        elif isinstance(o, list):
            for x in o:
                walk(x)
        elif isinstance(o, dict):
            for x in o.values():
                walk(x)
    for f in files:
        if f.is_file():
            walk(json.loads(f.read_text(encoding="utf-8")))
            used[f.as_posix()] = sha256_file(f)
        else:
            used[f.as_posix()] = "NOT FOUND"
    exact = sum(1 for q in queries if q["text"].lower() in texts)
    anchored = sorted(q["query_id"] for q in queries if any(s.lower() in t for s in q["_anchor_strings"] for t in texts))
    return {"files": used, "query_text_equal_to_a_demo_string": exact, "queries_whose_anchor_string_occurs_in_a_demo_string": len(anchored),
            "those_query_ids": anchored, "intended": False,
            "note": "substring match of the anchor name inside any string of the demo/benchmark files; an overlap of an entity name is not an overlap of the question"}


def build(T: dict, run_id: str, plan=DEFAULT_PLAN, demo_files: list[Path] | None = None):
    ctx = Ctx(T, run_id)
    queries, qrels, per_type = [], [], {}
    for qtype, (code, rule, n) in plan.items():
        chosen, info = pick(CAND[qtype](ctx), qtype, n)
        per_type[qtype] = dict(info, code=code, rule_id=rule)
        for i, c in enumerate(chosen, 1):
            qid = f"EQ-{code}-{i:03d}"
            idx = INDEX[c["target_doc"]]
            probe = []
            for a in c["anchors"]:
                s = a["string"]
                hit = sum(1 for it in c["relevant"] if s in ctx.text[it["key"]])
                probe.append({"anchor_string": s, "relevant_items_whose_text_contains_it": hit})
            queries.append({"query_id": qid, "type": qtype, "rule_id": rule, "label_class": LABEL_CLASS, "text": c["text"],
                            "target_index": idx, "filters": {"windowKey": c["window"]}, "stratum": c["stratum"],
                            "anchors": [{"kind": a["kind"], "id": a["id"]} for a in c["anchors"]],
                            "leakage_probe": {"anchors": probe, "relevant_items": len(c["relevant"])},
                            "_anchor_strings": [a["string"] for a in c["anchors"]]})
            rel = []
            for it in sorted(c["relevant"], key=lambda x: (-x["grade"], x["key"])):
                rel.append({"key": it["key"], "grade": it["grade"], "derivation": it["derivation"]})
            qrels.append({"query_id": qid, "label_class": LABEL_CLASS, "rule_id": rule, "ruleset": RULESET, "run_id": run_id,
                          "derived_from": c["derived_from"], "relevant": rel})
    overlap = demo_overlap(queries, demo_files or [])
    for q in queries:
        q.pop("_anchor_strings")
    key_index = [{"key": r["summaryId"], "index_type": INDEX[r["documentType"]], "document_type": r["documentType"],
                  "entity_id": r["entityId"], "window_key": r["windowKey"], "text_hash": r["textHash"]} for r in ctx.summaries]
    return ctx, queries, qrels, key_index, per_type, overlap


def write_set(out: Path, run_dir_name: str, run_id: str, digests: dict, ctx, queries, qrels, key_index, per_type, overlap):
    if out.exists() and any(out.iterdir()):
        raise InputError(f"refusing to write into existing non-empty directory {out} (corrections are a new version directory)")
    out.mkdir(parents=True, exist_ok=True)
    def jl(name, rows):
        (out / name).write_bytes(("\n".join(dumps(r) for r in rows) + "\n").encode("utf-8"))
    jl("queries.jsonl", queries)
    jl("qrels.jsonl", qrels)
    jl("key-index.jsonl", key_index)
    (out / "human-labels.jsonl").write_bytes(b"")
    types = {}
    for qtype, info in per_type.items():
        types[qtype] = dict(info, queries=sum(1 for q in queries if q["type"] == qtype),
                            relevant_items=sum(len(r["relevant"]) for r, q in zip(qrels, queries) if q["type"] == qtype))
    lk = {}
    for qtype in per_type:
        qs = [q for q in queries if q["type"] == qtype]
        hit = sum(1 for q in qs if any(a["relevant_items_whose_text_contains_it"] > 0 for a in q["leakage_probe"]["anchors"]))
        lk[qtype] = {"queries": len(qs), "queries_where_an_anchor_string_occurs_in_a_relevant_items_text": hit}
    manifest = {
        "schema": "scholarchain-relevance-labels/v1", "version": VERSION, "ruleset": RULESET, "label_class": LABEL_CLASS,
        "seed": SEED, "selection": "per query type: candidates grouped into strata; per-stratum order = sha256(seed|type|candidate id); "
                                   "even split of the type's count over strata (remainder to strata in name order; shortfall moved to strata with spare candidates)",
        "source_run": {"graph_run_dir_name": run_dir_name, "spark_run_id": run_id, "tables": digests,
                       "key_index_records": len(key_index), "summaries_rejected_text_hash_mismatch": len(ctx.bad_summaries),
                       "documents_per_type": {t: sum(1 for k in key_index if k["document_type"] == t) for t in sorted(INDEX)}},
        "key_format": {"vector_key": "summaryId, verbatim from semantic/summaries (modules/storage/.../SummaryRecord.scala: vectorKey = summaryId; "
                                     "summaryId = ChunkId.of(entityId, summaryFormatVersion, documentType, None, textHash), verified by the loader).",
                       "assumption": "storage-engineer's loader keeps vectorKey = summaryId and one index per document type (VectorLayout). If either changes, "
                                     "remap with score_retrieval.py --key-map; key-index.jsonl carries (index_type, entity_id, window_key) for every key.",
                       "indexes": {t: INDEX[t] for t in sorted(INDEX)},
                       "empty_indexes_in_this_run": "collaboration-path-v1 holds no documents (Spark emitted no collaboration-path summaries; paths/results is empty), "
                                                    "so no query targets it; path_endpoints queries target researcher-profile-v1."},
        "queries": {"total": len(queries), "per_type": types},
        "query_text_templates": {
            "researcher_name": "Tell me about the researcher {name}", "researcher_coauthors": "Who has {name} co-authored papers with between 2015 and 2023?",
            "topic_lookup": "Describe the research topic: {topic}", "topic_researchers": "Which researchers work on {topic}?",
            "venue_researchers": "Which researchers publish at {venue}?",
            "community_of_researcher": "Which collaboration community is {name} part of between {start} and {end}?",
            "path_endpoints": "How are {A} and {B} connected through collaboration between 2015 and 2023?",
            "name_rule": "{name} is nodes/researchers.displayName with the DBLP disambiguation number removed; only researchers whose stripped name is unique among all researcher nodes are used"},
        "grades": "0-3. name/topic_lookup/community: 3 for the key(s) of the entity. coauthors: min(joint publications in 2015-2023, 3). topic/venue researchers: 2 for 2 works, 3 for 3 or more "
                  "(works 2015-2023). path: 3 endpoint, 1 connector (common coauthor, at most 3 connectors, endpoints not direct coauthors).",
        "rules": {
            "R-NAME-1": "relevant = all researcher-profile vectors (every window) of the named researcher",
            "R-COAUTH-1": "relevant = 2015-2023 profile vectors of the researcher's coauthors (edges/coauthor, window 2015-2023) that have one; 3 to 20 per query",
            "R-TOPIC-LOOKUP-1": "relevant = the topic summary vector of the named topic",
            "R-TOPIC-RES-1": "relevant = 2015-2023 profile vectors of researchers with at least 2 works (2015-2023) carrying the topic (authored + has_topic); 3 to 20 per query",
            "R-VENUE-RES-1": "same with published_in",
            "R-COMMUNITY-1": "relevant = the community summary vector for (communityId from metrics/researcher, window) of the named researcher; selection filter: the researcher's name and ID do not occur in that summary's text",
            "R-PATH-1": "relevant = both endpoints' 2015-2023 profile vectors (grade 3) and their common-coauthor connectors' (grade 1); endpoints at coauthor distance exactly 2"},
        "leakage": {
            "separation": "Query text is built from node tables (displayName, topic name, venue name). Relevance comes from graph edges and metrics, never from reading summary text. "
                          "Summary text is read only to (a) build the key index, (b) the leakage probe below, (c) one selection filter (R-COMMUNITY-1).",
            "residual_risk": "The summary texts were generated from the same graph fields the queries are drawn from, so name, topic and venue strings recur inside indexed text; "
                             "lexical overlap is unavoidable for researcher_name and topic_lookup (ceiling/sanity types, vector-only is expected to do well) and partial for the others. "
                             "path_endpoints names both endpoints, which are the relevant items (also a lexical ceiling type). community_of_researcher is built so the queried name is absent from the target text. "
                             "These labels measure retrieval of structural facts from graph-generated summaries, not semantic search over independent text; the structural labels are not human-reviewed (law 8).",
            "probe_per_type": lk},
        "human_labels": {"file": "human-labels.jsonl", "status": "EMPTY: no human labels exist", "count": 0,
                         "format_when_used": "one JSON object per line: {query_id, key, grade 0-3, reviewed_by, reviewed_at, note}; added only by the human in a NEW version directory"},
        "reviewed_by": None,
        "demo_overlap_check": overlap,
        "builder": "experiments/E/tools/build_relevance_labels.py",
    }
    (out / "manifest.json").write_bytes((json.dumps(manifest, sort_keys=True, indent=2, ensure_ascii=False) + "\n").encode("utf-8"))
    names = sorted(p.name for p in out.iterdir() if p.name != "SHA256SUMS")
    (out / "SHA256SUMS").write_bytes("".join(f"{sha256_file(out / n)}  {n}\n" for n in names).encode("utf-8"))
    return manifest


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--graph-run-dir", required=True, type=Path)
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--demo-file", action="append", type=Path, help="demo/benchmark question files to check overlap against (default: the repo's known ones)")
    a = ap.parse_args(argv)
    try:
        T, digests = load_graph(a.graph_run_dir)
        run_ids = {r["runId"] for r in T["semantic/summaries"]}
        if len(run_ids) != 1:
            raise InputError(f"summaries carry {len(run_ids)} run IDs")
        run_id = run_ids.pop()
        demo = a.demo_file if a.demo_file is not None else [Path(p) for p in DEFAULT_DEMO_FILES]
        built = build(T, run_id, DEFAULT_PLAN, demo)
        m = write_set(a.out, a.graph_run_dir.name, run_id, digests, *built)
    except InputError as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    print(f"{VERSION} run={run_id} queries={m['queries']['total']}")
    for t, v in m["queries"]["per_type"].items():
        print(f"  {t}: {v['queries']} (requested {v['requested']}, relevant items {v['relevant_items']})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
