"""Group 2: graph correctness on the Spark v2 run (run:v1:640666acad851b6bff49e24cb06fa7b7). COMPLETE.

  --run-dir DIR   the Spark run directory (parquet). 190 MB, local-only (.ops/, gitignored); its per-file
                  sha256 is frozen in raw/g2_graph/spark-v2-run-file-index.tsv and verified before use.
  --test-log FILE frozen sbt log of `sparkAnalytics/test` (142 tests) for the known small-graph tests.
Requires pyarrow and pandas (already installed; used by no other eval script).
No AWS call, no model call. Reads only.
"""
from __future__ import annotations

import argparse
import random
import re
import warnings
import sys
from collections import Counter, defaultdict, deque
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from evallib import RAW, REPO, RESULTS, md_table, ratio, rel, sha256_file, write_json, write_text  # noqa: E402

warnings.filterwarnings("ignore", category=DeprecationWarning)
DEFAULT_RUN = REPO / ".ops/rehearsal/curated/graph-v2/env=dev/scope=bounded/size=n10000/run=run_v1_640666acad851b6bff49e24cb06fa7b7"
RUN_ID = "run:v1:640666acad851b6bff49e24cb06fa7b7"
SEED = 16  # Phase 16, fixed
SAMPLE = 20


def load(run: Path, d: str, cols=None):
    import pyarrow.dataset as ds
    return ds.dataset(str(run / d), format="parquet", partitioning="hive").to_table(columns=cols).to_pandas()


def verify_run(run: Path, index: Path):
    bad, n = [], 0
    for i, line in enumerate(open(index, encoding="utf-8")):
        if i == 0:
            continue
        rel, size, sha = line.rstrip("\n").split("\t")
        p = run / rel
        n += 1
        if not p.exists() or p.stat().st_size != int(size) or sha256_file(p) != sha:
            bad.append(rel)
    return n, bad


def integrity(t):
    res = {}
    R = set(t["researchers"].researcherId)
    W = set(t["works"].canonicalWorkId)
    SW = set(t["source_works"].workId)
    M = set(t["author_mentions"].mentionId)
    co, sup, ar, au, rt = t["coauthor"], t["support"], t["authorship"], t["authored"], t["resolves_to"]

    def chk(name, series, domain, total=None):
        miss = int((~series.isin(domain)).sum())
        n = len(series) if total is None else total
        res[name] = dict(rows=int(n), violations=miss, violation_rate=ratio(miss, n))

    chk("coauthor.researcherA -> researchers", co.researcherA, R)
    chk("coauthor.researcherB -> researchers", co.researcherB, R)
    chk("authorship_records.researcherId -> researchers", ar.researcherId, R)
    chk("authorship_records.workId -> source_works.workId", ar.workId, SW)
    chk("authorship_records.workId -> works.canonicalWorkId (INFORMATIONAL: authorship workId is a SOURCE work id, non-canonical ids expected)", ar.workId, W)
    chk("authorship_records.mentionId -> author_mentions", ar.mentionId, M)
    chk("authored.fromId -> researchers", au.fromId, R)
    chk("authored.toId -> works.canonicalWorkId", au.toId, W)
    chk("resolves_to.fromId -> author_mentions", rt.fromId, M)
    chk("resolves_to.toId -> researchers", rt.toId, R)
    chk("coauthor_support.edgeId -> coauthor.edgeId", sup.edgeId, set(co.edgeId))
    chk("coauthor_support.workId -> works.canonicalWorkId", sup.workId, W)
    chk("source_works.canonicalWorkId -> works", t["source_works"].canonicalWorkId, W)
    return res


