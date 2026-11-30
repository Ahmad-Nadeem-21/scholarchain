"""Phase 16 v2 finalization (work order P16-V2-X6): G2 v3 comparison, G4 final label, G5 v3 and heap runs, G6 Phase 16 v2, G7 additions.

Every output goes to a NEW directory under experiments/eval/ (g2-v3, g4-final, g5-v3, g6-v2, g7-v2); nothing under
experiments/eval/results/ or experiments/eval/raw/ is touched, so the v1.1 frozen results and their SHA256SUMS still verify.
Python stdlib only; no JVM, no AWS, no model call. Reads only.

  python experiments/eval/scripts/eval_p16v2_final.py g2          # v2 vs v3 comparison (reads the two G2 result files)
  python experiments/eval/scripts/eval_p16v2_final.py g4          # G4 FINAL (as-is) label, checked against the frozen G4 result
  python experiments/eval/scripts/eval_p16v2_final.py g5-freeze   # file index (path, bytes, sha256) of the v3 evidence used; once
  python experiments/eval/scripts/eval_p16v2_final.py g5          # tables from the indexed files (re-verifies every hash first)
  python experiments/eval/scripts/eval_p16v2_final.py g6          # Phase 16 counts: regex harness + verified adjudication
  python experiments/eval/scripts/eval_p16v2_final.py g7-freeze   # log excerpts + redacted driver output; once
  python experiments/eval/scripts/eval_p16v2_final.py g7          # tables from the frozen excerpts

Raw files are append-only: a freeze command refuses to run when its target exists. Derived outputs are deterministic and
are simply regenerated.
"""
from __future__ import annotations

import json
import re
import subprocess
import sys
from collections import Counter
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from evallib import EVAL_DIR, REPO, md_table, rel, sha256_file, write_json, write_text  # noqa: E402

G2V3 = EVAL_DIR / "g2-v3"
G4F = EVAL_DIR / "g4-final"
G5V3 = EVAL_DIR / "g5-v3"
G6V2 = EVAL_DIR / "g6-v2"
G7V2 = EVAL_DIR / "g7-v2"


def die(msg):
    raise SystemExit("FAIL: " + msg)


def jload(p):
    return json.load(open(p, encoding="utf-8"))


def read_index(p: Path):
    rows = []
    for i, ln in enumerate(p.read_text(encoding="utf-8").splitlines()):
        if i == 0:
            continue
        path, size, sha = ln.split("\t")[:3]
        rows.append((path, int(size), sha))
    return rows


def verify_index(p: Path):
    """Re-hash every file named in an index (repo-relative paths). Any difference stops the run."""
    rows = read_index(p)
    for path, size, sha in rows:
        f = REPO / path
        if not f.exists() or f.stat().st_size != size or sha256_file(f) != sha:
            die(f"EVIDENCE CHANGED: {path} differs from {rel(p)}")
    return rows


def sums_lookup(sums: Path):
    """{file name: sha256} from a sha256sum-format file (`<sha> *<path>` or `<sha>  <path>`, optional ./ prefix)."""
    out = {}
    for ln in sums.read_text(encoding="utf-8").splitlines():
        if not ln.strip():
            continue
        sha, _, name = ln.partition(" ")
        name = name.lstrip(" *")
        out[name[2:] if name.startswith("./") else name] = sha
    return out


def line_with(path: Path, needle: str):
    for i, ln in enumerate(path.read_text(encoding="utf-8", errors="replace").splitlines(), 1):
        if needle in ln:
            return i
    return None


def put(path: Path, text: str, obj=None):
    write_text(path, text)
    return path


# ---------------------------------------------------------------- G2
def cmd_g2():
    v2 = jload(EVAL_DIR / "results/g2_graph/g2_graph_results.json")
    v3 = jload(G2V3 / "results/g2_graph_v3_results.json")
    m1v2 = jload(EVAL_DIR / "m1/v2-frozen/raw/g2_m1_results.json")
    m1v3 = jload(EVAL_DIR / "m1/v3-n10000-20261126T043241Z/raw/g2_m1_results.json")
    idx3 = read_index(G2V3 / "raw/v3-run-file-index.tsv")
    idxm = read_index(EVAL_DIR / "m1/v3-n10000-20261126T043241Z/raw/run-file-index.tsv")
    cross = dict(index_equals_m1_index=(idx3 == idxm), files=len(idx3),
                 m1_check_equals_frozen_m1=(v3["m1_duplicate_doi"]["coauthored_with_inflation"] == m1v3["coauthored_with_inflation"]
                                            and v3["m1_duplicate_doi"]["duplicate_doi_clusters"] == m1v3["duplicate_doi_clusters"]))
    if not (cross["index_equals_m1_index"] and cross["m1_check_equals_frozen_m1"]):
        die(f"G2 v3 cross-check failed: {cross}")
    rows = []

    def add(name, a, b, src):
        rows.append(dict(check=name, v2=a, v3=b, delta=(b - a) if isinstance(a, (int, float)) and isinstance(b, (int, float)) else None, source=src))
    for k in sorted(v3["table_row_counts"]):
        add(f"rows: {k}", v2["table_row_counts"][k], v3["table_row_counts"][k], "table_row_counts")
    for k, x in v3["referential_integrity"].items():
        tag = "INFORMATIONAL " if "INFORMATIONAL" in k else ""
        add(f"{tag}integrity violations: {k.split(' (')[0]}", v2["referential_integrity"][k]["violations"], x["violations"], "referential_integrity")
    for k, x in v3["duplicates"].items():
        if isinstance(x, (int, float)) and not isinstance(x, bool) and k in v2["duplicates"] and k != "duplicate_rate_edge_rows":
            add(f"duplicates: {k}", v2["duplicates"][k], x, "duplicates")
    add("duplicates: duplicate_rate_edge_rows", v2["duplicates"]["duplicate_rate_edge_rows"], v3["duplicates"]["duplicate_rate_edge_rows"], "duplicates")
    for k, x in v3["orphans"].items():
        if isinstance(x, int):
            add(f"orphans: {k}", v2["orphans"][k], x, "orphans")
    for k in ("edge_rows", "edges_with_ge1_verified_support", "support_rate", "edges_all_support_rows_verified", "fully_verified_rate",
              "edges_jointPublicationCount_equals_support_rows", "count_match_rate", "support_rows", "support_rows_verified"):
        add(f"support: {k}", v2["coauthor_edge_support"][k], v3["coauthor_edge_support"][k], "coauthor_edge_support")
    add("provenance audit: traced of 20", v2["provenance_audit"]["traced"], v3["provenance_audit"]["traced"], "provenance_audit (seed 16, sorted edgeId sample)")
    add("provenance audit: all supporting works carry a DBLP key, of 20", v2["provenance_audit"]["all_have_dblp_key"], v3["provenance_audit"]["all_have_dblp_key"], "provenance_audit")
    for k in ("canonical_works", "duplicate_doi_clusters", "works_in_clusters", "excess_works"):
        add(f"M1: {k}", m1v2[k], v3["m1_duplicate_doi"][k], "m1/v2-frozen vs g2_graph_v3 m1_duplicate_doi")
    for w in ("2015-2018", "2015-2023", "2019-2023", "ALL"):
        for k in ("edge_rows", "support_rows", "inflated_rows", "excess_support_rows", "excess_support_share"):
            add(f"M1 {w}: {k}", m1v2["coauthored_with_inflation"][w][k], v3["m1_duplicate_doi"]["coauthored_with_inflation"][w][k], "m1/v2-frozen vs g2_graph_v3")
    st2, st3 = v2["identity_cases"]["identityStatus_counts"], v3["identity_cases"]["identityStatus_counts"]
    for k in sorted(st3):
        add(f"identityStatus: {k}", st2.get(k), st3[k], "identity_cases")
    bfs3 = v3["demo_path"]["bfs_shortest_path_on_stored_edges"]
    bfs2 = v2["demo_path"]["bfs_shortest_path_on_stored_edges"]
    kg = v3["known_graph_tests"]
    out = dict(
        group=2, label="v2 vs v3 (er-policy-v3) graph correctness, REAL-DATA (LOCAL) n10000, no AWS",
        supersedes="Nothing is overwritten. results/g2_graph/g2_graph_results.json (Spark v2, run:v1:640666acad851b6bff49e24cb06fa7b7) stays frozen and valid for v2. These v3 files ADD the v3 run (run:v1:e4dbc0e76bf8faffed2a4588476375e5). Where the two differ, v3 is the graph of the integrated er-policy-v3 run.",
        v2_run_id=v2["run_id"], v3_run_id=v3["run_id"], v3_run_verification=v3["run_verification"], cross_checks=cross,
        rows=rows, demo_path=dict(v2=bfs2, v3=bfs3, same=(bfs2 == bfs3)),
        provenance_audit_note="The 20-edge sample is seeded (random.Random(16).sample over sorted edgeId). Because v3 has a different edge-ID set, only 2 of the 20 sampled edges are the same as in the v2 sample; the v3 audit is a fresh draw from the same procedure, rerun deterministically on the v3 Parquet.",
        provenance_audit_edges_in_common_with_v2=len({e["edgeId"] for e in v2["provenance_audit"]["edges"]} & {e["edgeId"] for e in v3["provenance_audit"]["edges"]}),
        known_graph_tests=dict(status="FROM THE LAST RECORDED RUN, NOT RERUN (no JVM in this work order, and the v3 run changed no Spark code)",
                               source=kg["source"], totals=kg["totals"], known_graph_spec_tests=kg["known_graph_spec_tests"], by_category=kg["known_graph_by_category"],
                               note=kg["note"]),
        input_files=dict(v3_results="experiments/eval/g2-v3/results/g2_graph_v3_results.json", v3_run_file_index="experiments/eval/g2-v3/raw/v3-run-file-index.tsv",
                         v2_results="experiments/eval/results/g2_graph/g2_graph_results.json", m1_v2="experiments/eval/m1/v2-frozen/raw/g2_m1_results.json",
                         m1_v3="experiments/eval/m1/v3-n10000-20261126T043241Z/raw/g2_m1_results.json"))
    write_json(G2V3 / "results/g2_v2_vs_v3.json", out)
    md = [f"# Group 2: graph correctness, v2 vs v3 (REAL-DATA LOCAL n10000)\n",
          f"v2 run {v2['run_id']} (frozen, unchanged); v3 run {v3['run_id']} (er-policy-v3, new). The v3 graph was read-only from Parquet; {len(idx3)} files, indexed with sha256 in `raw/v3-run-file-index.tsv` (identical to the M1 index of the same run: {cross['index_equals_m1_index']}). The v3 M1 figures equal the frozen M1 check ({cross['m1_check_equals_frozen_m1']}).\n",
          md_table(["check", "v2", "v3", "v3 - v2", "source"], [[r["check"], r["v2"], r["v3"], r["delta"], r["source"]] for r in rows]),
          f"\nDemo path Ian T. Foster to Yasaman Ghadar (BFS on stored edges, window 2015-2023): v2 length {bfs2['2015-2023']['length']}, v3 length {bfs3['2015-2023']['length']} via {' > '.join(bfs3['2015-2023']['names'])}; same in all windows: {bfs2 == bfs3}.\n",
          f"\nProvenance audit: 20 of 20 traced in v2 and v3; the v3 sample shares {out['provenance_audit_edges_in_common_with_v2']} edges with the v2 sample (new edge-ID set, same seeded procedure).\n",
          f"\nKnown small-graph tests: FROM THE LAST RECORDED RUN, NOT RERUN. {kg['source']}: {kg['totals']['tests']} (succeeded, failed, canceled, ignored, pending), {kg['known_graph_spec_tests']} KnownGraphSpec tests. The v3 run changed no Spark code.\n"]
    write_text(G2V3 / "results/g2_v2_vs_v3.md", "".join(md))
    print("g2: wrote g2_v2_vs_v3", len(rows), "rows")


