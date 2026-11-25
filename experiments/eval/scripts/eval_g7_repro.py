"""Group 7: reproducibility. COMPLETE.

Reads the human-recorded full sbt check, the plan checksums of the approved deployments, the bounded-pipeline replay
record, and lists the exact command that regenerates every evaluation table and plot. All inputs are verified against
raw/POINTERS.tsv (sha256 recorded at freeze). No AWS call, no model call, no sbt run.
"""
from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from evallib import EVAL_DIR, RAW, REPO, RESULTS, md_table, sha256_file, write_json, write_text  # noqa: E402
from eval_g5_perf import P, EMR  # noqa: E402  (verified pointer reader)

SCRIPTS = [
    ("freeze (run once, before any result; refuses to run when raw/SHA256SUMS exists)", "python experiments/eval/scripts/freeze.py --resolve-dir <dir> --resolve-log <file>", "raw/**, raw/SHA256SUMS, raw/POINTERS.tsv"),
    ("raw addendum v1.1 (run once; append-only, never overwrites)", "python experiments/eval/scripts/addendum_v1_1.py", "raw/g1_er/real-n10000/gold-overlap-probe-v2.json, raw/POINTERS-ADDENDUM-v1.1.tsv, raw/SHA256SUMS-ADDENDUM-v1.1"),
    ("G1 entity resolution (PRELIMINARY)", "python experiments/eval/scripts/eval_g1_er.py", "results/g1_er/"),
    ("G2 graph correctness", "python experiments/eval/scripts/eval_g2_graph.py", "results/g2_graph/"),
    ("G3 retrieval (PRELIMINARY)", "python experiments/eval/scripts/eval_g3_retrieval.py [--run FILE.json]", "results/g3_retrieval/"),
    ("G4 answer quality (PRELIMINARY)", "python experiments/eval/scripts/eval_g4_answers.py", "results/g4_answers/"),
    ("G5 performance and elasticity", "python experiments/eval/scripts/eval_g5_perf.py", "results/g5_perf/"),
    ("G6 agentic factory", "python experiments/eval/scripts/eval_g6_factory.py", "results/g6_factory/"),
    ("G7 reproducibility", "python experiments/eval/scripts/eval_g7_repro.py", "results/g7_repro/"),
    ("plots", "python experiments/eval/scripts/eval_plots.py", "results/plots/*.png, *.svg"),
    ("self-test of the metric functions", "python -m unittest discover -s experiments/eval/tests -v", "stdout"),
    ("everything (not freeze)", "bash experiments/eval/scripts/run_all.sh", "results/**"),
    ("verify raw files", "cd experiments/eval/raw && sha256sum -c SHA256SUMS && sha256sum -c SHA256SUMS-ADDENDUM-v1.1", "stdout"),
    ("verify derived results are byte-identical after a rerun", "python experiments/eval/scripts/hash_results.py --check", "IDENTICAL or DIFFERENT"),
]


def grep_line(path: Path, pat: str):
    for i, ln in enumerate(path.read_text(encoding="utf-8", errors="replace").splitlines(), 1):
        if re.search(pat, ln):
            return i, ln
    return None, None


WORDS = {"one": 1, "two": 2, "three": 3, "four": 4, "five": 5, "six": 6, "seven": 7, "eight": 8, "nine": 9, "ten": 10}


def parse_defects(readme_lines):
    """Pure parser. (numbered items under the 'Defects found locally BEFORE any AWS spend: <word>' heading,
    (heading line number, heading word)) or (0, None) when the heading is absent."""
    for i, ln in enumerate(readme_lines, 1):
        m = re.match(r"##\s+Defects found locally BEFORE any AWS spend:\s*(\w+)", ln)
        if m:
            n = 0
            for nxt in readme_lines[i:]:
                if nxt.startswith("#"):
                    break
                if re.match(r"\d+\.\s+\S", nxt):
                    n += 1
            return n, (i, m.group(1).lower())
    return 0, None