def duplicates(t):
    co, sup, au, rt = t["coauthor"], t["support"], t["authored"], t["resolves_to"]
    d = {}
    d["coauthor rows"] = len(co)
    d["coauthor rows violating canonical order (researcherA >= researcherB)"] = int((co.researcherA >= co.researcherB).sum())
    d["coauthor duplicate edgeId rows"] = int(co.edgeId.duplicated().sum())
    d["coauthor duplicate (researcherA, researcherB, windowKey) rows"] = int(co.duplicated(["researcherA", "researcherB", "windowKey"]).sum())
    d["coauthor self-loops (A == B)"] = int((co.researcherA == co.researcherB).sum())
    d["coauthor_support duplicate (edgeId, workId) rows"] = int(sup.duplicated(["edgeId", "workId"]).sum())
    d["authored duplicate (fromId, toId) rows"] = int(au.duplicated(["fromId", "toId"]).sum())
    d["authored duplicate edgeId rows"] = int(au.edgeId.duplicated().sum())
    d["resolves_to duplicate fromId rows"] = int(rt.fromId.duplicated().sum())
    d["researchers duplicate researcherId"] = int(t["researchers"].researcherId.duplicated().sum())
    d["works duplicate canonicalWorkId"] = int(t["works"].canonicalWorkId.duplicated().sum())
    d["author_mentions duplicate mentionId"] = int(t["author_mentions"].mentionId.duplicated().sum())
    n = len(co)
    # A row duplicated on BOTH criteria is one row, not two: count the union, not the sum.
    flagged = co.duplicated(["researcherA", "researcherB", "windowKey"]) | co.edgeId.duplicated()
    d["coauthor rows duplicated on edgeId or on (researcherA, researcherB, windowKey), each row once"] = int(flagged.sum())
    d["duplicate_rate_edge_rows"] = ratio(int(flagged.sum()), n)
    return d


def orphans(t):
    r, w, co, sup, ar, au = t["researchers"], t["works"], t["coauthor"], t["support"], t["authorship"], t["authored"]
    rt, am = t["resolves_to"], t["author_mentions"]
    o = {}
    o["researchers without any authorship record"] = int((~r.researcherId.isin(set(ar.researcherId))).sum())
    o["researchers without any resolves_to edge"] = int((~r.researcherId.isin(set(rt.toId))).sum())
    o["researchers without any AUTHORED edge"] = int((~r.researcherId.isin(set(au.fromId))).sum())
    o["researchers in no coauthor edge (any window)"] = int((~r.researcherId.isin(set(co.researcherA) | set(co.researcherB))).sum())
    o["works without any AUTHORED edge"] = int((~w.canonicalWorkId.isin(set(au.toId))).sum())
    o["author mentions without a resolves_to edge"] = int((~am.mentionId.isin(set(rt.fromId))).sum())
    o["coauthor edge rows without any support row"] = int((~co.edgeId.isin(set(sup.edgeId))).sum())
    o["coauthor_support rows whose edge is missing"] = int((~sup.edgeId.isin(set(co.edgeId))).sum())
    o["rates"] = {
        "researchers without authorship": ratio(o["researchers without any authorship record"], len(r)),
        "researchers in no coauthor edge": ratio(o["researchers in no coauthor edge (any window)"], len(r)),
        "works without AUTHORED": ratio(o["works without any AUTHORED edge"], len(w)),
        "mentions without resolves_to": ratio(o["author mentions without a resolves_to edge"], len(am)),
        "edge rows without support": ratio(o["coauthor edge rows without any support row"], len(co)),
    }
    o["note_researchers_in_no_coauthor_edge"] = "Single-author researchers and researchers whose only works have one resolved author legitimately have no coauthor edge; this is a descriptive rate, not a defect count."
    return o


def support_rate(t):
    """Each COAUTHORED_WITH row must be backed by >=1 source work in which BOTH authors have an
    authorship record, inside the edge window, and jointPublicationCount must equal the support rows."""
    co, sup, ar, sw, w = t["coauthor"], t["support"], t["authorship"], t["source_works"], t["works"]
    s2c = dict(zip(sw.workId, sw.canonicalWorkId))
    pairs = set()
    for wid, rid in zip(ar.workId, ar.researcherId):
        pairs.add((s2c.get(wid, wid), rid))
    year = dict(zip(w.canonicalWorkId, w.year))
    edge = {e: (a, b, wk, jc, ws, we) for e, a, b, wk, jc, ws, we in zip(
        co.edgeId, co.researcherA, co.researcherB, co.windowKey, co.jointPublicationCount,
        [x["startYear"] for x in co.window], [x["endYear"] for x in co.window])}
    verified, rows_total, bad_rows = defaultdict(int), defaultdict(int), []
    for e, wid in zip(sup.edgeId, sup.workId):
        if e not in edge:
            continue
        a, b, wk, jc, ys, ye = edge[e]
        rows_total[e] += 1
        y = year.get(wid)
        ok = (wid, a) in pairs and (wid, b) in pairs and y is not None and ys <= y <= ye
        if ok:
            verified[e] += 1
        elif len(bad_rows) < 10:
            bad_rows.append(dict(edgeId=e, workId=wid, both_authors_on_work=((wid, a) in pairs and (wid, b) in pairs), year=None if y is None else int(y), window=wk))
    n = len(edge)
    supported = sum(1 for e in edge if verified[e] >= 1)
    fully = sum(1 for e in edge if rows_total[e] > 0 and verified[e] == rows_total[e])
    count_match = sum(1 for e, v in edge.items() if rows_total[e] == v[3])
    return dict(edge_rows=n, edges_with_ge1_verified_support=supported, support_rate=ratio(supported, n),
                edges_all_support_rows_verified=fully, fully_verified_rate=ratio(fully, n),
                edges_jointPublicationCount_equals_support_rows=count_match, count_match_rate=ratio(count_match, n),
                support_rows=len(sup), support_rows_verified=int(sum(verified.values())),
                unverified_support_row_examples=bad_rows,
                definition="verified = both endpoint researchers have an authorship_records row on a source work of the supporting canonical work AND the work year lies inside the edge window")