# ---------------------------------------------------------------- G4
def cmd_g4():
    g = jload(EVAL_DIR / "results/g4_answers/g4_answers_results.json")
    spike = g["spike"]
    b = g["benchmark"]
    checks = dict(
        evidence_class_is_fixture="FIXTURE" in json.dumps(g["evidence_class"]).upper(),
        spike_is_spike_nova_v5_fix=spike["file"].endswith("spike-nova-v5-fix.json"),
        spike_questions=spike.get("calls") is not None and b["spike_questions"] == 15,
        benchmark_questions=b["questions"] == 28 and b["target"] == 30 and b["target_met"] is False,
        human_ratings_not_performed=str(g["human_ratings"]).startswith("NOT PERFORMED"))
    if not all(checks.values()):
        die(f"the frozen G4 result does not state what the label needs: {checks}")
    out = dict(
        group=4, status="FINAL (as-is)",
        supersedes="The status field of results/g4_answers/g4_answers_results.json ('PRELIMINARY'). That file is NOT edited; its numbers are unchanged and remain the numbers of record. This file adds the FINAL label requested by the human (work order P16-V2-X6, item 5).",
        label=dict(
            basis="SPIKE-BASED: the recorded Bedrock spike spike-nova-v5-fix of 2026-11-18, evidence class FIXTURE (fixture graph and vectors; no real-data vectors; not the final run)",
            spike_file=spike["file"], spike_generatedAt=spike["generatedAt"], spike_model=spike["model"], spike_calls=spike["calls"], spike_cost_usd=spike["cost_usd"],
            spike_questions=b["spike_questions"], benchmark_questions=b["questions"], benchmark_target=b["target"], benchmark_target_met=False,
            benchmark_coverage_note=f"The benchmark holds {b['questions']} of the {b['target']} target questions; the spike answered {b['spike_questions']} of those {b['questions']} ({b['not_in_spike']} were not in the spike).",
            human_ratings="NOT PERFORMED (rubric template only: experiments/eval/rubric/human-rating-rubric.md; no file under experiments/eval/ratings/)",
            not_evaluated=["identifier and numeric accuracy as separate metrics (not recorded by the spike)", "answers over real-data retrieval", "human-rated answer quality"]),
        headline=dict(plan_schema_valid=g["plan_schema_validity"], synthesis_schema_valid=g["synthesis_schema_validity"], claim_support=g["claim_support"],
                      abstention=g["abstention"], latency_ms=spike["latency_ms"]),
        checks_passed=checks, source_result="experiments/eval/results/g4_answers/g4_answers_results.json",
        source_result_sha256=sha256_file(EVAL_DIR / "results/g4_answers/g4_answers_results.json"))
    write_json(G4F / "results/g4_answers_final_label.json", out)
    h = out["headline"]
    md = ["# Group 4: answer quality, FINAL (as-is), SPIKE-BASED\n\n",
          "**Label:** spike-based (spike-nova-v5-fix, 2026-11-18, evidence class FIXTURE). Benchmark: **28 of the 30 target questions** (target not met); the spike answered 15 of the 28. **Human ratings: NOT PERFORMED** (rubric template only). Identifier and numeric accuracy: NOT EVALUATED.\n\n",
          "This file supersedes only the status word PRELIMINARY of `results/g4_answers/g4_answers_results.json`; that file and its numbers are unchanged.\n\n",
          md_table(["measure", "value"], [["plan schema valid", h["plan_schema_valid"]], ["synthesis schema valid", h["synthesis_schema_valid"]], ["claim support", h["claim_support"]], ["abstention", h["abstention"]], ["latency ms", h["latency_ms"]], ["spike calls / cost USD", f"{spike['calls']} / {spike['cost_usd']}"]])]
    write_text(G4F / "results/g4_answers_final_label.md", "".join(md))
    print("g4: wrote final label; checks", checks)