def envfile(path: Path):
    return dict(l.strip().split("=", 1) for l in open(path, encoding="utf-8") if "=" in l and not l.startswith("#"))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=str(RESULTS / "g7_repro"))
    a = ap.parse_args()

    # 1. full sbt check 2026-11-23 (human record)
    dec = P("docs/agent-runs/phase-15/decisions.md")
    l1, t1 = grep_line(dec, r"after the full sbt check at 20:44 on 2026-11-23 \(3279 tests, 0 failed\)")
    gate = P("docs/agent-runs/phase-15/human-gate-close-draft.md")
    l2, t2 = grep_line(gate, r"3279 tests, 0 failed")
    marker = {}
    for ln in (RAW / "g7_repro/last-test-run-marker.txt").read_text().splitlines():
        if ":" in ln:
            k, v = ln.split(":", 1)
            marker[k.strip()] = v.strip()
    sbt = dict(
        status="RECORDED BY THE HUMAN; not re-run in Phase 16",
        figure="3279 tests, 0 failed, full `sbt check`, 2026-11-23 20:44 CST (local)",
        cited=[dict(file="docs/agent-runs/phase-15/decisions.md", line=l1, text=(t1 or "")[:200]),
               dict(file="docs/agent-runs/phase-15/human-gate-close-draft.md", line=l2, text=(t2 or "")[:200])],
        figure_found_in_both=bool(l1 and l2),
        marker=dict(file="raw/g7_repro/last-test-run-marker.txt (copy of .claude/.last-test-run)", **marker),
        marker_note="The marker records time, source count and a source digest, NOT test counts. 3279 / 0 failed is the human's figure (D-42 orchestrator note, decisions.md line 801).",
        marker_completed_utc_matches_2026_11_23_20_44_cst=marker.get("completed-utc", "").startswith("2026-11-24T02:44"),
        not_re_run_here="Phase 16 ran no sbt command; no Scala source changed.",
        per_suite_counts="NOT RECORDED for the full run. The only per-suite log frozen is the sparkAnalytics/test run of 2026-11-22 (142 tests, 19 suites, 0 failed; raw/g2_graph/gate-spark.log).")

    # 2. deployment from the approved plan
    rep = P("reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md")
    rows = []
    for ln in rep.read_text(encoding="utf-8").splitlines():
        m = re.match(r"\|\s*([0-9a-f]{12}-\d{8}T\d{6}Z[^|]*)\|\s*([^|]*)\|\s*([^|]*)\|\s*([^|]*)\|", ln)
        if m:
            rows.append(dict(plan_dir=m.group(1).strip(), add_change_destroy_replace=m.group(2).strip(), plan_sha256=m.group(3).strip()[:300], apply_exit=m.group(4).strip()))
    ok_full = [r for r in rows if re.fullmatch(r"[0-9a-f]{64}", r["plan_sha256"])]
    rr = envfile(P(f"{EMR}/dev/experiments/exp-a-emr-c88028a22be4-20261123T052728Z/run-record.env"))
    ap_rec = envfile(P(f"{EMR}/dev/cleanup-20261123T055909Z/plan-session/apply-record.env"))
    pl_man = envfile(P(f"{EMR}/dev/cleanup-20261123T055909Z/plan-session/plan-manifest.env"))
    bundle = envfile(P(f"{EMR}/dev/pipeline-dev-c88028a22be4-20261123T052749Z/approved-bundle.txt"))
    ver = P("reports/deployments/dev-e33dcc9d7520-20261111T232957Z.md").read_text(encoding="utf-8")
    ver_status = re.search(r"(?im)^\W*status\W*:?\s*\**\s*(PASS|FAIL)", ver)
    deploy = dict(
        phase14_plan_checksum_rows=len(rows), rows_with_full_64_hex_checksum=len(ok_full), rows=rows,
        phase14_statement="Every apply record shows approved_checksum equal to plan_sha256 and stateful_accepted=0 (reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md, section 2); the apply records themselves are in the local .ops archive and were NOT re-read here",
        phase14_apply_exits=[r["apply_exit"] for r in rows],
        phase14_final_verify=dict(file="reports/deployments/dev-e33dcc9d7520-20261111T232957Z.md", status=ver_status.group(1) if ver_status else None,
                                  note="FAIL in the record (cloudwatch-alarms: scholarchain-dev-bounded-neptune-capacity in ALARM); retained, not hidden"),
        final_run_manifest=dict(manifest_sha256=rr["manifest_sha256"], approved_manifest_sha256=rr["approved_manifest_sha256"], equal=rr["manifest_sha256"] == rr["approved_manifest_sha256"],
                                commit=rr["commit"], approval_ref=rr["approval_ref"]),
        final_run_pipeline_bundle=dict(bundle_sha256_derived=rr["step_1_pipeline_bundle_sha256_derived"], template_sha256=bundle["template_sha256"],
                                       template_sha256_equals_run_record=bundle["template_sha256"] == rr["step_1_pipeline_template_sha256"], commit_equal=bundle["commit"] == rr["commit"]),
        teardown_plan=dict(plan_sha256=pl_man["plan_sha256"], apply_record_plan_sha256=ap_rec["plan_sha256"], equal=pl_man["plan_sha256"] == ap_rec["plan_sha256"],
                           destroy=pl_man["destroy"], terraform_exit=ap_rec["terraform_exit"]),
        not_verified="The Terraform apply plan checksum of the final-run stack (apply, not teardown) is not among the frozen files; the human ran apply (human-only step).")

    # 3. bounded pipeline replay (rehearsal)
    readme = P("experiments/A/raw/LOCAL-REHEARSAL/README.md").read_text(encoding="utf-8").splitlines()
    stages = []
    for ln in readme:
        m = re.match(r"\|\s*(\d)\s*\|\s*([^|]+?)\s*\|\s*([^|]+?)\s*\|\s*(`?run:v1:[0-9a-f]{32}`?|[^|]*?)\s*\|\s*([^|]+?)\s*\|\s*([^|]+?)\s*\|\s*$", ln)
        if m:
            stages.append(dict(step=int(m.group(1)), stage=m.group(2), run_id=m.group(4).replace("`", "")[:80], wall=m.group(5), result=m.group(6)[:120]))
    readme_path = "experiments/A/raw/LOCAL-REHEARSAL/README.md"
    defects, defects_head = parse_defects(readme)
    replay = dict(
        label="REAL-DATA (LOCAL) rehearsal of the bounded pipeline, no AWS", stages=stages, stage_count=len(stages),
        defects_found_before_aws=defects if defects_head else None,
        defects_stated_in_heading=None if not defects_head else WORDS.get(defects_head[1], defects_head[1]),
        defects_heading_agrees_with_numbered_items=bool(defects_head) and WORDS.get(defects_head[1]) == defects,
        defects_source=("NOT FOUND in README" if not defects_head else
                        f"parsed from {readme_path}:{defects_head[0]} (heading says '{defects_head[1]}') and the {defects} numbered items under it"),
        argv_record="experiments/A/raw/LOCAL-REHEARSAL/hadoop/hadoop-argv.txt (the exact EMR argv, 64 arguments per the README)",
        emr_replay="The EMR run reproduced the same Hadoop counters as the local run (REAL-DATA EMR vs LOCAL; an observation, not an independent check); ER, Spark and loaders did not run on EMR (15-INC-03).",
        n100000="The same pipeline at n100000 completed Hadoop and failed in ER (SF-1); reported in group 5.")

    scripts = []
    for name, cmd, out in SCRIPTS:
        m = re.search(r"experiments/eval/scripts/(\w+\.(?:py|sh))", cmd)
        exists = None if not m else (EVAL_DIR / "scripts" / m.group(1)).exists()
        scripts.append(dict(name=name, command=cmd, outputs=out, script_exists=exists,
                            sha256=None if not m or not exists else sha256_file(EVAL_DIR / "scripts" / m.group(1))))
    other = [dict(name="EMR capacity plot (existing, committed)", command="python experiments/exp-a-emr/tools/plot_capacity.py --raw-dir experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/S1 --out-dir experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z")]
    res = dict(group=7, status="COMPLETE", full_sbt_check=sbt, deployment_from_approved_plan=deploy, bounded_pipeline_replay=replay,
               regeneration_commands=scripts, other_existing_commands=other,
               working_directory="repository root; Python 3.13.5; pyarrow, pandas, matplotlib 3.10.6, PyYAML present (G2 needs pyarrow and pandas; plots need matplotlib)")
    write_json(Path(a.out) / "g7_repro_results.json", res)
    md = ["# Group 7: reproducibility (COMPLETE)\n", f"Full sbt check: {sbt['figure']} (human record; found in both files: {sbt['figure_found_in_both']}).\n",
          "\n## Phase 14 plan checksums\n", md_table(["plan dir", "add/change/destroy/replace", "plan_sha256", "apply exit"], [[r["plan_dir"], r["add_change_destroy_replace"], r["plan_sha256"], r["apply_exit"]] for r in rows]),
          f"\nFinal run manifest equal to approved: {deploy['final_run_manifest']['equal']}; teardown plan checksum equal to apply record: {deploy['teardown_plan']['equal']}.\n",
          "\n## Regeneration commands\n", md_table(["what", "command", "outputs"], [[s["name"], f"`{s['command']}`", s["outputs"]] for s in scripts])]
    write_text(Path(a.out) / "g7_repro_tables.md", "\n".join(md))
    print("g7: sbt figure in both files:", sbt["figure_found_in_both"], "| plan rows:", len(rows), "| replay stages:", len(stages))


if __name__ == "__main__":
    main()