def provenance_audit(t, run_id):
    co, sup, ar, sw, w, r = t["coauthor"], t["support"], t["authorship"], t["source_works"], t["works"], t["researchers"]
    names = dict(zip(r.researcherId, r.displayName))
    rng = random.Random(SEED)
    ids = sorted(co.edgeId)
    pick = rng.sample(ids, SAMPLE)
    cod = co.set_index("edgeId")
    sup_by = sup.groupby("edgeId").workId.apply(list).to_dict()
    sw_by = sw.groupby("canonicalWorkId").apply(lambda g: list(zip(g.source, g.sourceRecordId, g.workId))).to_dict()
    wy = dict(zip(w.canonicalWorkId, zip(w.year, w.title)))
    ar_by = defaultdict(set)
    for wid, rid, mid in zip(ar.workId, ar.researcherId, ar.mentionId):
        ar_by[rid].add((wid, mid))
    rows = []
    for e in pick:
        x = cod.loc[e]
        works = sup_by.get(e, [])
        wd = []
        for wid in works:
            srcs = sw_by.get(wid, [])
            dblp = [s[1] for s in srcs if s[0] == "dblp"]
            src_ids = {s[2] for s in srcs}
            men_a = sorted(m for (wk, m) in ar_by[x.researcherA] if wk in src_ids)
            men_b = sorted(m for (wk, m) in ar_by[x.researcherB] if wk in src_ids)
            wd.append(dict(canonicalWorkId=wid, year=None if wy.get(wid) is None else int(wy[wid][0]),
                           title=wy.get(wid, (None, None))[1], dblp_keys=dblp,
                           source_records=[f"{s[0]}:{s[1]}" for s in srcs],
                           mentions_A=men_a, mentions_B=men_b))
        ok = (len(works) >= 1 and all(d["dblp_keys"] or d["source_records"] for d in wd)
              and all(d["mentions_A"] and d["mentions_B"] for d in wd)
              and x.provenance["runId"] == run_id)
        rows.append(dict(edgeId=e, window=x.windowKey, researcherA=names.get(x.researcherA), researcherB=names.get(x.researcherB),
                         researcherA_id=x.researcherA, researcherB_id=x.researcherB, jointPublicationCount=int(x.jointPublicationCount),
                         edge_runId=x.provenance["runId"], edge_policyVersion=x.provenance["policyVersion"],
                         support_works=wd, traced=bool(ok), with_dblp_key=all(bool(d["dblp_keys"]) for d in wd)))
    return dict(seed=SEED, sample_size=SAMPLE, method=f"random.Random(16).sample(sorted(edgeId), 20) over all {len(co):,} coauthor edge rows (3 windows)",
                traced=sum(1 for r_ in rows if r_["traced"]), all_have_dblp_key=sum(1 for r_ in rows if r_["with_dblp_key"]), edges=rows)