# ---------------------------------------------------------------- G5
G5_FILES = [
    "experiments/A/local-v3-n10000/raw/timings.tsv", "experiments/A/local-v3-n10000/raw/exit-codes.tsv", "experiments/A/local-v3-n10000/raw/er-summary.json",
    "experiments/A/local-v3-n10000/raw/environment.txt",
    "experiments/A/local-v3-n100000/raw/timings.tsv", "experiments/A/local-v3-n100000/raw/exit-codes.tsv", "experiments/A/local-v3-n100000/raw/er-run.log",
    "experiments/A/local-v3-n100000/raw/environment.txt",
    "experiments/A/local-v3-n100000-heap/raw/heap12g/timings.tsv", "experiments/A/local-v3-n100000-heap/raw/heap12g/exit-codes.tsv",
    "experiments/A/local-v3-n100000-heap/raw/heap12g/er-run.log", "experiments/A/local-v3-n100000-heap/raw/heap12g/environment.txt",
    "experiments/A/local-v3-n100000-heap/raw/heap20g-attempt1/timings.tsv", "experiments/A/local-v3-n100000-heap/raw/heap20g-attempt1/exit-codes.tsv",
    "experiments/A/local-v3-n100000-heap/raw/heap20g-attempt1/environment.txt",
    "experiments/A/local-v3-n100000-heap/raw/heap20g-attempt2/timings.tsv", "experiments/A/local-v3-n100000-heap/raw/heap20g-attempt2/exit-codes.tsv",
    "experiments/A/local-v3-n100000-heap/raw/heap20g-attempt2/er-run.log", "experiments/A/local-v3-n100000-heap/raw/heap20g-attempt2/environment.txt",
    "experiments/A/local-v3-n100000-heap/raw/human-timeline/timeline.txt",
    "experiments/A/local-n100000/raw/hadoop-run.log",
    "experiments/A/local-v3-n100000/scalability-finding-SF-3.md",
]


def cmd_g5_freeze():
    out = G5V3 / "raw/source-index.tsv"
    if out.exists():
        die(f"{rel(out)} exists (raw is append-only)")
    lines = ["path\tbytes\tsha256\tverified_against\n"]
    for p in G5_FILES:
        f = REPO / p
        if not f.exists():
            die(f"missing {p}")
        sha = sha256_file(f)
        sums = f.parent / "SHA256SUMS"
        va = "none (no SHA256SUMS in the directory)"
        if sums.exists():
            want = sums_lookup(sums).get(f.name)
            if want is None:
                va = f"{rel(sums)}: file not listed"
            elif want != sha:
                die(f"{p} differs from {rel(sums)}")
            else:
                va = rel(sums)
        lines.append(f"{p}\t{f.stat().st_size}\t{sha}\t{va}\n")
    write_text(out, "".join(lines))
    print("g5-freeze: indexed", len(G5_FILES), "files")


def tsv_rows(p: Path):
    r = [ln.split("\t") for ln in p.read_text(encoding="utf-8").splitlines() if ln.strip()]
    return r[0], r[1:]


def stage_times(p: Path):
    _, rows = tsv_rows(p)
    t = {}
    for name, ev, epoch, utc in rows:
        t.setdefault(name, {})[ev] = (int(epoch), utc)
    return t


def dur(t, name):
    d = t.get(name, {})
    return d["end"][0] - d["start"][0] if "start" in d and "end" in d else None


def exits(p: Path):
    _, rows = tsv_rows(p)
    return {n: e for n, e in rows}


def kv(p: Path, key: str):
    for ln in p.read_text(encoding="utf-8").splitlines():
        if ln.startswith(key + ":"):
            return ln.split(":", 1)[1].strip()
    return None


def er_log(p: Path):
    lines = p.read_text(encoding="utf-8", errors="replace").splitlines()
    oom = next((ln for ln in lines if "OutOfMemoryError" in ln), None)
    frames = [ln.strip() for ln in lines if "scholarchain.er" in ln]
    cons = next((ln for ln in frames if "consolidate" in ln), None)
    return dict(error_line=oom, lines=len(lines), stack_trace=any(ln.strip().startswith("at ") for ln in lines),
                consolidate_frame=cons, run_frame=next((ln for ln in frames if "ResolveCli$.run(" in ln), None))


