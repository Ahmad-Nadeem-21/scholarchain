# Agent report 52: experiment-engineer, work order exp-x3 (Phase 15, change set 2: review-report-04 experiment nits)

The orchestrator archived this final report from the subagent hand-back (condensed).

Results label (M5): only self-tests are FIXTURE. STATUS: COMPLETE (authoring only; no AWS, no git write). BLOCKED-ON OWNER: none.

- Nit 2: experiments/exp-a-emr/exp-a-emr.manifest carries the seven validated Hadoop defaults explicitly (DefaultCodec, reducers 4, record elements article,inproceedings,proceedings,book,incollection,phdthesis,mastersthesis,www,data, selected types article,inproceedings, 1048576, 65536, 100) so the checksum covers them; experiments/A/manifest.yaml header and open_placeholders mark them PROPOSED (not run on real data; a small local smoke advised first); no TBD-hadoop-engineer remains; counters only in EMR step logs (report 49).
- Nit 3: experiments/A/commands-s1.txt sets `set -o noclobber` after `RAW=`; a retry goes to a new directory (S1-r2); `cp -n` for copies and `test ! -e` before `aws s3 cp`; experiments/common/cw_export_commands.txt setup also `set -o noclobber`.
- `--emr-cost-definition` added to the three start-loaders commands (dry-run, full, reduced) with a note it must match the definition behind EMR_COST, and to the part 2 step of the A manifest (flag taken from the work order; the script change is infra-a3's).
- Nit 4: emr_phase_cost.py refuses duplicate --cluster names and negative --hours-since-deploy (exit 2, nothing written); test added.
- Nit 5: run_e.py token leak check covers the responses-<mode>.jsonl line too; `--max-questions` (default 60, hard cap 60) refuses a larger question file (exit 2 before any output); test with 61 questions.
- Nit 7: stray quote removed from experiments/A/manifest.yaml (open_decision_human block).

Tests (PYTHONDONTWRITEBYTECODE=1, all OK): test_query_load 8; test_analysis_tools 2; test_score_e 3; test_run_e 1 (extended); test_collect_a 4; test_neighbour_probe 1; test_emr_phase_cost 3 — 22 tests, 0 failures. YAML: all 8 files OK. run-experiment.sh not run (manifests unchecked by the runner until committed).

Remaining TBD-human: approvals and checksums, run IDs, prefixes, snapshot dates, GRAPH_WINDOWS, template_sha256, smoke question, stop-rule cost definition.