def identity_cases(t):
    r, dis = t["researchers"], t["disagree"]
    out = {"identityStatus_counts": {k: int(v) for k, v in r.identityStatus.value_counts().items()}}
    for nm in ("Song Guo", "Yonghui Li"):
        m = r[r.displayName == nm]
        recs = []
        for _, x in m.iterrows():
            d = dis[dis.researcherId == x.researcherId]
            recs.append(dict(researcherId=x.researcherId, displayName=x.displayName, identityStatus=x.identityStatus, mentionCount=int(x.mentionCount),
                             anchorKind=x.anchorKind, anchorKey=x.anchorKey, nameVariants=list(x.nameVariants), sourceDatasets=list(x.sourceDatasets),
                             externalIds={k: v for k, v in (x.externalIds or [])} if not isinstance(x.externalIds, dict) else x.externalIds,
                             internal_disagreement_rows=int(len(d)), disagreement_outcomes=dict(Counter(d.outcome)),
                             disagreement_match_paths=dict(Counter(d.matchPath)),
                             disagreement_examples=[dict(pairId=q.pairId, leftId=q.leftId, rightId=q.rightId, outcome=q.outcome, matchPath=q.matchPath,
                                                         confidence=None if q.confidence != q.confidence else float(q.confidence)) for q in d.head(3).itertuples()]))
        out[nm] = dict(records_found=len(m), records=recs)
    return out


def demo_path(t):
    r, co, sup, sw, w = t["researchers"], t["coauthor"], t["support"], t["source_works"], t["works"]
    ids = {}
    for nm in ("Ian T. Foster", "Vitali A. Morozov", "Yasaman Ghadar"):
        m = r[r.displayName == nm]
        ids[nm] = dict(found=len(m), researcherId=None if m.empty else m.iloc[0].researcherId,
                       identityStatus=None if m.empty else m.iloc[0].identityStatus)
    wy = dict(zip(w.canonicalWorkId, zip(w.year, w.title)))
    sw_by = sw.groupby("canonicalWorkId").apply(lambda g: list(zip(g.source, g.sourceRecordId))).to_dict()
    sup_by = sup.groupby("edgeId").workId.apply(list).to_dict()

    def edges_between(a, b):
        lo, hi = sorted([a, b])
        sub = co[(co.researcherA == lo) & (co.researcherB == hi)]
        out = []
        for x in sub.itertuples():
            works = []
            for wid in sup_by.get(x.edgeId, []):
                works.append(dict(canonicalWorkId=wid, year=None if wy.get(wid) is None else int(wy[wid][0]), title=wy.get(wid, (None, None))[1],
                                  source_records=[f"{s}:{k}" for s, k in sw_by.get(wid, [])]))
            out.append(dict(edgeId=x.edgeId, window=x.windowKey, jointPublicationCount=int(x.jointPublicationCount),
                            firstCollaborationYear=int(x.firstCollaborationYear), lastCollaborationYear=int(x.lastCollaborationYear),
                            runId=x.provenance["runId"], supporting_works=works))
        return out
    f, m_, g = (ids[n]["researcherId"] for n in ("Ian T. Foster", "Vitali A. Morozov", "Yasaman Ghadar"))
    res = dict(endpoints=ids)
    if None in (f, m_, g):
        res["status"] = "NOT EVALUATED: an endpoint researcher was not found"
        return res
    res["edge_Foster_Morozov"] = edges_between(f, m_)
    res["edge_Morozov_Ghadar"] = edges_between(m_, g)
    res["edge_Foster_Ghadar_direct"] = edges_between(f, g)
    # BFS shortest path per window on the stored coauthor edges (independent of the stored paths table).
    bfs = {}
    for wk in sorted(co.windowKey.unique()):
        sub = co[co.windowKey == wk]
        adj = defaultdict(list)
        for a, b in zip(sub.researcherA, sub.researcherB):
            adj[a].append(b)
            adj[b].append(a)
        prev, q = {f: None}, deque([f])
        while q:
            u = q.popleft()
            if u == g:
                break
            for v in adj[u]:
                if v not in prev:
                    prev[v] = u
                    q.append(v)
        if g in prev:
            p, cur = [], g
            while cur is not None:
                p.append(cur)
                cur = prev[cur]
            p.reverse()
            bfs[wk] = dict(length=len(p) - 1, names=[dict(zip(r.researcherId, r.displayName))[x] for x in p])
        else:
            bfs[wk] = dict(length=None, names=None)
    res["bfs_shortest_path_on_stored_edges"] = bfs
    pr = t.get("paths_results")
    res["stored_paths_results_rows"] = None if pr is None else int(len(pr))
    res["note"] = ("The Spark v2 run was launched with pathQueries [] (settings n10000.v2.json), so paths/results and paths/hops hold 0 rows; "
                   "the demo path is evidenced here from the stored COAUTHORED_WITH edges and their supporting works, not from a stored path record.")
    return res