def cmd_g5():
    idx = G5V3 / "raw/source-index.tsv"
    verify_index(idx)
    P = lambda s: REPO / s  # noqa: E731
    A = "experiments/A/"
    t10 = stage_times(P(A + "local-v3-n10000/raw/timings.tsv"))
    e10 = exits(P(A + "local-v3-n10000/raw/exit-codes.tsv"))
    s10 = jload(P(A + "local-v3-n10000/raw/er-summary.json"))
    v2g5 = jload(EVAL_DIR / "results/g5_perf/g5_perf_results.json")
    spark_v2_wall = v2g5["rehearsal_stage_times"]["spark-v2"]["wall_seconds"]
    stage_rows = [[n, dur(t10, n), t10[n]["start"][1], t10[n]["end"][1], e10.get(n, "(whole run: no exit row)"), A + "local-v3-n10000/raw/timings.tsv, exit-codes.tsv"]
                  for n in ("whole-run", "er-inputs", "er", "spark-v3", "m1-check")]
    runs = []

    def run(label, d, heap_cfg, stopped_by_human=False):
        base = P(A + d)
        t = stage_times(base / "timings.tsv")
        e = exits(base / "exit-codes.tsv")
        env = base / "environment.txt"
        log = er_log(base / "er-run.log") if (base / "er-run.log").exists() else None
        done = "end" in t.get("er", {})
        runs.append(dict(run=label, er_heap=heap_cfg, configuration=kv(env, "configuration") or "baseline (8g default; the environment file has no configuration line)", mem_free_kb_at_start=int(kv(env, "MemFree").split()[0]),
                         er_started=("er" in t), er_seconds=dur(t, "er"), er_exit=e.get("er", "(none recorded)"), spark_exit=e.get("spark-v3", "(none recorded)"),
                         outcome=("STOPPED BY HUMAN (host memory); no ER result" if stopped_by_human else ("FAILED: java.lang.OutOfMemoryError: Java heap space" if log and log["error_line"] and done else "see files")),
                         stack_trace=(log["stack_trace"] if log else None), failing_frame=(log["consolidate_frame"] if log else None),
                         whole_run_start=t["whole-run"]["start"][1], source=A + d))
    run("n100000 baseline (8g)", "local-v3-n100000/raw", "8g")
    run("n100000 HEAP-SENSITIVITY 12g", "local-v3-n100000-heap/raw/heap12g", "12g")
    run("n100000 HEAP-SENSITIVITY 20g attempt 1", "local-v3-n100000-heap/raw/heap20g-attempt1", "20g", True)
    run("n100000 HEAP-SENSITIVITY 20g attempt 2", "local-v3-n100000-heap/raw/heap20g-attempt2", "20g", True)
    # sanity: the baseline and 12g are the only runs with an ER end event and exit 1
    for r in runs:
        if r["er_heap"] in ("8g", "12g") and (r["er_exit"] != "1" or not r["er_seconds"]):
            die(f"unexpected ER exit for {r['run']}")
    # what is measured about the 20g attempts' progress
    a2 = er_log(P(A + "local-v3-n100000-heap/raw/heap20g-attempt2/er-run.log"))
    runs[3]["er_log_lines"] = a2["lines"]
    runs[3]["er_log_has_error"] = a2["error_line"] is not None
    if a2["error_line"]:
        die("attempt 2 er-run.log unexpectedly holds an error line")
    t_a1 = stage_times(P(A + "local-v3-n100000-heap/raw/heap20g-attempt1/timings.tsv"))
    runs[2]["er_started"] = "er" in t_a1
    cand = None
    for ln in P(A + "local-n100000/raw/hadoop-run.log").read_text(encoding="utf-8", errors="replace").splitlines():
        m = re.search(r'"MATCH_CANDIDATES_WRITTEN":\s*(\d+)', ln)
        if m:
            cand = int(m.group(1))
            break
    if cand != 5995333:
        die(f"candidate count {cand}")
    n10_cand = s10["candidates"]
    timeline = P(A + "local-v3-n100000-heap/raw/human-timeline/timeline.txt").read_text(encoding="utf-8").splitlines()
    tl = [ln for ln in timeline if "heap20g" in ln or "HEAP-SENSITIVITY" in ln or "aborted by human" in ln or "SF-1/SF-2" in ln]
    sf = [
        dict(id="SF-1", what="whole-file String read of ER input (String-size limit)", status="SUPPORTED BY INFERENCE",
             basis="The v2 attempt failed with 'UTF16 String size is 1294024187' after 50 s; v3 failed with 'Java heap space' after 426 s, and the 12g stack trace is in Resolver.consolidate, after the load returned. Not directly shown (no end-to-end read log).",
             source="experiments/A/local-v3-n100000/scalability-finding-SF-3.md (Interpretation), experiments/A/local-v3-n100000-heap/raw/heap12g/er-run.log"),
        dict(id="SF-2", what="streaming write of ER output", status="UNTESTED", basis="er-out is empty in every n100000 v3 run, so the write path never ran.",
             source="experiments/A/local-v3-n100000/raw (disk-usage-kib.txt), experiments/A/local-v3-n100000/scalability-finding-SF-3.md"),
        dict(id="SF-3", what="single-JVM ResolveCli holds all candidates in memory", status="CONFIRMED BEYOND 12 GB (measured OOM at 8g and 12g; the heap that would suffice is unknown). HUMAN DECISION: distributed or partitioned ER is OUT OF SCOPE for this project; the integrated real-data run stays at n10000.",
             basis=f"{cand:,} match candidates at n100000 against {n10_cand:,} at n10000 ({cand / n10_cand:.2f}x). Human note in the timeline: 'SF-3 confirmed beyond 12 GB; heap experiments closed'.",
             source="experiments/A/local-v3-n100000/scalability-finding-SF-3.md (Human decision), the human timeline")]
    out = dict(
        group=5, scope="ADDITIONS for er-policy-v3 (local laptop, no AWS, no EMR). Nothing in results/g5_perf is overwritten; it stays valid for the EMR scale-out, the v2 local scaling and the cost record.",
        label="REAL-DATA (LOCAL); single runs, no repeat; NOT cloud elasticity", index="experiments/eval/g5-v3/raw/source-index.tsv (every hash re-verified at analysis)",
        n10000_v3=dict(stages=[dict(stage=r[0], seconds=r[1], start_utc=r[2], end_utc=r[3], exit=r[4]) for r in stage_rows],
                       er_decisions=dict(candidates=s10["candidates"], decisions=s10["decisions"], errors=s10["errors"], inputErrors=s10["inputErrors"], policy=s10["policyVersion"], runId=s10["runId"]),
                       spark_v2_wall_s_frozen=spark_v2_wall,
                       env=dict(resource_limits=kv(P(A + "local-v3-n10000/raw/environment.txt"), "resource limits"), mem_free_kb_at_start=int(kv(P(A + "local-v3-n10000/raw/environment.txt"), "MemFree").split()[0]))),
        n100000_v3_runs=runs, candidates=dict(n100000=cand, n10000=n10_cand, ratio=cand / n10_cand, source_n100000="experiments/A/local-n100000/raw/hadoop-run.log"),
        scalability_findings=sf, human_timeline_lines_cited=tl,
        notes=["The 12g and 20g runs are HEAP-SENSITIVITY runs and are never the 8g baseline.",
               "The two 20g attempts were stopped by the human for host memory (MemFree about 10 GB, below the 20g heap). They are not failures of the code and give no 20g data point.",
               "The 12g stack trace has the heap running out in scala HashMap.growTable called from IterableOps.groupBy in Resolver$.consolidate(Resolver.scala:908), invoked from a lambda inside ResolveCli.run (ErCli.scala:188; run itself is at :183). The 8g log has no stack trace, so the phase is unknown for 8g.",
               "The timeline stamp 09:59:17Z for the 12g exit does not agree with timings.tsv (ER end 07:12:52Z); timings.tsv is used. The human's '~15.7 GB available' is not in the frozen evidence (MemFree 15,517,308 kB is).",
               "No GC log or heap dump exists; no CPU or I/O measurement was taken. Nothing here supports calling the stage memory-bound as opposed to CPU- or I/O-bound.",
               "Scale-in is still NOT MEASURED and query load is still NOT EVALUATED (results/g5_perf)."])
    write_json(G5V3 / "results/g5_perf_v3_results.json", out)
    md = ["# Group 5: performance additions for er-policy-v3 (local, REAL-DATA, no AWS)\n\n",
          "Label: laptop runs, single, no repeat, not EMR, not cloud elasticity. Source index: `raw/source-index.tsv`. `results/g5_perf/` (EMR scale-out, v2 local scaling, cost) is unchanged and still applies.\n\n",
          "## n10000, er-policy-v3 (COMPLETE, all exits 0)\n\n",
          md_table(["stage", "seconds", "start UTC", "end UTC", "exit", "source"], stage_rows),
          f"\nER decisions: {s10['decisions']:,} (candidates {s10['candidates']:,}), errors {s10['errors']}, inputErrors {s10['inputErrors']}, policy {s10['policyVersion']}. Spark v3 took {dur(t10, 'spark-v3')} s; the frozen v2 rehearsal Spark wall time was {spark_v2_wall} s (`results/g5_perf`); n10000 Spark times varied 380 to 527 s across earlier runs, so the two are not different. v2 ER time was not recorded.\n\n",
          "## n100000, er-policy-v3: ER heap runs (ER fails; Spark and the M1 check were SKIPPED)\n\n",
          md_table(["run", "configuration", "ER heap", "MemFree kB at start", "ER seconds", "ER exit", "outcome", "stack trace", "source"],
                   [[r["run"], r["configuration"], r["er_heap"], f"{r['mem_free_kb_at_start']:,}", r["er_seconds"] if r["er_seconds"] is not None else "n/a (no end event)", r["er_exit"], r["outcome"], r["stack_trace"] if r["stack_trace"] is not None else "n/a", r["source"]] for r in runs]),
          f"\nInput scale: {cand:,} match candidates at n100000 against {n10_cand:,} at n10000 ({cand / n10_cand:.2f}x); the same ER code and the 8g heap resolved the n10000 candidates in {dur(t10, 'er')} s.\n\n",
          "## Scalability findings\n\n", md_table(["id", "what", "status", "basis", "source"], [[s["id"], s["what"], s["status"], s["basis"], s["source"]] for s in sf]),
          "\n## Notes\n\n" + "".join(f"- {n}\n" for n in out["notes"])]
    write_text(G5V3 / "results/g5_perf_v3_tables.md", "".join(md))
    print("g5: wrote", len(runs), "run rows")


