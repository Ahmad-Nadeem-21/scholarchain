"""Group 5: performance and elasticity. COMPLETE (with named gaps).

Recomputes every figure from committed immutable raw files. Each input is verified against the sha256 in
raw/POINTERS.tsv first (a mismatch aborts: the evidence changed after the freeze).
No query-load numbers exist (no load test ran); this is stated in the output, not estimated.
No AWS call, no model call.
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from evallib import RAW, REPO, RESULTS, USED_POINTERS, grep_line, md_table, ratio, sha256_file, write_json, write_text  # noqa: E402

EMR = "experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw"
LR = "experiments/A/raw/LOCAL-REHEARSAL"
N100 = "experiments/A/local-n100000/raw"
S2 = "experiments/exp-s2-scaling/runs/exp-s2-scaling-ee492b089463-20261121T074204Z/results.md"
DECISIONS = "docs/agent-runs/phase-15/decisions.md"


def pointers():
    out = {}
    for i, line in enumerate(open(RAW / "POINTERS.tsv", encoding="utf-8")):
        if i == 0:
            continue
        pid, g, path, size, sha, note = line.rstrip("\n").split("\t")
        out[path] = sha
    return out


PTR = pointers()
USED = USED_POINTERS  # pointer paths whose sha256 was verified and whose content was read in this process


def P(rel: str) -> Path:
    """Return the repository path of a pointer input after verifying its sha256 against raw/POINTERS.tsv."""
    p = REPO / rel
    if rel not in PTR:
        raise SystemExit(f"input not frozen in POINTERS.tsv: {rel}")
    if sha256_file(p) != PTR[rel]:
        raise SystemExit(f"EVIDENCE CHANGED since freeze: {rel}")
    USED.add(rel)
    return p


def cite(path: str, pat: str, start: int = 1):
    """'file:line' of the first matching line of a verified pointer file, plus the line text; (None, None) if absent."""
    n, text = grep_line(P(path), pat, start)
    return (None, None) if n is None else (f"{path}:{n}", text)


def distinct_path(series_):
    out = []
    for _, v in series_:
        v = int(v) if float(v).is_integer() else v
        if not out or v != out[-1]:
            out.append(v)
    return out


def exec_failures(lines, path: str):
    """Pure parser of the session timeline: every 'EMR exec FAILED after <n>s' line as {at, seconds, cite=path:line}."""
    out = []
    for i, ln in enumerate(lines, 1):
        m = re.match(r"(\S+) EMR exec FAILED after (\d+)\s*s\b", ln)
        if m:
            out.append(dict(at=m.group(1), seconds=int(m.group(2)), cite=f"{path}:{i}"))
    return out


def parse_cost_line(line: str):
    """Pure parser of the human-entered 'cost check' timeline line: session cap and recorded gross / ceiling (None when absent)."""
    cap = re.search(r"\(cap (\d+(?:\.\d+)?)\)", line)
    gross = re.search(r"gross ~(\d+(?:\.\d+)?) \(ceiling (\d+(?:\.\d+)?)\)", line)
    return dict(cap=None if not cap else float(cap.group(1)), gross=None if not gross else float(gross.group(1)),
                ceiling=None if not gross else float(gross.group(2)))


def ts(s: str) -> datetime:
    return datetime.fromisoformat(s)


def series(name: str):
    d = json.load(open(P(f"{EMR}/S1/cw-emr-H-{name}.json"), encoding="utf-8"))
    return sorted((ts(x["Timestamp"]), x["Maximum"]) for x in d["Datapoints"])


def first_change(s, pred):
    for t, v in s:
        if pred(v):
            return t, v
    return None, None


def emr_scale():
    run, req, pend, alloc = (series(n) for n in ("CoreNodesRunning", "CoreNodesRequested", "ContainerPending", "ContainerAllocated"))
    hm = lambda t: t.strftime("%H:%M") if t else None
    peak = max(pend, key=lambda x: x[1])
    t_pend, v_pend = first_change(pend, lambda v: v > 0)
    t_req4, _ = first_change(req, lambda v: v >= 4)
    t_run3, _ = first_change(run, lambda v: v >= 3)
    t_run4, _ = first_change(run, lambda v: v >= 4)
    # scale-in: first time Requested falls after reaching 4; and whether Running ever falls below its running max
    after4 = [(t, v) for t, v in req if t_req4 and t > t_req4]
    t_req_down, _ = first_change(after4, lambda v: v < 4)
    runmax, drop = 0, None
    for t, v in run:
        if v < runmax and drop is None:
            drop = (hm(t), v)
        runmax = max(runmax, v)
    t_pend0 = next((t for t, v in pend if t_pend and t > peak[0] and v == 0), None)
    steps = json.load(open(P(f"{EMR}/S1/emr-H-steps.json"), encoding="utf-8"))["Steps"]
    st = {}
    for s in steps:
        tl = s["Status"]["Timeline"]
        a, b = ts(tl["StartDateTime"]), ts(tl["EndDateTime"])
        st[s["Name"]] = dict(state=s["Status"]["State"], start=tl["StartDateTime"], end=tl["EndDateTime"], seconds=(b - a).total_seconds())
    cl = json.load(open(P(f"{EMR}/S1/emr-H-describe.json"), encoding="utf-8"))["Cluster"]
    tl = cl["Status"]["Timeline"]
    env = dict(l.strip().split("=", 1) for l in open(P(f"{EMR}/dev/pipeline-dev-c88028a22be4-20261123T052749Z/pipeline-evidence.env"), encoding="utf-8") if "=" in l)
    ex_s = (ts(env["stopped"]) - ts(env["started"])).total_seconds()
    # Polling-elapsed seconds are not stored in any structured file; they are parsed from the session timeline (frozen pointer).
    tlp = f"{EMR}/S1/timeline.txt"
    fails = exec_failures(P(tlp).read_text(encoding="utf-8").splitlines(), tlp)
    # The failure line that belongs to THIS execution is the one nearest to its stop stamp (and within 10 minutes of it).
    near = min(fails, key=lambda f: abs((ts(f["at"]) - ts(env["stopped"])).total_seconds()), default=None)
    final_fail = near if near is not None and abs((ts(near["at"]) - ts(env["stopped"])).total_seconds()) <= 600 else None
    d1, d1text = cite(DECISIONS, r"1661\.6 s Step Functions")
    run_path, req_path = distinct_path(run), distinct_path(req)
    return dict(
        label="REAL-DATA (EMR), Hadoop step only, execution FAILED at the ER step",
        datapoints=dict(running=len(run), requested=len(req), pending=len(pend), allocated=len(alloc), period_seconds=60, statistic="Maximum", utc_offset="-06:00"),
        container_pending=dict(first_above_zero=hm(t_pend), first_value=v_pend, peak=peak[1], peak_at=hm(peak[0]), first_zero_after_peak=hm(t_pend0)),
        core_nodes_requested=dict(first_at_4=hm(t_req4), first_decrease_after_4=hm(t_req_down)),
        core_nodes_running=dict(first_at_3=hm(t_run3), first_at_4=hm(t_run4), max=max(v for _, v in run), first_decrease=drop,
                                last_datapoint=hm(run[-1][0]), last_value=run[-1][1]),
        core_nodes_running_distinct_values=run_path, core_nodes_requested_distinct_values=req_path,
        scale_out=(f"MEASURED (Running {' -> '.join(map(str, run_path))} driven by ContainerPending, Requested {' -> '.join(map(str, req_path))}; "
                   f"values computed from the CloudWatch series, driver attribution is an interpretation)") if (t_run4 and t_run3) else "NOT OBSERVED",
        scale_in="NOT MEASURED: CoreNodesRunning never decreased in the exported window" if drop is None else f"OBSERVED: running fell to {drop}",
        scale_in_request_observed=(t_req_down is not None),
        request_to_running_lag_seconds=None if not (t_req4 and t_run4) else (t_run4 - t_req4).total_seconds(),
        hadoop_step_seconds=st.get("hadoop-n10000", {}).get("seconds"), steps=st,
        cluster=dict(state=cl["Status"]["State"], created=tl["CreationDateTime"], ready=tl["ReadyDateTime"], ended=tl["EndDateTime"],
                     normalized_instance_hours=cl.get("NormalizedInstanceHours"),
                     provisioning_seconds=(ts(tl["ReadyDateTime"]) - ts(tl["CreationDateTime"])).total_seconds()),
        execution=dict(status=env["status"], error=env["error"], started=env["started"], stopped=env["stopped"], seconds_from_stamps=ex_s,
                       polling_elapsed_seconds_recorded=None if final_fail is None else final_fail["seconds"],
                       polling_elapsed_source=("NOT FOUND in timeline.txt" if final_fail is None else f"as recorded ({final_fail['cite']}): run-experiment polling elapsed"),
                       note=f"{ex_s} s = Step Functions start to stop stamps in pipeline-evidence.env (computed); the polling value is as recorded. Both values are reported per the human decision at {d1}"),
        gate="PARTIALLY MET: one scale-out measured, no scale-in of running nodes measured",
        limits=["single run, n10000, Hadoop-triggered (not Spark)", "60 s resolution, statistic Maximum", "export ends 23:53, before the recorded end (23:55:13)",
                "no fixed-size comparison, so no speed-up claim"])


def parse_hadoop(path: Path):
    lines = path.read_text(encoding="utf-8", errors="replace").splitlines()
    body, on = [], False
    for ln in lines:
        t = re.sub(r"^\[info\] ?", "", ln)
        if not on and t.strip() == "[":
            on = True
        if on:
            body.append(t)
            if t.strip() == "]":
                break
    stages = json.loads("\n".join(body))
    m = next((re.search(r"CLI-RESULT exit=(\d+) argc=\d+ elapsedMs=(\d+)", ln) for ln in lines if "CLI-RESULT" in ln), None)
    return {s["job"]: s["counters"] for s in stages}, (int(m.group(2)) if m else None), (int(m.group(1)) if m else None)


def tsv(path: Path):
    rows = [l.rstrip("\n").split("\t") for l in open(path, encoding="utf-8") if l.strip()]
    return rows


def local_scaling():
    c10, ms10, ex10 = parse_hadoop(P(f"{LR}/hadoop/hadoop-run.log"))
    c100, ms100, ex100 = parse_hadoop(P(f"{N100}/hadoop-run.log"))
    key = [("dblp-extract", "INPUT_RECORDS"), ("dblp-extract", "MENTIONS_WRITTEN"), ("source-normalize", "INPUT_RECORDS"), ("source-normalize", "MENTIONS_WRITTEN"),
           ("source-normalize", "PROFILES_WRITTEN"), ("identifier-keys", "INPUT_RECORDS"), ("blocking", "BLOCKS_WRITTEN"), ("blocking", "OVERSIZE_BLOCKS"),
           ("match-candidates", "MATCH_CANDIDATES_WRITTEN"), ("team-pairs", "TEAMS_WRITTEN"), ("team-pairs", "PAIRS_WRITTEN"), ("team-pairs", "OVERSIZE_AUTHOR_TEAMS")]
    rows = []
    for j, c in key:
        a, b = c10[j].get(c), c100[j].get(c)
        rows.append(dict(stage=j, counter=c, n10000=a, n100000=b, ratio=ratio(b, a) if a else None))
    tm = {(r[0], r[1]): int(r[2]) for r in tsv(P(f"{N100}/timings.tsv"))[1:]}
    ex = {r[0]: r[1] for r in tsv(P(f"{N100}/exit-codes.tsv"))[1:]}
    mt = [(r[0].split("/")[0], float(r[1])) for r in tsv(P(f"{N100}/hadoop-stage-success-mtimes.tsv"))]
    prev, stage_s = tm[("hadoop", "start")], {}
    for name, ep in mt:
        stage_s[name] = round(ep - prev, 1)
        prev = ep
    er_log = P(f"{N100}/er-run.log").read_text(encoding="utf-8", errors="replace")
    oom = re.search(r"java\.lang\.OutOfMemoryError: [^\r\n]*", er_log)
    return dict(
        label="REAL-DATA (LOCAL), Windows laptop, LocalJobRunner, no AWS; NOT cloud elasticity",
        hadoop_cli_elapsed_ms=dict(n10000=ms10, n100000=ms100, ratio=ratio(ms100, ms10), exit=dict(n10000=ex10, n100000=ex100)),
        counters=rows,
        n100000_stage_seconds_from_mtimes=stage_s,
        n10000_stage_seconds="NOT RECORDED in committed evidence (the README of experiments/A/local-n100000/comparison.md derives them from local _SUCCESS mtimes that are not committed)",
        n100000_wall_seconds=dict(whole_run=tm[("whole-run", "end")] - tm[("whole-run", "start")], hadoop=tm[("hadoop", "end")] - tm[("hadoop", "start")],
                                  er_until_failure=tm[("er", "end")] - tm[("er", "start")]),
        exit_codes_n100000=ex,
        er_n100000=dict(status="FAILED", exit=ex.get("er"), error=oom.group(0) if oom else None,
                        finding="SF-1: whole-file read into one JVM String; see experiments/A/local-n100000/scalability-finding-SF-1.md"),
        spark_n100000="SKIPPED because ER failed (exit-codes.tsv)",
        corrections=[
            f"D-41 report said the test marker was older than 9 Hadoop/Spark files (BLOCKED-ON evidence); D-42 records that this was false as of 2026-11-24 00:20 local: verify-tests-ran.sh --check returned FRESH after the full sbt check of 2026-11-23 (as recorded, {cite(DECISIONS, r'^## D-42')[0]} to {cite(DECISIONS, r'^Orchestrator note .*re-checked 2026-11-24')[0]})",
            f"D-43 item 2: n30000 NOT run (SF-2 predicts the ER write exceeds the JVM String limit); experiments/A/local-n30000/ is prepared, not run (as recorded, {cite(DECISIONS, r'^\(2\) n30000: NOT run')[0]})"])


def rehearsal_times():
    out = {}
    for name, d, a, b in (("spark-v1", "spark-v1", "spark-start.txt", "spark-end.txt"),
                          ("spark-template-rerun", "spark-template-rerun", "spark-template-start.txt", "spark-template-end.txt"),
                          ("spark-v2", "spark-v2", "spark-v2-start.txt", "spark-v2-end.txt")):
        s = int(P(f"{LR}/{d}/{a}").read_text().strip())
        e = int(P(f"{LR}/{d}/{b}").read_text().strip())
        stats = json.load(open(P(f"{LR}/{d}/run/run-stats.json"), encoding="utf-8"))
        out[name] = dict(wall_seconds=e - s, elapsed_ms_at_stats_write=stats["elapsedMsAtWrite"], sum_stage_duration_ms=stats["stageDurations"]["sumStageDurationMs"],
                         spark_stages=stats["stageDurations"]["stages"], runId=stats["runId"])
    c10, ms10, _ = parse_hadoop(P(f"{LR}/hadoop/hadoop-run.log"))
    out["hadoop-six-stages"] = dict(cli_elapsed_ms=ms10)
    probe = json.load(open(RAW / "g1_er/real-n10000/gold-overlap-probe.json", encoding="utf-8"))
    out["entity-resolution"] = dict(wall_time="NOT RECORDED (no start time captured; README says so)",
                                    decisions=probe["decision_rows_scanned"], decisions_source="raw/g1_er/real-n10000/gold-overlap-probe.json decision_rows_scanned (rows of the 861 MB decisions file, line count at freeze)")
    out["note"] = "local[4], -Xmx8g, noisy laptop wall times; not comparable with EMR."
    return out


def cost():
    tlp = f"{EMR}/S1/timeline.txt"
    tl = P(tlp).read_text(encoding="utf-8").splitlines()
    n_line = next(i for i, l in enumerate(tl, 1) if "cost check" in l)
    line = tl[n_line - 1]
    pc = parse_cost_line(line)
    cap, gross = pc["cap"], pc["gross"]
    first = next(((i, re.match(r"(\S+) (?:\S+ )?EMR execution FAILED after (\d+)\s*s", l)) for i, l in enumerate(tl, 1)
                  if re.match(r"(\S+) (?:\S+ )?EMR execution FAILED after (\d+)\s*s", l)), None)
    rr = dict(l.strip().split("=", 1) for l in open(P(f"{EMR}/dev/experiments/exp-a-emr-c88028a22be4-20261123T052728Z/run-record.env"), encoding="utf-8") if "=" in l)
    ceil_cite, _ = cite(DECISIONS, r"Ceiling = 30\.06 gross")
    return dict(
        final_run_recorded_note=line, final_run_recorded_note_source=f"as recorded ({tlp}:{n_line})",
        approved_bound_usd=float(rr["limit_estimated_cost_usd"]),
        session_cap_usd_per_note=cap, session_cap_source=f"parsed from {tlp}:{n_line} '(cap ...)'",
        recorded_gross_usd=gross, recorded_ceiling_usd=pc["ceiling"],
        status="AS RECORDED, human-entered note; not a billing export. No billing file is frozen.",
        local_runs_cost="no AWS call (REAL-DATA LOCAL); marginal cost 0 as recorded in the rehearsal README",
        ceiling_note=f"as recorded ({ceil_cite}): instructor exception, ceiling 30.06 gross = baseline 27.06 + USD 3. docs/agents.md A-3 states a USD 25 project total and a USD 22 hard stop; the recorded gross (~{'' if gross is None else gross}) is above both A-3 figures and inside the instructor's exception. See discrepancies.",
        first_emr_attempt_2026_11_21=None if not first else dict(
            seconds_recorded=int(first[1].group(2)), source=f"as recorded ({tlp}:{first[0]})",
            note="FAILED (MainClass argv defect per the next timeline line); cost not recorded in the frozen files"))


def s2_observation():
    """The ECS no-load observation (exp-s2-scaling): sample counts and per-service desired/running/pending parsed from the
    frozen results.md (pointer P030)."""
    return parse_s2(P(S2).read_text(encoding="utf-8").splitlines(), S2)


def parse_s2(lines, path: str):
    """Pure parser of the exp-s2-scaling results.md tables."""
    out = dict(source=path)
    for i, ln in enumerate(lines, 1):
        m = re.match(r"\|\s*Designed samples\s*\|\s*\*\*(\d+)\*\*", ln)
        if m:
            out["designed_samples"], out["designed_samples_source"] = int(m.group(1)), f"{path}:{i}"
        m = re.match(r"\|\s*Captured samples\s*\|\s*\*\*(\d+)\*\*", ln)
        if m:
            out["captured_samples"], out["captured_samples_source"] = int(m.group(1)), f"{path}:{i}"
        m = re.match(r"\|\s*scholarchain-dev-bounded-([a-z-]+)\s*\|\s*(\d+) / (\d+) / (\d+)\s*\|", ln)
        if m:
            out.setdefault("services_desired_running_pending", {})[m.group(1)] = dict(desired=int(m.group(2)), running=int(m.group(3)), pending=int(m.group(4)), source=f"{path}:{i}")
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=str(RESULTS / "g5_perf"))
    a = ap.parse_args()
    s2 = s2_observation()
    sv = s2.get("services_desired_running_pending", {})
    svc_txt = ", ".join(f"{k} {v['desired']}/{v['running']}" for k, v in sv.items())
    res = dict(group=5, status="COMPLETE",
               status_note="COMPLETE for the evidence that exists. Scale-in NOT measured; no query-load numbers exist; ER, Spark and loaders never ran on EMR.",
               emr_elasticity=emr_scale(), local_scaling_10k_vs_100k=local_scaling(), rehearsal_stage_times=rehearsal_times(), cost=cost(),
               ecs_no_load_observation=s2,
               query_load=("NOT EVALUATED: no query-load test was run (no concurrent-client latency, throughput or API scaling numbers exist). "
                           f"exp-s2-scaling is a flat no-load observation ({svc_txt} desired/running; {s2.get('designed_samples')} designed samples, "
                           f"{s2.get('captured_samples')} captured; as recorded in {S2})."))
    write_json(Path(a.out) / "g5_perf_results.json", res)
    e = res["emr_elasticity"]
    md = ["# Group 5: performance and elasticity (COMPLETE)\n", "## EMR scale-out (REAL-DATA EMR, failed execution)\n",
          md_table(["measure", "value"], [["pending first > 0 / peak", f"{e['container_pending']['first_above_zero']} ({e['container_pending']['first_value']}) / {e['container_pending']['peak']} at {e['container_pending']['peak_at']}"],
                                         ["requested 4 at", e["core_nodes_requested"]["first_at_4"]], ["running 3 at / 4 at", f"{e['core_nodes_running']['first_at_3']} / {e['core_nodes_running']['first_at_4']}"],
                                         ["request-to-running lag (s)", e["request_to_running_lag_seconds"]], ["scale-out", e["scale_out"]], ["scale-in", e["scale_in"]],
                                         ["requested decreased at", e["core_nodes_requested"]["first_decrease_after_4"]], ["Hadoop step seconds", e["hadoop_step_seconds"]],
                                         ["execution seconds (stamps) / polling (as recorded)", f"{e['execution']['seconds_from_stamps']} / {e['execution']['polling_elapsed_seconds_recorded']}"], ["gate", e["gate"]]]),
          "\n## Local 10k vs 100k (REAL-DATA LOCAL)\n"]
    l = res["local_scaling_10k_vs_100k"]
    md.append(md_table(["stage", "counter", "n10000", "n100000", "ratio"], [[r["stage"], r["counter"], r["n10000"], r["n100000"], r["ratio"]] for r in l["counters"]]))
    md.append(f"\nHadoop CLI elapsed ms: {l['hadoop_cli_elapsed_ms']}. ER at n100000: {l['er_n100000']['status']} ({l['er_n100000']['error']}). Spark: {l['spark_n100000']}.\n")
    md.append("\n## Rehearsal stage times (local)\n" + md_table(["run", "wall s", "stage-duration sum ms"], [[k, v.get("wall_seconds"), v.get("sum_stage_duration_ms")] for k, v in res["rehearsal_stage_times"].items() if isinstance(v, dict) and "wall_seconds" in v]))
    md.append(f"\n## Cost (as recorded)\n\n{res['cost']['final_run_recorded_note']}\n\nQuery load: {res['query_load']}\n")
    write_text(Path(a.out) / "g5_perf_tables.md", "\n".join(md))
    print("g5: scale_out:", e["scale_out"], "| scale_in:", e["scale_in"])


if __name__ == "__main__":
    main()