def known_graph_tests(log: Path):
    text = log.read_text(encoding="utf-8", errors="replace").splitlines()
    suites, cur = {}, None
    for ln in text:
        m = re.match(r"\[info\] (\w+Spec):\s*$", ln)
        if m:
            cur = m.group(1)
            suites[cur] = []
            continue
        m = re.match(r"\[info\] - (.*?)(?: \([\d ,a-z]+\))?\s*$", ln)
        if m and cur:
            suites[cur].append(m.group(1))
        elif ln.startswith("[info] Run completed") or ln.startswith("[info] Total number"):
            cur = None
    totals = {}
    for ln in text:
        for key, pat in (("tests_run", r"Total number of tests run: (\d+)"), ("suites_completed", r"Suites: completed (\d+), aborted (\d+)"),
                         ("tests", r"Tests: succeeded (\d+), failed (\d+), canceled (\d+), ignored (\d+), pending (\d+)")):
            m = re.search(pat, ln)
            if m:
                totals[key] = [int(x) for x in m.groups()]
    cats = [("components", r"component"), ("community (label propagation)", r"label propagation"), ("bridge / participation", r"participation|bridge"),
            ("k-core (coreness)", r"coreness"), ("paths (bidirectional BFS, sampled lengths)", r"BFS|path length")]
    kg = suites.get("KnownGraphSpec", [])
    by_cat = {c: [x for x in kg if re.search(p, x)] for c, p in cats}
    # degree tests live in other suites: search every suite name list for 'degree'
    degree = [(s, x) for s, xs in suites.items() for x in xs if re.search(r"degree|researcher metrics: P, C|coauthor edges: canonical", x, re.I)]
    return dict(source=rel(log), totals=totals, suites={s: len(x) for s, x in suites.items()}, suites_total_listed=sum(len(x) for x in suites.values()),
                known_graph_spec_tests=len(kg), known_graph_by_category={c: len(v) for c, v in by_cat.items()},
                known_graph_test_names=kg, degree_tests=[dict(suite=s, test=x) for s, x in degree],
                uncategorised=[x for x in kg if not any(re.search(p, x) for _, p in cats)],
                note="Recorded run: sparkAnalytics/test, 2026-11-22 (D-36 targeted gate), not re-run in Phase 16. The full sbt check on 2026-11-23 (3279 tests, 0 failed) is the human's record; per-suite counts of that run are not recorded.")


def m1_duplicate_doi(works, coauthor, support, support_window_check: bool = True):
    """M1 check (Phase 16, m1-diagnosis.md): the same paper held as several canonical works.

    Cluster = a DOI (stripped, lower-cased; null/empty ignored) carried by >= 2 canonical works. Excess works = size - 1.
    Inflation: for each COAUTHORED_WITH row, group its supporting works by DOI cluster; a cluster with k >= 2 supporting
    works on that row contributes k - 1 excess support rows. A row is INFLATED when its excess is > 0.
    Windows come from coauthor.windowKey; the ALL line sums every row. Pure function over three DataFrames
    (works: canonicalWorkId, doi; coauthor: edgeId, windowKey; support: edgeId, workId). No expectation is hardcoded."""
    w = works[["canonicalWorkId", "doi"]].copy()
    w["d"] = w["doi"].map(lambda x: x.strip().lower() if isinstance(x, str) and x.strip() else None)
    w = w[w.d.notna()]
    grp = w.groupby("d").canonicalWorkId.apply(sorted).to_dict()
    clusters = {d: ids for d, ids in grp.items() if len(ids) >= 2}
    sizes = Counter(len(v) for v in clusters.values())
    w2c = {wid: d for d, ids in clusters.items() for wid in ids}
    res = dict(
        method="cluster = canonical works sharing one normalised DOI (>= 2); excess works = size - 1; excess support rows per COAUTHORED_WITH row = sum over DOI clusters of (supporting works in the cluster - 1)",
        canonical_works=int(len(works)), works_with_doi=int(len(w)),
        duplicate_doi_clusters=len(clusters), works_in_clusters=sum(len(v) for v in clusters.values()),
        excess_works=sum(len(v) - 1 for v in clusters.values()),
        cluster_size_histogram={str(k): v for k, v in sorted(sizes.items())},
        clusters=[dict(doi=d, size=len(ids), canonicalWorkIds=ids) for d, ids in sorted(clusters.items())])
    wk = dict(zip(coauthor.edgeId, coauthor.windowKey))
    per_edge = defaultdict(Counter)
    for e, wid in zip(support.edgeId, support.workId):
        d = w2c.get(wid)
        if d is not None and e in wk:
            per_edge[e][d] += 1
    rows_total, sup_total = Counter(coauthor.windowKey), Counter()
    for e in support.edgeId:
        if e in wk:
            sup_total[wk[e]] += 1
    infl, exc, mx = Counter(), Counter(), Counter()
    for e, c in per_edge.items():
        x = sum(v - 1 for v in c.values() if v >= 2)
        if x > 0:
            k = wk[e]
            infl[k] += 1
            exc[k] += x
            mx[k] = max(mx[k], x)
    table = {}
    for k in sorted(rows_total):
        table[k] = dict(edge_rows=int(rows_total[k]), support_rows=int(sup_total[k]), inflated_rows=int(infl[k]),
                        inflated_row_share=ratio(infl[k], rows_total[k]), excess_support_rows=int(exc[k]),
                        excess_support_share=ratio(exc[k], sup_total[k]), max_inflation=int(mx[k]))
    n_rows, n_sup = int(sum(rows_total.values())), int(sum(sup_total.values()))
    table["ALL"] = dict(edge_rows=n_rows, support_rows=n_sup, inflated_rows=int(sum(infl.values())),
                        inflated_row_share=ratio(sum(infl.values()), n_rows), excess_support_rows=int(sum(exc.values())),
                        excess_support_share=ratio(sum(exc.values()), n_sup), max_inflation=int(max(mx.values(), default=0)))
    res["coauthored_with_inflation"] = table
    return res