# ---------------------------------------------------------------- G6
def cmd_g6():
    adj_path = G6V2 / "adjudication/adjudication-v2.json"
    adj = jload(adj_path)
    snap = G6V2 / "raw/agent-runs/phase-16"
    sums = G6V2 / "raw/SHA256SUMS"
    want = sums.read_text(encoding="utf-8")
    from sums import listing  # noqa: E402
    if listing(G6V2 / "raw") != want:
        die("g6-v2/raw does not match its SHA256SUMS")
    found = {}

    def locate(e):
        f = e["file"]
        p = (REPO / f) if f.startswith("experiments/") else (snap / f)
        if not p.exists():
            die(f"adjudication file missing: {f}")
        n = line_with(p, e["must_contain"])
        if n is None:
            die(f"adjudication text not found in {f}: {e['must_contain']!r}")
        return f"{rel(p) if f.startswith('experiments/') else 'phase-16/' + f}:{n}"
    for sect in ("reviews", "repair_loops", "hook_blocks", "inaccurate_claims", "manual_interventions", "factory_notes"):
        for e in adj[sect]:
            e["cite"] = locate(e)
    for e in adj["blocked_on"]["routed_questions"]:
        e["cite"] = locate(e)
    # regex harness on the snapshot (a machine cross-check of the hand adjudication)
    hdir = G6V2 / "results/harness"
    subprocess.run([sys.executable, str(Path(__file__).resolve().parent / "eval_g6_factory.py"), "--root", str(G6V2 / "raw/agent-runs"), "--out", str(hdir)],
                   check=True, stdout=subprocess.DEVNULL)
    h = jload(hdir / "g6_factory_results.json")
    hrev = {r["file"].split("/")[-1]: r for r in h["reviews"]}
    # table rows per review file for the stated-vs-listed check
    sev_rx = re.compile(r"^\|\s*[A-Za-z]*\d+[a-z]?\s*\|\s*\**(critical|major|minor|nit|security|blocker)\**\s*\|", re.I | re.M)
    rows, disagreements = [], []
    for r in adj["reviews"]:
        txt = (snap / r["file"]).read_text(encoding="utf-8")
        tab = Counter(m.group(1).lower() for m in sev_rx.finditer(txt))
        tab_sev = {"major": tab["major"], "minor": tab["minor"], "nit": tab["nit"]}
        stated = {"major": r["major"], "minor": r["minor"], "nit": r["nit"]}
        mism = {k: (stated[k], tab_sev[k]) for k in stated if tab_sev[k] and tab_sev[k] != stated[k]}
        regex = hrev.get(r["file"], {})
        rx_ok = bool(regex.get("verdict")) and regex.get("verdict") == r["verdict"] and not regex.get("severity_reason") and (regex.get("severity") or {}).get("major", 0) == r["major"] and (regex.get("severity") or {}).get("minor", 0) == r["minor"] and (regex.get("severity") or {}).get("nit", 0) == r["nit"]
        if not rx_ok:
            disagreements.append(dict(file=r["file"], regex_verdict=regex.get("verdict"), regex_severity=regex.get("severity"), why=regex.get("reason") or regex.get("severity_reason"), adjudicated=f"{r['verdict']} {stated}"))
        if mism:
            disagreements.append(dict(file=r["file"], kind="stated vs findings-table rows (stated, rows)", detail=mism))
        rows.append(dict(id=r["id"], file=r["file"], set=r["set"], verdict=r["verdict"], critical=r["critical"], major=r["major"], minor=r["minor"], nit=r["nit"],
                         regex_agrees=rx_ok, table_rows=tab_sev, cite=r["cite"], note=r.get("note")))

    def tot(sel):
        c = Counter()
        for r in rows:
            if sel(r):
                c["review_files"] += 1
                c["approve" if r["verdict"] == "APPROVE" else "request_changes"] += 1
                for k in ("critical", "major", "minor", "nit"):
                    c[k] += r[k]
        return dict(c)
    t_v2 = tot(lambda r: r["set"] == "v2")
    t_v1 = tot(lambda r: r["set"] == "v1")
    t_all = tot(lambda r: True)
    frozen = jload(EVAL_DIR / "results/g6_factory/g6_factory_results.json")["totals"]
    comb = {k: frozen[k] + t_all.get(k, 0) for k in ("review_files", "approve", "request_changes", "critical", "major", "minor", "nit")}
    comb_note = ("Frozen phases 1 to 15 (results/g6_factory, regex lower bounds; 4 review files unparsed) plus the 15 Phase 16 review files adjudicated by hand. "
                 "The phase 1 to 15 part is a LOWER BOUND (R2 finding 4: true totals at least 25/47/222/180); the Phase 16 part is exact to the stated verdict lines.")
    loops_closed = [e for e in adj["repair_loops"] if not e.get("open")]
    hb_unique = adj["hook_blocks"]
    hb_total = sum(e["count"] for e in hb_unique)
    # v1 guard blocks in human-gate-draft double-count agent-report X1 blocks: drop the agent-report X1 entries from the sum
    hb_v1_gate = sum(e["count"] for e in hb_unique if e["id"] in ("H4", "H5", "H6", "H7", "H8"))
    hb_x1 = sum(e["count"] for e in hb_unique if e["id"] in ("H1", "H2", "H3"))
    hb_v2 = sum(e["count"] for e in hb_unique if e["id"] == "H9")
    hb_dedup = hb_v1_gate + hb_x1 + hb_v2
    claims_v1 = [e for e in adj["inaccurate_claims"] if e["set"] == "v1"]
    claims_v2 = [e for e in adj["inaccurate_claims"] if e["set"] == "v2"]
    out = dict(
        group=6, scope="PHASE 16 (v1 and v2) ADDITIONS. results/g6_factory (phases 1 to 15) stays frozen and valid for those phases.",
        snapshot=dict(dir="experiments/eval/g6-v2/raw/agent-runs/phase-16", files=len(list(snap.glob("*.md"))), sums="experiments/eval/g6-v2/raw/SHA256SUMS",
                      taken="2026-11-29 (a copy of docs/agent-runs/phase-16/*.md; later changes to the live files are not in it)"),
        method=dict(machine="eval_g6_factory.py (regex) run on the snapshot: results/harness/", hand="adjudication/adjudication-v2.json; every entry verified against a verbatim text at a recorded file:line before use",
                    adjudication_sha256=sha256_file(adj_path)),
        reviews=rows, review_totals=dict(v1_draft=t_v1, v2_reviews_03_to_15=t_v2, phase_16_all=t_all),
        combined_phases_1_to_16=dict(counts=comb, note=comb_note),
        regex_vs_adjudication_disagreements=disagreements,
        repair_iterations=dict(v2_completed=sum(1 for e in loops_closed if e["set"] == "v2"), v1_completed=sum(1 for e in loops_closed if e["set"] == "v1"),
                               v2_open=[e["id"] for e in adj["repair_loops"] if e.get("open")], loops=adj["repair_loops"],
                               definition="a repair iteration = a failed gate or a REQUEST_CHANGES or a set of human decisions, then owner repair work orders, then a review of the repair diff; counted by hand; repair-NN files do not exist in Phase 16 (0 by the file-name pattern)"),
        blocked_on=adj["blocked_on"], hook_blocks=dict(entries=hb_unique, dedup_total_file_evidenced=hb_dedup, parts=dict(v1_gate_list=hb_v1_gate, x1_agent_report=hb_x1, v2_t2=hb_v2),
                                                       entries_sum_without_dedup=hb_total, dedup_note=adj["hook_blocks_dedup_note"],
                                                       named_in_work_order_only=adj["hook_blocks_named_in_work_order_only"], this_work_order=adj["this_work_order_disclosure"]),
        inaccurate_claims=dict(v1_count=len(claims_v1), v2_count=len(claims_v2), total=len(adj["inaccurate_claims"]), entries=adj["inaccurate_claims"],
                               of_which_experiment_engineer_own_v2=["C6", "C7", "C8", "C9", "C10", "C21"], limitation="not exhaustive: only claims named as inaccurate in an archived review or gate file are listed"),
        manual_interventions=adj["manual_interventions"], factory_notes=adj["factory_notes"],
        limitations=["Phase 16 change-set agent reports are not archived in docs/agent-runs/phase-16, so BLOCKED-ON events and repair work orders inside them are visible only through the review reports.",
                     "Severity counts are the reviewers' stated counts; findings tables were compared (section regex_vs_adjudication_disagreements).",
                     "Counts of hook blocks, claims and interventions are file-evidenced lower bounds; items named only in the work order are listed separately and not counted."])
    write_json(G6V2 / "results/g6_phase16_results.json", out)
    r1 = [[r["id"], r["verdict"], r["critical"], r["major"], r["minor"], r["nit"], "yes" if r["regex_agrees"] else "NO", r["cite"]] for r in rows]
    md = ["# Group 6: agentic factory, Phase 16 (v1 draft and v2) additions\n\n",
          f"Snapshot: `experiments/eval/g6-v2/raw/agent-runs/phase-16` ({out['snapshot']['files']} files, `raw/SHA256SUMS`). Hand adjudication with verified citations: `adjudication/adjudication-v2.json`. `results/g6_factory` (phases 1 to 15) is unchanged.\n\n",
          "## Reviewer verdicts and findings, Phase 16\n\n", md_table(["review", "verdict", "critical", "major", "minor", "nit", "regex agrees", "cited at"], r1),
          "\n| set | review files | APPROVE | REQUEST_CHANGES | critical | major | minor | nit |\n|---|---|---|---|---|---|---|---|\n" +
          "".join(f"| {n} | {t['review_files']} | {t['approve']} | {t['request_changes']} | {t['critical']} | {t['major']} | {t['minor']} | {t['nit']} |\n" for n, t in (("v1 draft (R1, R2)", t_v1), ("v2, reviews 03 to 15", t_v2), ("Phase 16 all", t_all))),
          f"\nCombined phases 1 to 16: {comb} ({comb_note})\n\n",
          "Regex versus hand reading, disagreements: " + "; ".join(f"{d['file']} ({d.get('why') or d.get('kind')})" for d in disagreements) + "\n\n",
          f"## Repair iterations\n\nv2 completed: {out['repair_iterations']['v2_completed']} (open: {', '.join(out['repair_iterations']['v2_open'])}); v1 completed: {out['repair_iterations']['v1_completed']}. 0 repair-NN files in Phase 16.\n\n",
          md_table(["id", "trigger", "repair", "closed by", "cited at"], [[e["id"], e["trigger"], e["repair"], e["closed_by"], e["cite"]] for e in adj["repair_loops"]]),
          f"\n## BLOCKED-ON\n\nSTATUS: BLOCKED-ON reports in the snapshot: {adj['blocked_on']['status_reports_in_snapshot']}. {adj['blocked_on']['note']}\n\n",
          md_table(["id", "event", "cited at"], [[e["id"], e["text"], e["cite"]] for e in adj["blocked_on"]["routed_questions"]]),
          f"\n{adj['blocked_on']['human_stated_not_in_files']}\n\n## Guard hook blocks reported\n\nFile-evidenced, deduplicated: {hb_dedup} (v1 gate list {hb_v1_gate}, X1 in agent-report {hb_x1}, v2 {hb_v2}); {adj['hook_blocks_dedup_note']}\n\n",
          md_table(["id", "agent", "rule", "count", "cited at"], [[e["id"], e["agent"], e["rule"], e["count"], e["cite"]] for e in hb_unique]),
          f"\n{adj['hook_blocks_named_in_work_order_only']}\n\nThis work order: {adj['this_work_order_disclosure']}\n\n",
          f"## Inaccurate agent claims caught\n\nv1: {len(claims_v1)}; v2: {len(claims_v2)}; total {len(adj['inaccurate_claims'])} (not exhaustive).\n\n",
          md_table(["id", "set", "claim", "cited at"], [[e["id"], e["set"], e["text"], e["cite"]] for e in adj["inaccurate_claims"]]),
          "\n## Manual interventions\n\n", md_table(["id", "intervention", "cited at"], [[e["id"], e["text"], e["cite"]] for e in adj["manual_interventions"]]),
          "\n## Factory notes\n\n", md_table(["id", "note", "cited at"], [[e["id"], e["text"], e["cite"]] for e in adj["factory_notes"]])]
    write_text(G6V2 / "results/g6_phase16_tables.md", "".join(md))
    print("g6: reviews", len(rows), "v2", t_v2, "disagreements", len(disagreements))


