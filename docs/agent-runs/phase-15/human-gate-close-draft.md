# Phase 15 close: human gate (DRAFT, assembled by the orchestrator for the human)

Status: **DRAFT, not a ratification.** Only the human writes the ratification statement and `commit.txt`. Work orders: D-38 (close) and D-39 (B2, B3); ratification decisions D-40, all in `decisions.md`. Base commit: `c88028a22be459522235406e45b1e470d54d7190`. No agent made an AWS call in this session.

## Outcome by work item

| Item | Owner | Result |
|---|---|---|
| A: 15-INC-03 ER launcher fix | infra-engineer | `er-step.sh` resolves an explicit Java >= 17 (`$JAVA_HOME`, `/usr/lib/jvm/jre-17`, Corretto 17 fallbacks), fails fast with exit 2 before any S3 copy, never runs a bare `java`. ER logic unchanged. `variables.tf:74` description updated. **Fixed, not re-validated on EMR; no EMR re-check approved (D-40 item 3).** |
| B1/B4-B8: evidence freeze and results | experiment-engineer | Final run (45 files frozen locally, 44 committed; `plan.tfplan` gitignored; fresh clone `sha256sum -c --ignore-missing SHA256SUMS` = 44 OK), Nov 21 failed attempt (6), exp-s2-scaling (148), each verified OK. Results files, `experiments/phase-15-results.md`, capacity plot script + PNG/SVG. Elasticity gate **PARTIALLY MET**. B-F NOT RUN. Local rehearsal labelled REAL-DATA (LOCAL). |
| B2: n100000 local scaling run | experiment-engineer | **Prepared, not run.** `experiments/A/local-n100000/`. 100k column PENDING; results to be committed as a labelled follow-up commit (D-40 item 7). |
| B3: Experiment E offline harness | experiment-engineer | Manifest + `offline_e.py` (run-ID and provenance refusals). **Deferred to Phase 16** (laptop vector load + new versioned relevance labels; offline retrieval entry point to rag-engineer then; D-40 item 5). |
| C: incident reports | incident-responder | `15-INC-03.md` (full); `15-INC-01.md` / `15-INC-02.md` pointers to the dated canonical reports. 15-INC-02 Part A resolved by evidence. **Part B OPEN** (D-40 item 6; see below). |
| D: documentation | documentation-engineer | `reports/phase-15-results.md`, `docs/evidence-classes.md`, `docs/limitations.md`. Paste-ready evidence-class text for the phase-04/-06/-08 `human-gate.md` files is in `docs/evidence-classes.md`. |
| E: tests for item A | test-engineer, infra-engineer | See "Tests". |
| F: review | code-reviewer | Pass 1 (full change set): REQUEST_CHANGES (M1, m1-m4, n1-n4). Re-review after repairs: APPROVE, all nine closed. D-40 repair diff (11 files, orchestrator diff against a pre-repair snapshot): **APPROVE** (critical 0, major 0, minor 2, nit 5). |

## Execution duration (D-40 item 2)

- 1661.6 s = Step Functions execution duration (startDate to stopDate, `pipeline-evidence.env`).
- 1679 s = run-experiment polling elapsed (human-stated definition, D-40 item 2; `timeline.txt`).

## 15-INC-02 Part B (D-40 item 6): OPEN

The only named preventive control, P3 (pre-session billed-usage check with a lag allowance), exists only as a human procedure (`experiments/S1/run-sheet.md:110-113`), with no implementation and no test. The run cost guard (`scripts/run-bounded-pipeline.sh:105, :416`; tested `scripts/tests/run-fixtures.sh:850-858`) and AWS Budgets (`infra/terraform/modules/foundation/main.tf:27-80`; `budget.tftest.hcl`) exist and are tested but are not the named control (independently verified by code-reviewer). To close: a mechanical pre-session budget gate with a test (infra-engineer); its design and any billing-read permission are a human decision (escalation rule 3).

## Tests (exact figures)