def run_id_from_dir(name: str) -> str:
    """'run=run_v1_<hex>' -> 'run:v1:<hex>' (the Spark run directory naming); anything else is returned unchanged."""
    m = re.match(r"^(?:run=)?run_(v\d+)_([0-9a-f]+)$", name)
    return f"run:{m.group(1)}:{m.group(2)}" if m else name


def file_index(run: Path):
    """[(relative path, size, sha256)] of every file under a run directory, sorted by path (for runs with no frozen index)."""
    return [(p.relative_to(run).as_posix(), p.stat().st_size, sha256_file(p)) for p in sorted(run.rglob("*")) if p.is_file()]


def m1_main(a):
    run = Path(a.run_dir)
    if not run.exists():
        raise SystemExit(f"run directory {rel(run)} not present")
    out = Path(a.m1_out) if a.m1_out else REPO / "experiments/eval/m1" / a.label / "raw"
    if out.exists():
        raise SystemExit(f"REFUSE: {rel(out)} already exists (raw results are never overwritten; use a new --label)")
    res = dict(check="M1 cross-source duplicate works (same DOI) and COAUTHORED_WITH inflation", label=a.label,
               run_dir_name=run.name, run_id=run_id_from_dir(run.name))
    if a.no_frozen_check:
        idx = file_index(run)
        res["run_verification"] = dict(files_indexed=len(idx), verified_against="NONE (no frozen index for this run); per-file sha256 written to run-file-index.tsv")
        idx_text = "path\tsize\tsha256\n" + "".join(f"{p}\t{s}\t{h}\n" for p, s, h in idx)
    else:
        n, bad = verify_run(run, Path(a.file_index))
        if bad:
            raise SystemExit(f"run directory differs from the frozen index: {bad[:5]}")
        res["run_verification"] = dict(files_checked=n, mismatches=[], verified_against=rel(Path(a.file_index)))
        idx_text = None
    t = dict(works=load(run, "nodes/works", ["canonicalWorkId", "doi"]),
             coauthor=load(run, "edges/coauthor", ["edgeId", "windowKey"]),
             support=load(run, "edges/coauthor_support", ["edgeId", "workId"]))
    res.update(m1_duplicate_doi(t["works"], t["coauthor"], t["support"]))
    write_json(out / "g2_m1_results.json", res)
    if idx_text is not None:
        write_text(out / "run-file-index.tsv", idx_text)
    tab = res["coauthored_with_inflation"]
    md = [f"# M1 check ({a.label}), run {res['run_id']}\n",
          f"Duplicate-DOI clusters: {res['duplicate_doi_clusters']}; works in clusters: {res['works_in_clusters']}; excess works: {res['excess_works']}; "
          f"size histogram {res['cluster_size_histogram']}\n",
          md_table(["window", "edge rows", "inflated rows", "inflated share", "support rows", "excess support rows", "excess share", "max inflation"],
                   [[k, v["edge_rows"], v["inflated_rows"], v["inflated_row_share"], v["support_rows"], v["excess_support_rows"],
                     v["excess_support_share"], v["max_inflation"]] for k, v in tab.items()])]
    write_text(out / "g2_m1_tables.md", "\n".join(md))
    print("m1: clusters", res["duplicate_doi_clusters"], "works", res["works_in_clusters"], "excess", res["excess_works"],
          "ALL inflated", tab["ALL"]["inflated_rows"], "ALL excess support", tab["ALL"]["excess_support_rows"])


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--run-dir", default=str(DEFAULT_RUN))
    ap.add_argument("--file-index", default=str(RAW / "g2_graph/spark-v2-run-file-index.tsv"))
    ap.add_argument("--test-log", default=str(RAW / "g2_graph/gate-spark.log"))
    ap.add_argument("--out", default=str(RESULTS / "g2_graph"))
    ap.add_argument("--run-id", default=RUN_ID, help="run id the edges' provenance.runId must equal (default: the frozen Spark v2 run)")
    ap.add_argument("--run-label", default="Spark v2", help="label used in the result title (default: Spark v2)")
    ap.add_argument("--stem", default="g2_graph", help="output file stem; a new run uses a NEW stem so frozen files are never overwritten")
    ap.add_argument("--index-out", help="with --no-frozen-check in full mode: per-file index to create (must not exist)")
    ap.add_argument("--m1-only", action="store_true", help="run only the M1 duplicate-DOI check; write NEW files under experiments/eval/m1/<label>/raw/ (never under results/)")
    ap.add_argument("--label", help="required with --m1-only: output directory name, for example v2-frozen or v3-n10000")
    ap.add_argument("--m1-out", help="override the M1 output directory (must not exist)")
    ap.add_argument("--no-frozen-check", action="store_true", help="the run has no frozen file index (a new run): index its files instead (--m1-only: into the m1 output dir; full mode: into --index-out)")
    a = ap.parse_args()
    if a.m1_only:
        if not a.label:
            raise SystemExit("--m1-only needs --label")
        return m1_main(a)
    out = Path(a.out)
    run_id = a.run_id
    res = dict(group=2, status="COMPLETE", run_id=run_id, label=f"REAL-DATA (LOCAL), n10000, {a.run_label}, no AWS")
    res["known_graph_tests"] = known_graph_tests(Path(a.test_log))
    run = Path(a.run_dir)
    if not run.exists():
        res["graph_checks"] = f"NOT EVALUATED: run directory {rel(run)} not present (local-only, 190 MB); per-file hashes are in raw/g2_graph/spark-v2-run-file-index.tsv"
        write_json(out / f"{a.stem}_results.json", res)
        print("g2: run dir missing; only the test counts were produced")
        return
    if a.no_frozen_check:
        if not a.index_out:
            raise SystemExit("--no-frozen-check in full mode needs --index-out")
        ip = Path(a.index_out)
        if ip.exists():
            raise SystemExit(f"REFUSE: {rel(ip)} already exists (raw files are never overwritten)")
        idx = file_index(run)
        write_text(ip, "path\tsize\tsha256\n" + "".join(f"{p}\t{sz}\t{h}\n" for p, sz, h in idx))
        res["run_verification"] = dict(files_indexed=len(idx), mismatches=[], verified_against="NONE (no earlier frozen index); the per-file index written by this run is " + rel(ip))
    else:
        n, bad = verify_run(run, Path(a.file_index))
        res["run_verification"] = dict(files_checked=n, mismatches=bad, verified_against="raw/g2_graph/spark-v2-run-file-index.tsv")
        if bad:
            raise SystemExit(f"run directory differs from the frozen index: {bad[:5]}")
    t = dict(
        researchers=load(run, "nodes/researchers", ["researcherId", "displayName", "nameVariants", "externalIds", "identityStatus", "mentionCount", "anchorKind", "anchorKey", "sourceDatasets"]),
        works=load(run, "nodes/works", ["canonicalWorkId", "title", "year"]),
        source_works=load(run, "nodes/source_works", ["workId", "canonicalWorkId", "source", "sourceRecordId"]),
        author_mentions=load(run, "nodes/author_mentions", ["mentionId", "workId", "researcherId"]),
        coauthor=load(run, "edges/coauthor", ["edgeId", "researcherA", "researcherB", "window", "windowKey", "jointPublicationCount", "firstCollaborationYear", "lastCollaborationYear", "provenance"]),
        support=load(run, "edges/coauthor_support", ["edgeId", "workId", "windowKey"]),
        authorship=load(run, "edges/authorship_records", ["workId", "researcherId", "mentionId"]),
        authored=load(run, "edges/authored", ["fromId", "toId", "edgeId"]),
        resolves_to=load(run, "edges/resolves_to", ["fromId", "toId"]),
        disagree=load(run, "identity/internal_disagreements", ["pairId", "leftId", "rightId", "outcome", "matchPath", "confidence", "researcherId"]),
        paths_results=load(run, "paths/results", ["queryId"]))
    res["table_row_counts"] = {k: int(len(v)) for k, v in t.items()}
    res["referential_integrity"] = integrity(t)
    res["duplicates"] = duplicates(t)
    res["duplicates_check_level"] = ("ID-level: every check compares identifiers (edgeId, researcher pair and window, canonicalWorkId, mentionId). "
                                     "None of them compares work content, so two canonical works that are the same paper under different "
                                     "identifiers are NOT detected here. A cross-source work-duplicate check (normalised title plus year) is NOT YET RUN.")
    res["orphans"] = orphans(t)
    res["coauthor_edge_support"] = support_rate(t)
    res["provenance_audit"] = provenance_audit(t, run_id)
    res["identity_cases"] = identity_cases(t)
    res["demo_path"] = demo_path(t)
    if a.stem != "g2_graph":  # a new run also records the M1 check; the frozen v2 default output keeps its exact shape
        res["m1_duplicate_doi"] = m1_duplicate_doi(load(run, "nodes/works", ["canonicalWorkId", "doi"]), t["coauthor"], t["support"])
    write_json(out / f"{a.stem}_results.json", res)

    md = ["# Group 2: graph correctness, %s run %s (COMPLETE)\n" % (a.run_label, run_id)]
    md.append("## Referential integrity\n\n" + md_table(["check", "rows", "violations", "rate"],
              [[k, v["rows"], v["violations"], v["violation_rate"]] for k, v in res["referential_integrity"].items()]))
    md.append("\n## Duplicates (ID-level checks only; no cross-source work-duplicate check yet)\n\n" + md_table(["check", "value"], [[k, v] for k, v in res["duplicates"].items()]))
    o = res["orphans"]
    md.append("\n## Orphans\n\n" + md_table(["check", "count"], [[k, v] for k, v in o.items() if isinstance(v, int)]) +
              "\nRates: " + "; ".join(f"{k} {v:.4f}" for k, v in o["rates"].items()) + "\n")
    s = res["coauthor_edge_support"]
    md.append("\n## Coauthor-edge support\n\n" + md_table(["metric", "value"], [[k, v] for k, v in s.items() if not isinstance(v, (list, str))]))
    pa = res["provenance_audit"]
    md.append(f"\n## Provenance audit (seed {pa['seed']}, {pa['sample_size']} edges): traced {pa['traced']}/{pa['sample_size']}, all supporting works carry a DBLP key: {pa['all_have_dblp_key']}/{pa['sample_size']}\n\n" +
              md_table(["edgeId", "window", "A", "B", "joint", "works", "DBLP keys", "traced"],
                       [[e["edgeId"], e["window"], e["researcherA"], e["researcherB"], e["jointPublicationCount"], len(e["support_works"]),
                         "; ".join(k for d in e["support_works"] for k in d["dblp_keys"]), e["traced"]] for e in pa["edges"]]))
    kg = res["known_graph_tests"]
    md.append("\n## Known small-graph tests (recorded sbt log)\n\n" + f"Totals: {kg['totals']}\n\n" +
              md_table(["category", "tests"], [[k, v] for k, v in kg["known_graph_by_category"].items()]))
    write_text(out / f"{a.stem}_tables.md", "\n".join(md))
    print("g2: ok", {k: v["violations"] for k, v in res["referential_integrity"].items()})


if __name__ == "__main__":
    main()