# ---------------------------------------------------------------- G7
G7_LOGS = ["sbt-check-p16cs3.log", "sbt-check-p16cs4.log", "sbt-check-p16cs4-r2.log"]
EXCERPT_RX = re.compile(r"\*\*\* FAILED \*\*\*|Tests: succeeded|Total number of tests run|Suites: completed|TESTS? FAILED|^\[error\] |All tests passed|Run completed in|taken\.await")
SECRET_RX = re.compile(r"\b\d{12}\b|arn:aws|AKIA[0-9A-Z]{8,}|ASIA[0-9A-Z]{8,}|(?i:secret|password|bearer\s)")
USER_RX = re.compile(r"konum", re.I)


def redact(text):
    n = {"account_id_12_digits": 0, "user_name": 0}

    def a(m):
        n["account_id_12_digits"] += 1
        return "<REDACTED:ACCOUNT-ID>"

    def u(m):
        n["user_name"] += 1
        return "<USER>"
    text = re.sub(r"\b\d{12}\b", a, text)
    text = USER_RX.sub(u, text)
    return text, n


def cmd_g7_freeze():
    out = G7V2 / "raw"
    if (out / "log-sources.tsv").exists():
        die("g7-v2/raw already frozen")
    ops = REPO / ".ops"
    src_rows = ["file\tbytes\tsha256\tlines\texcerpt_lines\n"]
    red_total = Counter()
    for name in G7_LOGS:
        p = ops / name
        raw = p.read_text(encoding="utf-8", errors="replace").splitlines()
        keep = set()
        for i, ln in enumerate(raw):
            if EXCERPT_RX.search(ln):
                keep.add(i)
                if "*** FAILED ***" in ln:
                    keep.update(j for j in (i + 1, i + 2) if j < len(raw))
        body = "".join(f"{i + 1}:{raw[i]}\n" for i in sorted(keep))
        body, n = redact(body)
        red_total.update(n)
        write_text(out / f"log-excerpts/{name}.excerpt.txt", f"# excerpt of .ops/{name} (original sha256 {sha256_file(p)}); lines kept: failing-test lines (+2 following), summary lines, [error] lines, 'Run completed' lines; prefix N: is the original line number\n" + body)
        src_rows.append(f".ops/{name}\t{p.stat().st_size}\t{sha256_file(p)}\t{len(raw)}\t{len(keep)}\n")
    drv = ops / "vector-load-v2-driver.out"
    txt, n = redact(drv.read_text(encoding="utf-8", errors="replace"))
    red_total.update(n)
    write_text(out / "vector-load-v2-driver.redacted.out", txt)
    src_rows.append(f".ops/vector-load-v2-driver.out\t{drv.stat().st_size}\t{sha256_file(drv)}\t{len(drv.read_text(encoding='utf-8', errors='replace').splitlines())}\tfull file, redacted copy\n")
    for r in ("scripts/verify-raw-evidence.sh", ".gitattributes"):
        f = REPO / r
        src_rows.append(f"{r}\t{f.stat().st_size}\t{sha256_file(f)}\t{len(f.read_text(encoding='utf-8').splitlines())}\tindexed only (a working-tree file; see the repository)\n")
    bs = (REPO / "build.sbt").read_text(encoding="utf-8").splitlines()
    sso = "".join(f"{i + 1}:{ln}\n" for i, ln in enumerate(bs) if "awsSso" in ln)
    write_text(out / "build-sbt-sso-lines.txt", "# lines of build.sbt that mention awsSso / awsSsoOidc at freeze time (the file is modified in the working tree; sha256 of the whole file is in log-sources.tsv)\n" + sso)
    f = REPO / "build.sbt"
    src_rows.append(f"build.sbt\t{f.stat().st_size}\t{sha256_file(f)}\t{len(bs)}\tindexed only; working tree, uncommitted at freeze\n")
    ga = (REPO / ".gitattributes").read_text(encoding="utf-8").splitlines()
    write_text(out / "gitattributes-raw-rules.txt", "# .gitattributes lines that mention raw / evidence\n" + "".join(f"{i + 1}:{ln}\n" for i, ln in enumerate(ga) if re.search(r"raw|evidence|-text", ln)))
    write_text(out / "log-sources.tsv", "".join(src_rows))
    write_text(out / "PENDING-sbt-check-p16cs6.txt",
               "The full sbt check requested for the final state is running at freeze time (.ops/sbt-check-p16cs6.log, still being written; NOT frozen, NOT hashed, no result recorded here).\nResult: PENDING. A new versioned file under g7-v2/results/ must record it after the run ends; this directory is never edited.\n")
    note = ("Redaction at freeze: " + ", ".join(f"{k} x{v}" for k, v in sorted(red_total.items())) +
            ". Scan patterns: 12-digit numbers, arn:aws, AKIA/ASIA key prefixes, 'secret', 'password', 'bearer', and the local user name. "
            "Only the vector-load driver output needed redaction (the vector bucket name carries the 12-digit AWS account ID, which the human classed as an identifier, not a secret, in prompt decision 5; it is redacted here anyway). "
            "The sbt excerpts held no hit. The original driver output stays in .ops/ (sha256 in log-sources.tsv).\n")
    write_text(out / "REDACTION-NOTE.txt", note)
    for p in out.rglob("*"):
        if p.is_file() and SECRET_RX.search(p.read_text(encoding="utf-8", errors="replace")) and p.name not in ("REDACTION-NOTE.txt", "log-sources.tsv"):
            hits = [ln for ln in p.read_text(encoding="utf-8", errors="replace").splitlines() if SECRET_RX.search(ln)]
            print("g7-freeze NOTE: pattern hit in", rel(p), "lines:", len(hits), "(reviewed below)")
            for h in hits[:5]:
                print("   ", h[:160])
    print("g7-freeze: done;", dict(red_total))