- `er-step.sh`: `bash -n` exit 0; `shellcheck` clean (test-engineer). Both static checks FAIL on HEAD and PASS on the working tree.
- `run-fixtures.sh`: **never completed end to end.** Head: 1401 PASS / 0 FAIL in two runs that stopped after `archive-upload-key-prefix` (line 2300; time limit, memory-pressure reaping; next case shown not to hang). Tail (trimmed copy, lines 2301-end incl. the whole er-step section after the n4 repair): `fixture summary: passed=431 failed=0`, exit 0, 38 er-step cases. The diff is additions only from line 2401 (`git diff -U0`), so the head cases are unchanged. Coverage partitioned, not one run (15-INC-03 F2 OPEN).
- Experiments: `test_plot_capacity.py` 2/2; E suite 30/30 (agent-reported).
- `run-n100000.sh`: `bash -n` and `shellcheck -S warning` clean; never executed.
- `sbt check`: full gate run by the human at 20:44 CST on 2026-11-23, 3279 tests, 0 failed (human's figure, D-42). `verify-tests-ran.sh --check` FRESH, exit 0 (marker completed-utc 2026-11-24T02:44:05Z; orchestrator re-check 2026-11-24). No Scala source changed in this session.

## Deviations

1. D-36 targeted gate (scalafmtCheckAll + `sparkAnalytics/test`) for commit c88028a. Closed afterwards: the full `sbt check` passed at 20:44 CST on 2026-11-23 (3279 tests, 0 failed; D-42), marker FRESH.
2. `scripts/package.sh --skip-check-gate` for the final run (package.sh:22, 90-91, 117-126).
3. Manual formatting, `*.scala.txt` renames, smoke-fixture regeneration (D-36, D-37, `human-gate.md:14-15`).
4. Full fixture suite not observed end to end (see Tests).
5. Scale 10k works vs 100k target; the reduction rests on the human's D-22 statement (the instructor reply of 2026-11-11 accepted 100k).
6. Benchmark 30-question target NOT MET in Phase 15 (part 1 has 28); deferred to Phase 16 (D-40 item 4).
7. Final session ran past midnight; only D-37 records the decision to proceed.
8. The orchestrator appended D-38, D-39 and D-40 to `decisions.md` (Edit tool, append only).

## Remaining risks and open items

- 15-INC-03 fix unproven on emr-7.14.0 (node shows `/usr/lib/jvm/jre-17/bin/java` in `er-step-log/controller`); hadoop-env `JAVA_HOME` reach of the step not verified. Next `terraform plan` shows an in-place update of the `er-step.sh` S3 object.
- Elasticity: scale-in requested (CoreNodesRequested 4 to 2 at 23:50) but no node removal observed before termination.
- Teardown direct-check outputs not frozen; cleanup `emr-describe`/`log-groups` exit 254; the 168 UNEXPECTED lines treated as stale per D-38.
- Final-run cost is a human timeline note (gross ~28.2), not a billing export.
- Benchmark part 2: 48 entries vs 43 at the Phase 9 gate (UNKNOWN why).
- Open incident follow-ups: 15-INC-03 F2, F3 (not approved), F4, F6, F7, F8; 15-INC-02 Part B.
- Residual findings from the D-40 repair review (non-blocking; not repaired, per "one code-reviewer pass on the repair diff only"):
  1. minor: `offline_e.py:184-189` runId-less `run-stats.json` refusal has no test (experiment-engineer).
  2. minor: `offline_e.py` `check` accepts a `run-stats.json` without `runId` that `convert` refuses (experiment-engineer).
  3. nit: AWS Budgets citation `main.tf:27-49` should be `:27-80` in the 15-INC-02 canonical file, `docs/limitations.md:158`, `reports/phase-15-results.md:148` (this draft already uses `:27-80`).
  4. nit: Part B adjacent-controls list omits the loaders stop rule (`run-bounded-pipeline.sh:145-154`, tested `run-fixtures.sh:1252-1255`) (incident-responder).
  5. nit: `docs/limitations.md:225` and `reports/phase-15-results.md:113` still call the benchmark target the human's open decision (documentation-engineer).
  6. nit: 15-INC-02 canonical End-time row (`:10`) still cites the old close condition (incident-responder).
  7. nit: `run-n100000.sh:54` accepts any Java >= 17 while the n10000 baseline ran on 17.0.20.1; a non-17 JVM would be recorded in `evidence/environment.txt` but not flagged (experiment-engineer).

## Human actions

1. (Done: full `sbt check` passed 2026-11-23 20:44 CST, D-42.) Optionally run `bash scripts/tests/run-fixtures.sh` end to end.
2. Run B2 separately (`experiments/A/local-n100000/run-commands.md`); commit its results as the labelled follow-up commit.
3. Paste the evidence-class text from `docs/evidence-classes.md` into phase-04, -06 and -08 `human-gate.md`.
4. Decide whether to route the seven residual findings now or in Phase 16, and whether to commission the P3 budget gate.
5. Ratify, write `human-gate.md` / `commit.txt`, and commit.