def parse_excerpt(p: Path):
    runs, cur = [], {}
    fails, names = [], []
    for ln in p.read_text(encoding="utf-8").splitlines():
        if ln.startswith("#"):
            continue
        n, _, text = ln.partition(":")
        m = re.search(r"Total number of tests run: (\d+)", text)
        if m:
            cur = dict(line=int(n), run=int(m.group(1)))
            runs.append(cur)
        m = re.search(r"Suites: completed (\d+), aborted (\d+)", text)
        if m and cur is not None:
            cur["suites"] = int(m.group(1))
        m = re.search(r"Tests: succeeded (\d+), failed (\d+), canceled (\d+)", text)
        if m and cur is not None:
            cur.update(succeeded=int(m.group(1)), failed=int(m.group(2)), canceled=int(m.group(3)))
        if "*** FAILED ***" in text:
            fails.append(f"{n}:{text.strip()[:200]}")
        m = re.match(r"\[error\] \t(\S+)$", text)
        if m:
            names.append(m.group(1))
    total = next((t for t in (re.search(r"Total time: (\d+) s \(([\d:.]+)\), completed (.+)$", ln.partition(':')[2]) for ln in p.read_text(encoding='utf-8').splitlines()) if t), None)
    result = [ln.partition(":")[2] for ln in p.read_text(encoding="utf-8").splitlines() if "TestsFailedException" in ln]
    first = fails and fails[0]
    awaits = [ln.partition(":")[2].strip()[:200] for ln in p.read_text(encoding="utf-8").splitlines() if "taken.await" in ln]
    return dict(module_runs=runs, failed_test_lines=fails, failed_suites=names, sbt_error=result, total_time=None if total is None else dict(seconds=int(total.group(1)), hms=total.group(2), completed=total.group(3)), await_lines=awaits)


def cmd_g7():
    raw = G7V2 / "raw"
    from sums import listing  # noqa: E402
    if listing(raw) != (raw / "SHA256SUMS").read_text(encoding="utf-8"):
        die("g7-v2/raw does not match its SHA256SUMS")
    runs = {n: parse_excerpt(raw / f"log-excerpts/{n}.excerpt.txt") for n in G7_LOGS}
    src = {r[0]: r for r in (ln.split("\t") for ln in (raw / "log-sources.tsv").read_text(encoding="utf-8").splitlines()[1:])}
    drv = (raw / "vector-load-v2-driver.redacted.out").read_text(encoding="utf-8").splitlines()
    fail_line = drv[-1]
    first_get = next((i for i, ln in enumerate(drv) if "GetIndex" in ln), None)
    if "SdkClientException" not in fail_line or "client-side" not in fail_line:
        die("driver output does not end with the client-side GetIndex failure")
    spent = next((ln for ln in drv if "spend ledger=" in ln), "")
    m_rec = re.search(r"recordedUsd=([\d.]+)", spent)
    inc = [
        dict(id="G7-1", what="Full sbt check failed in crossModuleTests (2026-11-27)", log=".ops/sbt-check-p16cs3.log", result=runs["sbt-check-p16cs3.log"],
             failing_suites=runs["sbt-check-p16cs3.log"]["failed_suites"],
             detail="Phase13LoaderPinsContractSpec 3 failed tests (seven-mains pin, LocalVectorLoadMain direct System.out/exit, vectorBucket in log lines) and ServicesRouteBoundaryContractSpec 3 failed tests (justified-import list, rag.offline internals, executor type names): 6 failed in all.",
             cause="The change set was approved after per-module tests only; crossModuleTests was not in the orchestrator's work orders (factory note N-a).",
             repair="P16-V2-S4, R4, SV3, T1 (S4 routes exits through LoaderOut.terminate and removes the bucket from log lines; R4 adds the public rag.offline.api package; SV3 makes services import only that; T1 updates the pins with justifications and adds a planted control). Reported counts after repair: crossModuleTests 1960/1960, services 227, storage 1824, rag 868.",
             cites=["docs/agent-runs/phase-16/review-report-10.md (Trigger, Repairs, Reported counts)"], gate="repaired; review-10 APPROVE"),
        dict(id="G7-2", what="QuerySpec '504 TIMEOUT ...' failure in two full sbt checks and an isolated run (FRAGILE, not a regression)", log=".ops/sbt-check-p16cs4.log and .ops/sbt-check-p16cs4-r2.log",
             result={"sbt-check-p16cs4.log": runs["sbt-check-p16cs4.log"], "sbt-check-p16cs4-r2.log": runs["sbt-check-p16cs4-r2.log"]},
             failing_suites=sorted(set(runs["sbt-check-p16cs4.log"]["failed_suites"] + runs["sbt-check-p16cs4-r2.log"]["failed_suites"])),
             detail="services: 229 run, 228 succeeded, 1 failed in both logs; failure line 'taken.await(10s) was false the server never took a deadline'; the failing test took 10 s (the await guard). In the r2 log every other module passed.",
             cause="Test fragility: the JDK HttpClient can hold back request headers until the first body chunk, and the test's body stream blocked on a latch the server releases after parsing headers (mechanism not confirmed in the JDK source). `git log 0833beb^..HEAD -- modules/services` shows only additive changes; no run-bisect was possible (git worktree refused for agents).",
             repair="P16-V2-SV5: test-only fix in QuerySpec.scala (raw-socket post: headers, await taken, advance the clock 400 ms, then body) plus a counter-test 'no 504 when the request deadline is not used up'. No production code changed; the assertions are unchanged. Verification: QuerySpec 5 x 15/15 (service-engineer) and 10 x 15/15 (test-engineer), services/test 3 x 230/230 each, crossModuleTests 1960/1960. Neither agent reproduced the original failure.",
             cites=["docs/agent-runs/phase-16/review-report-12.md", ".ops/sbt-check-p16cs4.log:1553", ".ops/sbt-check-p16cs4-r2.log:8252"], gate="repaired; review-12 APPROVE (the verdict FRAGILE is service-engineer's diagnosis)"),
        dict(id="G7-3", what="SSO-classpath incident: vector load attempt 1 exit 5 at the first GetIndex", log=".ops/vector-load-v2-driver.out (redacted copy frozen)",
             result=dict(last_line=fail_line, plan_lines_before_failure=first_get, spend_ledger_line=spent, recorded_usd=(float(m_rec.group(1)) if m_rec else None)),
             detail="`SdkClientException`, status none, code 'client-side', at the first S3 Vectors GetIndex on the first index (researcher-profile-v1-dev-bounded). Exit code 5 is recorded in review-report-13.md and the work order, not in the driver file. The failure came before any AWS spend (review-13; the ledger line shows recordedUsd=0.000000 and existing=false).",
             cause="The exported storage Runtime classpath had no awssdk sso or ssooidc jars, so the Java SDK could not resolve the SSO profile.",
             repair="P16-V2-B3 (build-engineer): awsSso and awsSsoOidc at Versions.awsSdk (2.55.8), % Runtime, in storage and services (build.sbt lines in raw/build-sbt-sso-lines.txt); P16-V2-S5 (storage-engineer): QuotaLock OS region lock (a stale titan-quota.lock cannot block the next run) and the client-side cause chain printed with redaction. Gates after repair: storage 1831/0, services 230/0 (first run one async 503 timing flake, rerun 230/230), crossModuleTests 1960/0, verifyServicesAssembly OK.",
             cites=["docs/agent-runs/phase-16/review-report-13.md", "docs/agent-runs/phase-16/review-report-14.md (decisions 1 to 4, P16-V2-S6/SV6/T3)"], gate="repaired; review-13 APPROVE, review-14 APPROVE conditional on gates; attempt 2 is a live run in progress and is NOT frozen"),
        dict(id="G7-4", what="Raw-evidence byte-exactness (SF: CRLF normalization could change committed evidence bytes)", log="scripts/verify-raw-evidence.sh, .gitattributes",
             result=dict(gitattributes_rules=(raw / "gitattributes-raw-rules.txt").read_text(encoding="utf-8").splitlines()[1:], files=[src["scripts/verify-raw-evidence.sh"][:3], src[".gitattributes"][:3]]),
             detail="`.gitattributes` marks `**/raw/**` as `-text -eol` (last rules, so they override the text/eol rules above); scripts/verify-raw-evidence.sh runs `sha256sum -c` on every tracked SHA256SUMS* file in the file's own directory, optionally on a fresh clone (`--clone`, `--autocrlf-true`). A line-ending change in a committed blob shows up as FAILED.",
             cause="Committed raw evidence could be checked out with different bytes under core.autocrlf (found in change set 2).", repair="Commit 0833beb: .gitattributes rules, renormalization, the verify script. The new Phase 16 v2 raw directories are covered by the same rule (their path contains /raw/).",
             cites=["git commit 0833beb", "docs/agent-runs/phase-16/review-report-04.md (verify-raw-evidence.sh verified)"], gate="repaired; review-04 APPROVE"),
    ]
    out = dict(group=7, scope="PHASE 16 v2 ADDITIONS. results/g7_repro stays frozen and valid for the Phase 14 and 15 reproducibility record.",
               frozen_inputs="experiments/eval/g7-v2/raw (excerpts and a redacted driver copy; original sha256 in raw/log-sources.tsv)",
               incidents=inc, log_sources={k: dict(bytes=int(v[1]), sha256=v[2], lines=int(v[3])) for k, v in src.items()},
               current_full_sbt_check=dict(status="PENDING", log=".ops/sbt-check-p16cs6.log (most recent log; still being written at freeze, not hashed, identity not confirmed by the work order)", tests_run=None, tests_failed=None, result=None,
                                           fill_in="a new versioned file under g7-v2/results/ after the human's run ends; this placeholder is not edited"),
               earlier_full_check_records=dict(phase15_2026_11_23="3279 tests, 0 failed (human record, results/g7_repro)",
                                               change_set_2="'sbt check green (QuerySpec 504 flake on first run, isolated rerun PASS, full rerun green)' per the commit message of 0833beb (human record; its log is not in the frozen excerpts)"),
               limitations=["Excerpts keep failing-test lines, summary lines and [error] lines only, not the logs; the originals stay in .ops/ (gitignored, local) and are pinned by sha256.",
                            "Per-module test counts in the excerpts are in log order and carry no module name; the module is attributed by the failing suite names and by the review reports' own counts.",
                            "Exit code 5 of vector-load attempt 1 is not in any frozen file; it is stated in review-report-13.md and the work order.",
                            "A pass count cannot tell a pass from a canceled test: each 'canceled 1' in the excerpts is the pre-existing NoLabelLeakageSpec symlink test on Windows (review-04)."])
    write_json(G7V2 / "results/g7_v2_results.json", out)
    rows = []
    for n in G7_LOGS:
        r = runs[n]
        fl = sum(m.get("failed", 0) for m in r["module_runs"])
        rows.append([n, src[".ops/" + n][2][:12], len(r["module_runs"]), " ".join(f"{m.get('run')}/{m.get('failed')}" for m in r["module_runs"]), fl, ", ".join(r["failed_suites"]) or "none", (r["total_time"] or {}).get("completed", "n/a"), "; ".join(r["sbt_error"])[:90]])
    md = ["# Group 7: reproducibility, Phase 16 v2 additions\n\n", "Frozen inputs: `experiments/eval/g7-v2/raw` (`SHA256SUMS`). `results/g7_repro` is unchanged.\n\n",
          "## Full sbt check runs with failures (from the frozen excerpts)\n\n",
          md_table(["log", "original sha256 (12)", "test blocks", "tests run/failed per block, in log order", "failed (sum)", "failed suites", "sbt completed", "sbt error"], rows),
          "\nEach block is one 'Total number of tests run' summary in the log. Blocks carry no module name in the log; the module is attributed by the failing suite names and the review reports.\n\n",
          "## Incidents, causes and repairs\n\n"]
    for i in inc:
        md.append(f"### {i['id']}: {i['what']}\n\n- Evidence: {i['log']}; cites: {'; '.join(i['cites'])}\n- Measured: {i['detail']}\n- Cause: {i['cause']}\n- Repair: {i['repair']}\n- Gate: {i['gate']}\n\n")
    md.append("## Current full sbt check\n\n**PENDING** (placeholder, not edited). Log: `.ops/sbt-check-p16cs6.log` (still being written at freeze). Tests run: n/a. Failed: n/a. A new versioned file records the result after the run ends.\n")
    write_text(G7V2 / "results/g7_v2_tables.md", "".join(md))
    print("g7: wrote", {n: [(m.get('run'), m.get('failed')) for m in runs[n]['module_runs']] for n in G7_LOGS})


CMDS = {"g2": cmd_g2, "g4": cmd_g4, "g5-freeze": cmd_g5_freeze, "g5": cmd_g5, "g6": cmd_g6, "g7-freeze": cmd_g7_freeze, "g7": cmd_g7}

if __name__ == "__main__":
    if len(sys.argv) != 2 or sys.argv[1] not in CMDS:
        raise SystemExit(__doc__)
    CMDS[sys.argv[1]]()
