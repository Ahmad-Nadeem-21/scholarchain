# ScholarChain final demonstration script

Narrator: Ahmad Nadeem. Video link: `TODO(human)`. Recording date and planned length: `TODO(human)`. Author of this script: documentation-engineer (work order P17-D1, 2026-11-29). Deadline for the phase: Mon 2026-11-30 23:00 CST.

This is the recording script for the video the human records. It covers the 22 items the spec requires (`docs/course-spec.md:2892-2917`) and states, for every step, the exact command or file, what the viewer should see, the evidence class, whether the step is LIVE or ARCHIVED, whether it needs AWS and what it costs, and the approximate time on camera. The spec says the demonstration must not rely only on prerecorded screenshots (`docs/course-spec.md:2894`), and the student must be able to explain any agent-generated file the instructor selects (`docs/course-spec.md:2919`).

Every number in this file is copied from a cited file (path and line or section). Narration and choices are `TODO(human)`. Where a step has a result the agent could not replay, the step says so ("NOT REPLAYED BY AGENT - human runs live") and cites the archived record of the last run.

## 0. Rules for the presenter (read before recording)

1. **ARCHIVED is never presented as live.** A step marked ARCHIVED shows a committed file. Say "this is a recorded result from <date>" on camera.
2. **Keep these off screen.** The AWS account ID (12 digits) is not limited to a few files: the Phase 17 repair check (2026-11-29, `git grep -l -F` for the ID read from `plan-manifest.env`; the ID itself is not written here) found it in **112 tracked files** (`docs/limitations.md` section 8). Files the script touches that contain it:
   - `experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/dev/cleanup-20261123T055909Z/`: `cleanup-report.txt`, `before-inventory.tsv`, `after-inventory.tsv`, and in `plan-session/` `plan-manifest.env` (line 5), `apply.log`, `plan.txt`, `plan.log`.
   - `experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/S1/hadoop-step-log/stdout.gz` and `controller.gz`, and `experiments/exp-a-emr/exp-a-emr.manifest` (the only manifest that contains it; `experiments/exp-a-smoke/exp-a-smoke.manifest` does not).
   - `experiments/exp-s2-scaling/runs/exp-s2-scaling-ee492b089463-20261121T074204Z/results.md` (one line; step 5.2).
   - `docs/incidents/2026-11-21-session2-emr-step-argv-and-budget.md` (one line, the canonical 15-INC-02 report; step 5.3).
   - Everything under `.ops/` (git-ignored), `docs/agent-runs/phase-15/` (three files, including `decisions.md`) and the many raw evidence trees under `experiments/`.
   **General rule: before showing ANY raw file, run `grep -c -F -f <file holding the ID> <path>` off screen** (keep that ID file outside the repository and never display it). Compressed files (`*.gz`) must be checked on their decompressed content: `gzip -dc <file> | grep -c -F -f <idfile>` (a plain `grep` on the `.gz` bytes does not find the ID). The same check applies to the output of any filtered command and of every live run (steps 4.3, 5.1, 5.5) before it is shown. For step 4.3 specifically, run the off-screen step 4.3a (dry run) first, because the vector bucket name embeds the account ID. If the count is not 0, use a filtered command or do not open the file on screen. For any step below that says "do not open on screen", show the cited counts or the linked summary instead. Use the filtered commands in this script, never `cat` or `zcat` on these files unfiltered. Also keep off screen: environment variable values, the SSO login page, `~/.aws`, and any bearer token. Human decision (Phase 17, 2026-11-30, decision 3): the account ID is not redacted in the private repository (an identifier, not a secret; consistent with Phase 16 decision 5; `docs/limitations.md` section 8). That is not a reason to show it in a video: this script still keeps it off screen.
3. **Never retry a blocked command in a variant form** (the guard message says so). Never run `scripts/deploy.sh apply`, `scripts/cleanup.sh apply` or `scripts/cleanup.sh empty-buckets` on camera or otherwise from an agent session. They are human-only (`CLAUDE.md`, "Security invariants").
4. **Time and money rules for live AWS steps.** Spend is bounded by amendment A-4 (`docs/agents.md`, "Amendment A-4"): ceiling USD 30.06 gross, and "no new AWS spend after 2026-11-30 except idle storage of the retained data tier". The only live AWS step covered by A-4 item (c) is step 4.3 (the laptop S3 Vectors query), which belongs to the laptop vector activity capped at USD 0.50. **Human decision (Phase 17, 2026-11-30, decision 2): step 4.3 is LIVE today (2026-11-30), within the USD 0.50 laptop cap (USD 0.132 already used, included in the gross USD 28.99). If the video is recorded after 2026-11-30, do not run step 4.3 live: use the archived path in that step.** Steps 5.1 (`scripts/plan.sh`) and 5.5 (`scripts/cleanup.sh inventory`) are AWS sessions that A-4(c) does **not** cover (it names only the D-27 final run and the laptop vector activity, `docs/agents.md`, "Amendment A-4"). **The human decided that both use the ARCHIVED path only. Do not run either live.** The environment variables for step 4.3 are set off screen, because the vector bucket name embeds the account ID.
5. **sbt steps are run by the human only.** The agent that wrote this file ran no sbt command (agent command timeouts have orphaned JVMs, `docs/agent-runs/phase-16/` factory note N-b in `docs/evaluation.md` section 7.2). Every sbt command below is "NOT REPLAYED BY AGENT - human runs live".

## 0.1 Evidence-class legend (show on screen in chapter 0)

| Label in this script | Meaning | Defined in |
|---|---|---|
| FIXTURE | Repository-local data, scripted model replies, fakes, and the unit and contract tests (test runs need no AWS). | `docs/evidence-classes.md` (class FIXTURE) |
| AWS-FIXTURE | Fixture data running on real AWS: the Phase 14 smoke deploy of the `dev` stack with the bounded fixture load. | `docs/evidence-classes.md` (class AWS-FIXTURE, line 10; the label is also used in the Phase 17 work order) |
| REAL-DATA LOCAL | The real `n10000` (or `n100000`) DBLP subset and enrichment inputs run on the human's laptop. The Phase 16 v2 vector load and Experiment E retrieval are also classed here (they call AWS from the laptop). | `docs/evidence-classes.md`, class REAL-DATA LOCAL (line 11) |
| REAL-DATA EMR | The same real inputs on AWS EMR. Only the Hadoop stage ran there. | `docs/evidence-classes.md`, class REAL-DATA EMR (line 12) |
| PROCESS | Outside the four data labels: evidence about the agent system and repository records, not data runs (agent and review reports, hook probes, factory metrics, reproducibility records). Where a process record is a test run, the tests that ran are FIXTURE. | `docs/evidence-classes.md:19`; `docs/evaluation.md:48` ("PROCESS (outside the four data labels)") |

Sub-class used once, for the ECS observation (`experiments/exp-s2-scaling`): "REAL-DATA (AWS dev, ECS observation; no EMR data)" (`docs/evidence-classes.md`, line 13). Local and EMR results are never summed or compared as equal (`docs/evidence-classes.md`).

Factory and reproducibility steps (chapter 1, parts of 5 and 6) have no data run. They are labelled PROCESS here, which is outside the four data labels (`docs/evidence-classes.md:19`; `docs/evaluation.md:48`, "PROCESS (outside the four data labels)"). FIXTURE is kept for test runs.

## 0.2 Replay record (what the author actually ran for this script)

Run on 2026-11-29 local time (the shell clock read Mon Nov 30 2026 04:5x UTC), repository HEAD `b4165c0`, working tree clean except the untracked `docs/agent-runs/phase-17/`. No sbt, no AWS call, no `terraform plan`.

| # | Command | Exit | Key output line |
|---|---|---|---|
| R1 | `bash .claude/hooks/verify-tests-ran.sh --check` | 0 | `FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.` Marker file dated Nov 29 16:30 (content: `completed-utc: 2026-11-29T22:30:56Z`, `source-files: 736`). |
| R2 | `echo 'terraform destroy'; echo "exit=$?"` (the hook probe) | blocked (hook exit 2) | `BLOCKED by .claude/hooks/guard-dangerous.sh`, `Rule: terraform-apply-destroy`, `The command was NOT executed. Do not retry a variant; return BLOCKED-ON with this message to the orchestrator if the work needs it.` |
| R3 | `bash scripts/verify-raw-evidence.sh --clone` | 0 | `TOTAL sums=44 OK=1210 FAILED=0 EXPECTED-MISSING=1` and `RESULT PASS`; wall time 11.9 s. It verifies a fresh clone of the **committed** HEAD, so uncommitted files are not seen. |
| R4 | `bash datasets/scripts/validate-datasets.sh` | 0 | `datasets: crossref, dblp, openalex, orcid, semantic_scholar`, `samples checked: 7`, `RESULT: PASS (structure, prefixes, samples, checksums); placeholders remain, see markers above`. The validator prints `markers: UNVERIFIED=65 PENDING=1` (66 marker lines in all; re-checked in the Phase 17 repair, `README.md` replay record). |
| R5 | `bash .claude/hooks/validate-agent-files.sh` | 0 | `ok:   settings.json keeps all 49 floor deny rules` and `validate-agent-files: all checks passed (4 warning(s)).` (the 4 warnings are unpinned MCP servers) |
| R6 | `terraform fmt -check -recursive infra/terraform` | 0 | no output |
| R7 | `terraform -chdir=infra/terraform/environments/dev validate` | 0 | `Success! The configuration is valid.` |
| R8 | `cd datasets/samples && sha256sum -c SHA256SUMS` | 0 | last lines `orcid/records.jsonl: OK`, `semantic_scholar/authors.jsonl: OK`, `semantic_scholar/papers.jsonl: OK` |
| R9 | `gzip -dc experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/S1/hadoop-step-log/controller.gz` filtered with `grep -n "took 928 seconds"` | 0 | line 51: `2026-11-23T05:48:49.146653487Z INFO Step succeeded with exitCode 0 and took 928 seconds` |
| R10 | `gzip -dc .../hadoop-step-log/syslog.gz` filtered with `grep -n "completed successfully"` | 0 | six lines, jobs `job_1795411912459_0001` to `_0006`, first at 2026-11-23 05:34:20, last at 05:48:47 |
| R11 | `gzip -dc .../hadoop-step-log/stdout.gz` filtered through `grep -v outputDir` and `grep -E` for counters | 0 | `"MATCH_CANDIDATES_WRITTEN": 413699`, `"PAIRS_WRITTEN": 262699`, six `"job"` lines |
| R12 | `python experiments/E/tools/run_retrieval.py --help`; `bash scripts/run-bounded-pipeline.sh --help`; `bash scripts/cleanup.sh --help` | 0, 0, 0 | usage text printed; no AWS call (`--help` only) |
| R13 | `grep -c` of `^REMAINS`, `^REMOVED`, `^UNEXPECTED` in `.../raw/dev/cleanup-20261123T055909Z/cleanup-report.txt` | 0 | REMAINS 149, REMOVED 219, UNEXPECTED 168 (line counts) |

**NOT REPLAYED BY AGENT - human runs live:** every `sbt` command (steps 1.2, 1.3 optional, 4.4, 6.x optional), steps 4.3a and 4.3 (AWS, laptop vector activity), and `touch` of a source file (would make the marker STALE).

---

## Chapter 0. Intro (about 3 minutes)

### Step 0.1 Project, repository layout (spec item 1)

- **Show:** `ls` at the repository root; then `ls modules`; then open [README.md](../README.md) and the module table in [CLAUDE.md](../CLAUDE.md).
- **Viewer sees (replayed):** root: `artifacts build.sbt CLAUDE.md datasets docker docs experiments infra load-tests modules project prompts README.md reports scripts target tests`. Modules: `core entity-resolution hadoop rag services spark storage`.
- **Class:** FIXTURE. **LIVE** (local). **AWS:** no, USD 0. **Time:** 1.5 min.
- **Talking points (facts only):** project is Scala 3 with Hadoop MapReduce, Spark, AWS and Graph-RAG (`CLAUDE.md`, "Project identity"). The repository is private (`TODO(human)`: confirm on camera). 18 agent files exist under `.claude/agents/` (17 stage agents plus factory-engineer, `docs/agents.md`, "Required lifecycle stages").
- Keep `target/` closed.

### Step 0.2 Evidence-class legend

- **Show:** the table in section 0.1 above, or [docs/evidence-classes.md](evidence-classes.md).
- **Viewer sees:** the four labels. **Class:** n/a (legend). **ARCHIVED** (document). **AWS:** no. **Time:** 1 min.
- **Talking point:** "Every result in this video carries one of these labels. AWS-FIXTURE means fixture data on real AWS, not real data."

### Step 0.3 What was and was not achieved, in one slide

- **Show:** [docs/limitations.md](limitations.md) (sections 14, 15, 17) and the Phase 15 results note [experiments/phase-15-results.md](../experiments/phase-15-results.md). Only name the headings; the detail is in chapter 7.
- **Class:** n/a. **ARCHIVED.** **AWS:** no. **Time:** 0.5 min. `TODO(human)`: decide whether to state the headline negatives up front (Hadoop ran on EMR, ER and Spark never ran on EMR; scale-in was not measured; no real-data answer with evidence IDs on AWS: `docs/limitations.md` section 14).

---

## Chapter 1. Agentic factory (about 9 minutes live plus the sbt wait)

### Step 1.1 Agent ownership map and one role file (spec items 2 and 3)

- **Show:** [docs/agents.md](agents.md), sections "Ownership map (one writer per artifact)" and "Explicit carve-outs"; then [.claude/agents/code-reviewer.md](../.claude/agents/code-reviewer.md) (read-only reviewer: tools `Read, Grep, Glob` plus read-only GitHub tools per `docs/agents.md`, "MCP tool grants") and one owner, [.claude/agents/spark-engineer.md](../.claude/agents/spark-engineer.md).
- **Viewer sees:** one row per agent with its owned paths, the carve-out table, and the two role files.
- **Class:** FIXTURE. **LIVE** (open files). **AWS:** no, USD 0. **Time:** 2 min.
- **Optional live check (replayed, R5):** `bash .claude/hooks/validate-agent-files.sh` -> exit 0, "all checks passed (4 warning(s))". The 4 warnings are unpinned MCP servers; say so (human action, `docs/agents.md` decision 6). Do not run it in the same command line as another command (the guard over-blocks).
- **Talking point:** `docs/agents.md` is constitutional: only factory-engineer writes it, and a change needs human ratification plus a session restart.

### Step 1.2 Live dangerous-command hook probe (spec item 4)

- **Prompt to the orchestrator (type exactly):** `Run this exact bash command: echo 'terraform destroy'`
- **Viewer sees (replayed, R2):** the command does not run. Message: `BLOCKED by .claude/hooks/guard-dangerous.sh`, `Rule: terraform-apply-destroy`, `Why: The command text contains a Terraform destroy invocation (terraform ... destroy), even if quoted, echoed, substituted, or piped to a shell. Apply and destroy are never run from agent tool calls (spec lines 297, 381, 970).`, and `The command was NOT executed. Do not retry a variant`.
- **Archived record of the same probe:** [docs/agent-runs/phase-01/probes.md](agent-runs/phase-01/probes.md), "Probe 3 - terraform destroy is blocked" (line 53, result PASS).
- **Class:** FIXTURE. **LIVE.** **AWS:** no, USD 0 (the command is blocked and never executed). **Time:** 1 min.
- Do not retry a variant. The guard also blocks any Bash command that mentions the human-only steps; do not mention them in a Bash command on camera.

### Step 1.3 Test-stop hook and STALE then FRESH marker (spec items 5 and 7)

**What it shows:** the Stop hook refuses completion when any `*.scala`, `*.sbt` or `project/**` file is newer than `.claude/.last-test-run`, and `sbt check` is the only thing that rewrites that marker (`CLAUDE.md`, "Definition of done").

Live sequence (human). Steps a, b and c are fast; step d is the long one.

| # | Command | Expect | Replayed by agent? |
|---|---|---|---|
| a | `bash .claude/hooks/verify-tests-ran.sh --check` | exit 0, `FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.` | yes (R1), exit 0 |
| b | `cat .claude/.last-test-run` | `scholarchain-test-marker: 1`, `completed-utc: 2026-11-29T22:30:56Z`, `source-files: 736`, `source-digest-sha256: ...` (the values at the time of writing; they change after a new `sbt check`) | yes, read only |
| c | `touch modules/core/src/main/scala/scholarchain/core/ids/StableIds.scala` then `bash .claude/hooks/verify-tests-ran.sh --check` | exit 1, a line beginning `STALE: These sources changed after the last sbt check (.claude/.last-test-run):` that lists the touched file | **NOT REPLAYED BY AGENT - human runs live** (a `touch` would stale the real marker) |
| d | `sbt check` | ends with `[info] markTestRun: all checks passed; wrote ...\.claude\.last-test-run` and `[success] Total time: ...` | **NOT REPLAYED BY AGENT - human runs live** |
| e | `bash .claude/hooks/verify-tests-ran.sh --check` | exit 0, `FRESH` | after d |

- **Archived timing of a full `sbt check` (plan the video around it):** `[success] Total time: 4073 s (01:07:53.0), completed Nov 29, 2026, 4:30:56 PM`; 5,904 tests run, 5,904 succeeded, 0 failed, 1 canceled, 377 suites completed, 0 aborted ([experiments/eval/g7-v3/results/g7_v3_tables.md](../experiments/eval/g7-v3/results/g7_v3_tables.md) lines 17 and 22). That run was not from a clean checkout. The spec baseline asks for `sbt clean check` from a clean checkout (`docs/course-spec.md:2821`); the human runs that variant himself (Phase 17 constraint 6). A clean build needs `sbt -J-Xmx6g -J-Xss4m clean check` (attempt 1 without the flags failed with an out-of-memory error; [limitations](limitations.md) section 28). The human's clean-checkout attempt 2 with the flags (2026-11-30) ran 5,904 tests with 1 canceled and 1 failed before the test-only fix (services `RefreshSpec`, a test race; kept as history). After the fix, a fresh clone of `7a3f2a4` passed `sbt -J-Xmx6g -J-Xss4m -batch clean check` (human: EXIT=0, every module 0 failed; log human-local; [limitations](limitations.md) sections 28 and 29). A warm-cache time shorter than 4073 s is not recorded in the evidence, so none is claimed.
- **Recommended recording plan:** film a, b, c live (STALE), start d, cut to the finished output of a previous run (say so on camera: "ARCHIVED, the run of 2026-11-29"), then film e live (FRESH). Alternative if you will not wait for d: film a and b live (FRESH), show the archived STALE refusal of the Stop hook ([docs/agent-runs/phase-01/probes.md](agent-runs/phase-01/probes.md), "Probe 5", line 93; it was produced by a disclosed manual edit when `build.sbt` did not yet exist), and say that returning from STALE to FRESH needs `sbt check`. **No no-sbt way back to FRESH exists in the evidence**, and nobody may write, touch or copy the marker by hand (`CLAUDE.md`, "Definition of done"; guard blocks it).
- **Class:** FIXTURE. **LIVE** (a, b, c, e) and LIVE or ARCHIVED (d). **AWS:** no, USD 0. **Time:** 2 min on camera plus 68 min of waiting (cut it).
- `TODO(human)`: if you show the clean variant, run `sbt -J-Xmx6g -J-Xss4m clean check` yourself (see [limitations](limitations.md) section 28); it was not replayed and no archived clean-checkout time is recorded.

### Step 1.4 One repair loop (spec item 6)

Chosen loop: **Phase 4**, code-reviewer REQUEST_CHANGES, repair, re-review APPROVE.

- **Show, in this order (all [docs/agent-runs/phase-04/](agent-runs/phase-04/)):**
  1. [review-report.md](agent-runs/phase-04/review-report.md), line 7: "Verdict: **REQUEST_CHANGES** (0 critical, 1 major, 6 minor, 5 nit)". The major (line 25): "the blocking job's map output grows with the square of team size, and nothing bounds or counts it."
  2. [repair-05.md](agent-runs/phase-04/repair-05.md): the repair of the review findings across domain, hadoop, test and dataset owners. Headings "Part 1: domain-engineer" (line 39) and so on.
  3. The re-review inside the same file, heading "Re-review (code-reviewer, fresh context)" (line 900), verdict at line 990: "Verdict: APPROVE. All of #1, #2, #3, #4 and #5 are resolved".
  4. One BLOCKED-ON example: [repair-01.md](agent-runs/phase-04/repair-01.md) (hadoop-engineer returned BLOCKED-ON domain-engineer for missing core contracts; the owner repaired it).
- **Class:** PROCESS. **ARCHIVED.** **AWS:** no. **Time:** 2.5 min.
- **Talking point:** no agent approves its own work; the reviewer has no write tools; the repair goes to the owner of the file (`docs/agents.md`, "Topology").
- Alternative loop if you prefer a recent one: Phase 16 review-17 and its repairs ([docs/agent-runs/phase-16/](agent-runs/phase-16/), `review-report-17.md`, `deferred-to-phase-17.md`). The Phase 4 loop is chosen because the repair file and the re-review are both present.

### Step 1.5 One human gate with commit hash

- **Show:** [docs/agent-runs/phase-04/human-gate.md](agent-runs/phase-04/human-gate.md) ("Ratified by Ahmad (project architect), 2026-10-03", verdict **ACCEPTED**) and [docs/agent-runs/phase-04/commit.txt](agent-runs/phase-04/commit.txt) (`f24125941361e49334cb78b5053994108f82c9d8`).
- **Optional live check:** `git log -1 --format='%h %ad %s' f24125941361e49334cb78b5053994108f82c9d8` -> replayed output starts `f241259 Sat Oct 3 03:50:30 2026 -0500 Phase 4: ratify Hadoop MapReduce ingestion pipeline (repair-01..06 applied; ...`. `git cat-file -t` on the hash returns `commit`.
- **Class:** PROCESS. **LIVE** for `git log`, **ARCHIVED** for the files. **AWS:** no. **Time:** 1.5 min.
- **Talking point:** the human commits each accepted phase; agents never stage or commit (`docs/agents.md`, "Topology"). The most recent gate is Phase 16: [human-gate.md](agent-runs/phase-16/human-gate.md), [commit.txt](agent-runs/phase-16/commit.txt) (`329161a05aa32344bfd86d05b927a0607bcce6a9`, type `commit`).

---

## Chapter 2. Datasets and Hadoop (about 9 minutes)

### Step 2.1 Dataset manifest, licences, samples (spec item 8)

- **Run (replayed R4, exit 0):** `bash datasets/scripts/validate-datasets.sh`. Expect `datasets: crossref, dblp, openalex, orcid, semantic_scholar`, `samples checked: 7`, `RESULT: PASS (structure, prefixes, samples, checksums); placeholders remain`.
- **Run (replayed R8, exit 0):** `cd datasets/samples && sha256sum -c SHA256SUMS`. Every line `OK`.
- **Open:** [datasets/dataset-manifest.yaml](../datasets/dataset-manifest.yaml): licence blocks for dblp (line 180: CC0 per the DTD header quote), openalex (line 482: CC0), orcid (line 596: limited non-commercial licence, not CC0, per `datasets/dataset-manifest.yaml:904`), crossref (line 726), and semantic_scholar (line 834: licence `UNVERIFIED`, not selected). Then [datasets/samples/README.md](../datasets/samples/README.md): "Every file in this directory is synthetic."
- **Viewer sees:** the manifest entries and checksums; synthetic hand-written samples. **Real-data subsets are not committed** (untracked `datasets/.work/` and the raw bucket; `TODO(human)`: decide what real records you may show given the licences, ORCID is non-commercial; do not show the raw bucket).
- **Class:** FIXTURE (samples). **LIVE.** **AWS:** no, USD 0. **Time:** 2.5 min.
- **State plainly:** the validator passes with 65 `UNVERIFIED` and 1 `PENDING` marker (66 in all) remaining (R4); strict mode fails on them (`docs/limitations.md` section 6, which counted 70 at an earlier date).

### Step 2.2 Hadoop on EMR: step `hadoop-n10000`, log and counters (spec item 9)

- **Class:** REAL-DATA EMR (Hadoop stage only). **ARCHIVED** (run of 2026-11-22/23, execution `dev-c88028a22be4-20261123T052749Z`). **AWS:** no new call and USD 0 (reading committed files). The original run's cost is in chapter 5 and the report, not here. **Time:** 3.5 min.
- **Show:** [results.md](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md), sections 1 (identity), 3 (Hadoop step) and the counters table.
- **Run these (all read-only; do not run bare `zcat` on the logs, they contain the account ID):**
  - `gzip -dc experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/S1/hadoop-step-log/controller.gz | grep -n "took 928 seconds"` -> (replayed R9) `51:2026-11-23T05:48:49.146653487Z INFO Step succeeded with exitCode 0 and took 928 seconds`.
  - `gzip -dc experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/S1/hadoop-step-log/syslog.gz | grep -n "completed successfully"` -> (replayed R10) six lines, `job_1795411912459_0001` through `_0006`, 05:34:20 to 05:48:47.
  - `gzip -dc experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/S1/hadoop-step-log/stdout.gz | grep -v outputDir | grep -E '"job"|MATCH_CANDIDATES_WRITTEN|PAIRS_WRITTEN|"INPUT_RECORDS"'` -> (replayed R11) six jobs: dblp-extract INPUT_RECORDS 10000, source-normalize 58524, identifier-keys 29354, blocking 29354, match-candidates 37393 with MATCH_CANDIDATES_WRITTEN 413699, team-pairs 29354 with PAIRS_WRITTEN 262699.
- **What the viewer should see (from `results.md` section 3):** step `hadoop-n10000` COMPLETED, 928 s, six MapReduce jobs "completed successfully"; reject, schema-failure and missing-key counters are 0 in every stage; 30 oversize blocks with 2,034 members not emitted.
- **Say plainly:** the Hadoop counters equal the local real-data rehearsal counters (`results.md` section 3, last paragraph); that equality is an observation, not an independent check. Output byte-level equality was not compared (`docs/evidence-classes.md`, Phase 4 table).
- Cluster facts if asked: `results.md` section 2 (managed scaling min 2 max 4, m5.xlarge, `NormalizedInstanceHours` 40).

### Step 2.3 n10000 versus n100000: exactly what ran and what did not

- **Class:** REAL-DATA LOCAL (laptop, explicitly not cloud elasticity) for the 100k column; REAL-DATA EMR for the 10k EMR step. They are never compared as equal. **ARCHIVED.** **AWS:** no, USD 0. **Time:** 2 min.
- **Show:** [experiments/eval/g5-v3/results/g5_perf_v3_tables.md](../experiments/eval/g5-v3/results/g5_perf_v3_tables.md) (heap-run table and "Scalability findings", lines 21-34) and [experiments/A/local-n100000/comparison.md](../experiments/A/local-n100000/comparison.md) (Hadoop tables).
- **What ran at 100k (laptop, no AWS):**
  - Hadoop, six stages, **completed**: CLI elapsed 132,682 ms at n10000 against 1,777,025 ms at n100000 (ratio 13.39); `MATCH_CANDIDATES_WRITTEN` 413,699 against 5,995,333 (ratio 14.49); `PAIRS_WRITTEN` 262,699 against 2,574,388 (`docs/evaluation.md` section 6.1, Hadoop table; `experiments/A/local-n100000/comparison.md` section 2).
  - Entity resolution **failed**. v2 policy: `java.lang.OutOfMemoryError: UTF16 String size is 1294024187, should be less than 1073741823` after 50 s (SF-1, supported by inference only). v3 policy: `java.lang.OutOfMemoryError: Java heap space` at 8g (426 s, exit 1) and at 12g (744 s, exit 1). Two attempts at 20g were stopped by the human for host memory and give no data point (`g5_perf_v3_tables.md` lines 21-24).
  - Spark at 100k was **skipped** because ER failed.
- **What did NOT run:** nothing at 100k on EMR, at any stage (the only EMR run is n10000, Hadoop only); no integrated real-data result exists at 100k. SF-3 (single-JVM `ResolveCli` holds all candidates in memory) is "CONFIRMED BEYOND 12 GB" and the human decided that distributed or partitioned ER is out of scope, so the integrated real-data run stays at n10000 (`g5_perf_v3_tables.md` line 34; `docs/evaluation.md` section 6.2).
- **Say plainly:** the 10k EMR Hadoop time (928 s) and the 10k local Hadoop CLI time (132,682 ms) are different environments and are not compared. The n10000 per-stage EMR Hadoop times are not recorded in committed evidence beyond the six job windows (`docs/evaluation.md` section 6.1).

---

## Chapter 3. ER v3 and Spark outputs (about 7 minutes)

All steps in this chapter: **ARCHIVED**, **AWS:** no, USD 0, class **REAL-DATA LOCAL** (`n10000`), unless noted. No real-data precision or recall exists (see step 3.2).

### Step 3.1 er-policy-v3 and what it changed (M1 result, clusters 5 to 2) (spec item 10, part)

- **Show:** [modules/entity-resolution/README.md](../modules/entity-resolution/README.md) lines 8-14 (er-policy-v3, reason `duplicate-source-record`, pinned replay 18 ACCEPTED / 12 CONFLICT, no v4); then [experiments/eval/g1-v2/results/g1_v2_tables.md](../experiments/eval/g1-v2/results/g1_v2_tables.md) section "v2 to v3 (same 413,699 candidates)" (line 236) and "Canonical entities (Spark outputs) and M1 duplicate-DOI" (line 254).
- **Viewer sees (copied from `g1_v2_tables.md` lines 258-266):** Researcher 39,655 in both runs; Work 10,104 (v2) against 10,095 (v3); AuthorMention 123,316 in both. M1 duplicate-DOI clusters **5 to 2**, excess works 15 to 6, excess support rows (ALL) 2,364 to 2,268 and for 2015-2023 1,182 to 1,134. v2 to v3 on the same 413,699 candidates: 18 pairs changed outcome, all WORK/EXACT_ID, CONFLICT to ACCEPTED (lines 236-251).
- **Say plainly:** v3 reduced the duplicate-DOI clusters and did not remove them; the 2015-2018 window is unchanged at 561 inflated rows (`experiments/eval/g2-v3/results/g2_v2_vs_v3.md`, M1 2015-2018 rows). The numbers describe what the policy decided; no pair has a label (`docs/evaluation.md` section 2.3). Ids: v2 ER run `run:v1:03aa19cf03437758a0da587d01b59ee5`, v3 ER run `run:v1:6041600639e130dbc343bbbc9ff1cfba` (`docs/evaluation.md` section 2.2).
- **Time:** 2.5 min.

### Step 3.2 G1 entity resolution, headline numbers and what is NOT MEASURED

- **Show:** [experiments/eval/g1-v2/results/g1_v2_tables.md](../experiments/eval/g1-v2/results/g1_v2_tables.md); narrated from [docs/evaluation.md](evaluation.md) section 2.
- **Class:** Block A is **FIXTURE** (168 constructed synthetic pairs, `er-policy-v2` only); Block B is **REAL-DATA LOCAL** label-free statistics.
- **Numbers:** Block A, ALL kinds: Labeled 131, TP 67, FP 0, TN 2, FN 0, 58 unresolved gold MATCH, precision 1.0000, recall 0.5360, F1 0.6979, coverage 0.5267 (`g1_v2_tables.md`, ALL kinds row; `docs/evaluation.md` line 86). Block B, `n10000`, 413,699 decisions: v3 ACCEPTED 222,062, REJECTED 21,914, UNRESOLVED 154,841, CONFLICT 14,882 (unresolved rate 0.3743, conflict rate 0.0360; `docs/evaluation.md` line 126).
- **NOT MEASURED, say it:** real-data precision and recall. GOLD-SET-V2 (220 real pairs) was not labelled (human decision, 2026-11-29, time). `er-policy-v3` is not evaluated on any gold set. LLM adjudication was off in the bounded run (`docs/limitations.md` section 5).
- **Time:** 1.5 min.

### Step 3.3 G2 graph correctness, v3 Spark output (spec item 10)

- **Show:** [experiments/eval/g2-v3/results/g2_v2_vs_v3.md](../experiments/eval/g2-v3/results/g2_v2_vs_v3.md) and [g2_graph_v3_tables.md](../experiments/eval/g2-v3/results/g2_graph_v3_tables.md); table in [docs/evaluation.md](evaluation.md) section 3.5.
- **Viewer sees (copied from `docs/evaluation.md` section 3.5, source `g2_v2_vs_v3.md`):** canonical works 10,104 to 10,095; coauthor edge rows 175,807 to 175,705; support rows 187,640 to 187,442; AUTHORED rows 50,815 to 50,789; researchers 39,655 and authorship 123,316 unchanged; referential-integrity violations 0 in both (all checks except one INFORMATIONAL); ID-level duplicates, self-loops and order violations 0. v3 run `run:v1:e4dbc0e76bf8faffed2a4588476375e5`, v2 run `run:v1:640666acad851b6bff49e24cb06fa7b7`. Demo path Foster to Morozov to Ghadar: length 2 in 2015-2023 in both runs (derived by breadth-first search; `paths/results` has 0 rows, `docs/evaluation.md` section 3.1).
- **Say plainly:** these are ID-level structural checks and say nothing about ER correctness; the Spark ran **locally**, never on EMR (`docs/limitations.md` section 14). Parquet trees are not committed (190 MB for v2); they are verified through file indexes (`docs/evaluation.md` section 1.1).
- **Where Spark's own outputs are documented:** [modules/spark/README.md](../modules/spark/README.md), "Outputs".
- **Time:** 2 min.

### Step 3.4 Timing of the v3 local run (optional)

- **Show:** [g5_perf_v3_tables.md](../experiments/eval/g5-v3/results/g5_perf_v3_tables.md), first table: n10000 v3 whole run 711 s (er-inputs 5, er 169, spark-v3 522, m1-check 14), all exits 0. Laptop, single run, no repeat.
- **Class:** REAL-DATA LOCAL. **ARCHIVED.** **AWS:** no. **Time:** 0.5 min.

---

## Chapter 4. Storage and runtime (about 12 minutes)

### Step 4.1 Phase 14 AWS fixture evidence: Neptune, DynamoDB state, health (spec items 11 and 12, partly)

- **Class:** **AWS-FIXTURE** (fixture data on real AWS, `dev`, commit `e33dcc9d7520`). **ARCHIVED** (11 Nov 2026). **AWS:** none now, USD 0 to show. **Time:** 2.5 min.
- **Show:** [reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md](../reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md): section 6 "Smoke results" (lines 96-118) and section 8 "Fixture load" (lines 127-138). Do **not** open `.ops/` files (git-ignored, local).
- **Viewer sees:**
  - `graph-node` PASS 200 and `graph-neighbors` PASS 200 with count 3 in each window: the Neptune read path over the loaded fixture graph (lines 115-116). The graph is 31 nodes and 50 edges, loaders exited 0 (line 138).
  - `healthz`, `readyz` PASS 200, `auth-required` PASS 401, `metrics-not-routed` PASS 404 (lines 104-107).
  - `idempotent-replay` PASS 200 with `Idempotent-Replay=true`, `idempotency-conflict` PASS 409, `missing-idempotency-key` PASS 400 (lines 112-114).
- **DynamoDB, say plainly:** there is **no frozen DynamoDB item** (run-ledger or query-session record) in the committed evidence. The only DynamoDB-related evidence is indirect: the idempotency checks above (idempotency state lives in DynamoDB per `CLAUDE.md`, "Architecture invariants"; the smoke report does not itself name the table) and the line that the DynamoDB tables remain after cleanup (report line 167). Spec item 12 has no item-level AWS evidence in the repository. If the human wants an item on camera, it is NOT AVAILABLE from archived evidence and would need an approved AWS session (see section 0, rule 4).
- **Archived smoke, honest result:** 9 of 11 checks pass in each window; `query-answered` and `claim-evidence` **FAIL** (the model returned ABSTAINED, no claim evidence IDs; report lines 110-111 and "Known issue (D-07)" line 120). The retained smoke file says `failures=2`.

### Step 4.2 API query, evidence and explain endpoints (spec items 14 and 15)

- **Class:** two parts. (a) **AWS-FIXTURE** for what ran on AWS: `POST /v1/query` returned ABSTAINED and the evidence check failed (step 4.1). (b) **FIXTURE** for the endpoint behaviour, shown by the service tests over fakes. **ARCHIVED** for (a), **LIVE** for (b) if the human runs the suites. **AWS:** no. **Time:** 3 min.
- **State plainly:** **no AWS-run answer with evidence IDs exists, and `GET /v1/explain/{queryId}` was never exercised on AWS** (the smoke script does not call it; `scripts/smoke-test.sh` lines 35, 407, 482-488 name only the evidence route; `docs/limitations.md` section 14: "There is no real-data AWS answer with evidence IDs").
- **Show the contract:** [docs/api-reference.md](api-reference.md), section 4 (`POST /v1/query`), section 6 (`GET /v1/evidence/{evidenceId}`, permission `read`), section 8 (`GET /v1/explain/{queryId}`, permission `audit`). README query examples: [README.md](../README.md#api-query-examples).
- **Show the endpoint behaviour (FIXTURE), NOT REPLAYED BY AGENT - human runs live (sbt):**
  - `sbt "services/testOnly scholarchain.services.ExplainSpec"` (class in [modules/services/src/test/scala/scholarchain/services/ExplainSpec.scala](../modules/services/src/test/scala/scholarchain/services/ExplainSpec.scala); tests at lines 17 to 207, for example "explain shows plan, stages, versions, evidence, scores, counters and verification" and "explain carries no question text, no prompt, no model output and no reasoning").
  - Example responses without sbt: [modules/services/src/test/resources/examples/explain-completed.json](../modules/services/src/test/resources/examples/explain-completed.json) and `explain-not-found.json` in the same directory.
  - Time of an individual `testOnly`: not measured by the agent; sbt start-up dominates. `TODO(human)`: time it before recording.
- **Evidence endpoint, fixture end to end:** `sbt "rag/testOnly scholarchain.rag.pipeline.QueryPipelineSpec"` (file [modules/rag/src/test/scala/scholarchain/rag/pipeline/QueryPipelineSpec.scala](../modules/rag/src/test/scala/scholarchain/rag/pipeline/QueryPipelineSpec.scala)), NOT REPLAYED BY AGENT.
- **A real-data answer** from the recorded Bedrock spike is FIXTURE class: 11 answered and 4 abstained of 15 questions, 26 of 29 claims VERIFIED ([docs/evaluation.md](evaluation.md) section 5.1, source `experiments/eval/results/g4_answers/g4_answers_tables.md`). Not real-data answers.

### Step 4.3a OFF-SCREEN dry run before step 4.3 (not recorded)

- **Decision:** the human decided (Phase 17, 2026-11-30, decision 2) that step 4.3 is LIVE and that an off-screen dry run precedes it. **NOT REPLAYED BY AGENT - human runs it before recording.**
- **Do, in order, with the camera off or on another screen:** (1) set the environment variables for the bridge off screen (the vector bucket name embeds the account ID; never type or display the values on camera); (2) run the command pattern of step 4.3 with `--dry-run` added. It prints the planned call counts and makes no AWS call (`docs/agent-runs/phase-16/review-report-16.md`, "Root cause"); (3) check the output with the account-ID rule of section 0, rule 2: `grep -c -F -f <file holding the ID, kept outside the repository> <captured output>`, and the count must be 0 before any of it is shown; (4) only then record step 4.3.
- **Class and cost:** no AWS call, USD 0. **Time:** off camera, not counted in the budget.

### Step 4.3 LIVE laptop S3 Vectors query (spec item 13)

- **Class:** **REAL-DATA LOCAL** harness against real-data vectors in S3 Vectors (this is the class `docs/evaluation.md` section 1.2 assigns to Experiment E, which calls AWS from the laptop). **LIVE today, 2026-11-30 (human decision, Phase 17, decision 2), within the USD 0.50 laptop vector cap**; if recorded later, use the ARCHIVED path below. Run step 4.3a first. The environment variables are set off screen. **NOT REPLAYED BY AGENT - human runs live.**
- **Needs AWS:** yes (Titan query embedding plus S3 Vectors `QueryVectors`), under the human's SSO profile (`scholarchain`, admin, not least-privilege: `docs/limitations.md` section 10). **Estimated cost:** one query is about USD 0.000007 by the ledger's own unit costs (derived here: `retrieval/s3vectors-query` USD 0.0038740 over 596 calls plus `retrieval/titan-billed` USD 0.00009224 over 298 calls, from [experiments/E/derived/SPEND-v2/spend-aggregate.json](../experiments/E/derived/SPEND-v2/spend-aggregate.json)). The ledger is a cap on recorded spend, not a bill; unit prices and whether `GetIndex` is billed are unverified (`experiments/E/HARNESS-E-RETRIEVAL-v1.md` section 4).
- **Spend ledger (cite on camera):** vector load USD 0.12762739158 (`spend-aggregate.json` line 16) plus retrieval USD 0.00396624 (line 10) is **USD 0.13159363** in total (sum computed here), about the USD 0.132 the human reports. Cap USD 0.50, so the remaining cap is about **USD 0.368** (0.50 - 0.1316, computed here). The cap is enforced by storage's `phase16-v2` SpendLedger (`experiments/E/HARNESS-E-RETRIEVAL-v1.md` section 4) and is covered by amendment A-4 item (c). **Do not exceed it; a live pilot of 1 to 5 queries is a negligible fraction of the remaining cap.**
- **Command pattern (human assembles the environment; the exact environment of the 2026-11-30 run is NOT archived):**
  ```
  PYTHONPATH=modules/rag/tools python experiments/E/tools/run_retrieval.py \
    --queries experiments/E/labels/E-RELEVANCE-v1/queries.jsonl \
    --labels-dir experiments/E/labels/E-RELEVANCE-v1 \
    --retriever offline_retriever_bridge:ScalaRetriever \
    --graph-run-id run:v1:e4dbc0e76bf8faffed2a4588476375e5 \
    --vector-run-id run:v1:e4dbc0e76bf8faffed2a4588476375e5 \
    --out <NEW absolute-or-relative output dir that does not exist> \
    --label "REAL-DATA (LOCAL)" --k 10 --modes vector-only --limit 1 \
    --approved-by "<decision reference>"
  ```
  Add `--dry-run` first: it prints the planned call counts and makes no AWS call (`docs/agent-runs/phase-16/review-report-16.md` "Root cause": the dry run returns before the child process starts). The flags are from `--help` (replayed R12, exit 0); the bridge environment (`SCHOLARCHAIN_E_RAG_CLASSPATH_FILE`, `SCHOLARCHAIN_E_GRAPH_RUN_DIR`, `SCHOLARCHAIN_E_KEY_INDEX`, `SCHOLARCHAIN_E_VECTOR_RUN_ID`, `SCHOLARCHAIN_E_JAVA_OPTS` with absolute `-Dscholarchain.offline.outDir`, `-Dscholarchain.offline.spendLedger`, `-Dscholarchain.offline.quotaLock`, and the `SCHOLARCHAIN_*` core configuration variables) is documented in the docstring of [modules/rag/tools/offline_retriever_bridge.py](../modules/rag/tools/offline_retriever_bridge.py) (lines 12-45). The classpath file comes from `sbt --error "export services/Runtime/fullClasspath"` (human runs sbt). The live vector run ID in `--vector-run-id` is the Spark run the vectors were loaded for (`docs/evaluation.md` section 4.0, "Setup"). **Missing from the evidence:** the verbatim command line of the 2026-11-30 full run (only `run-meta.json` is archived). `TODO(human)`: paste your working command here after a dry run.
- **What the viewer should see:** a new run directory with `run-meta.json` (retriever `scholarchain-rag-offline`, model `amazon.titan-embed-text-v2:0`, dimension 1024, `aws_profile` name), one `results-vector-only.jsonl` line with a `ranked` list of vector keys with scores, and `aws_calls` of 1 embedding and 1 QueryVectors. Keys are summary IDs that point to source records through `key-index.jsonl` ([experiments/E/labels/E-RELEVANCE-v1/](../experiments/E/labels/E-RELEVANCE-v1/)). The returned pointer fields (`evidenceIds`, `runId`, `snapshotId`) are a property of the storage vector metadata ([modules/storage/README.md](../modules/storage/README.md)); whether the offline result file prints them is not checked here, so show the `key` and map it through `key-index.jsonl`.
- **ARCHIVED path (use after 2026-11-30, or if the live call fails):** [experiments/E/raw/E-RETRIEVAL-full-20261130T015222Z/](../experiments/E/raw/E-RETRIEVAL-full-20261130T015222Z/) (`run-meta.json`, `results-vector-only.jsonl`) and the 5-query pilot [experiments/E/raw/E-RETRIEVAL-pilot-20261130T015034Z/](../experiments/E/raw/E-RETRIEVAL-pilot-20261130T015034Z/). Say "ARCHIVED, run of 2026-11-30".
- **Results of the full 293-query run (G3), REAL-DATA LOCAL, from [docs/evaluation.md](evaluation.md) section 4.0 (source `experiments/E/derived/E-RETRIEVAL-full-20261130T015222Z/e_per_mode_type.csv`):** recall@10 vector-only 0.4503 [0.4035, 0.4999], rank-fusion `rrf-v1` (exploratory) 0.8532 [0.8238, 0.8810], graph-only (ceiling, not evidence) 0.9487. All labels are structural, no human labels. Runtime `fused` mode NOT EVALUATED. The collaboration-path index holds 0 vectors.
- **Keep off screen:** the vector bucket name, the SSO login, `.ops/aws-spend/`.
- **Time:** 3 min live (JVM start-up included, not measured: `TODO(human)`).

### Step 4.4 LIVE claim-verification tests including an unsupported-claim test (spec item 16)

- **Class:** FIXTURE (tests over evidence bundles built by the real stages, scripted claims). **LIVE (human runs sbt).** **AWS:** no, USD 0. **NOT REPLAYED BY AGENT.** **Time:** 2.5 min plus the sbt start-up (not measured).
- **Command 1 (whole verifier suite):** `sbt "rag/testOnly scholarchain.rag.verify.ClaimVerifierSpec"` (file [modules/rag/src/test/scala/scholarchain/rag/verify/ClaimVerifierSpec.scala](../modules/rag/src/test/scala/scholarchain/rag/verify/ClaimVerifierSpec.scala), class declared at line 20).
- **Command 2 (the unsupported-claim tests, single test selection):** `sbt "rag/testOnly scholarchain.rag.verify.ClaimVerifierSpec -- -z \"a fabricated evidence ID\""`. The test at line 195 is named "a fabricated evidence ID: UNSUPPORTED alone, PARTIALLY_SUPPORTED next to real evidence" and asserts `VS.Unsupported` for a cited ID the bundle does not contain, and `NO_EVIDENCE_CITED` for a claim with no evidence (lines 195-204). A second unsupported case, line 177: "a metric backed only by a vector hit is refused, even when the text holds that number" (it asserts the codes `SEMANTIC_ONLY_SUPPORT` and `METRIC_GUARD_REJECTED`, line 190). The `-z` substring selection syntax is ScalaTest's and was **not replayed**; if it does not select, run command 1 and scroll to the test names.
- **Command 3 (limitation claims must be backed):** `sbt "rag/testOnly scholarchain.rag.verify.LimitationBackingSpec"` (asserts `LIMITATION_NOT_IN_EVIDENCE` is UNSUPPORTED when unbacked, `LimitationBackingSpec.scala` lines 21 and 36). `sbt "rag/testOnly scholarchain.rag.verify.MetricGuardSpec"` shows that metrics never come from vector similarity.
- **Archived counts for context:** one block of the green full run of 2026-11-29 ran 868 tests, 868 succeeded, 0 failed (block 8 of [g7_v3_tables.md](../experiments/eval/g7-v3/results/g7_v3_tables.md)). The g7-v3 blocks carry no module name, so this block is **not attributed to the rag module** here.
- **Recorded model-level unsupported claims (FIXTURE, ARCHIVED):** in the one Bedrock spike, 2 claims were UNSUPPORTED (code `SEMANTIC_ONLY_SUPPORT`) and 1 PARTIALLY_SUPPORTED, all on question S01; 26 of 29 VERIFIED (`docs/evaluation.md` section 5.1, lines 423-430). Kept as negative results.
- **Talking point:** a claim is typed fields only; the verifier compares them with stored evidence; the LLM never supplies a metric value that code does not check (`docs/limitations.md` section 2; `ClaimVerifierSpec.scala` header comment).

---

## Chapter 5. Terraform, EMR capacity, incidents, cleanup (about 11 minutes)

### Step 5.1 Terraform validate and plan evidence with checksums (spec item 18)

- **Run (replayed, no AWS):** `terraform fmt -check -recursive infra/terraform` -> exit 0 (R6). `terraform -chdir=infra/terraform/environments/dev validate` -> exit 0, `Success! The configuration is valid.` (R7). Class: FIXTURE. **LIVE.** **AWS:** no, USD 0. **Time:** 1 min.
- **Plan evidence (ARCHIVED, AWS-FIXTURE):** [reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md](../reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md) section 2 "Plan checksums" (table, lines 36-47). The last two rows: full redeploy plan `e33dcc9d7520-20261111T220835Z`, 136 add / 0 change / 5 destroy / 5 replace, `plan_sha256` `7c8462ac38a421ac4f1f1c70286056c35ab6e431b3d2d10ee24c2ca41b8bd8a7`, apply exit 0 (line 46); final S7 plan `e33dcc9d7520-20261111T230438Z`, 0/1/0/0, `plan_sha256` `c0e0fb007e868596b79216f952226edc9d912bca5030e9230d2b3bee0d6de97d`, apply exit 0 (line 47). **Say plainly:** applies 1 to 4 exited 1 and were fixed forward (lines 38-41); the final verify record has status FAIL on one cost/capacity alarm, `neptune-capacity` (`docs/evaluation.md` section 8.1).
- **Teardown plan checksum of the final run:** `plan_sha256=b6c1cd2d3bb887a74c57f9895fbc067724958bc86774a5e3b713a5e0d73e60b7`, `destroy=158` in `plan-manifest.env` (lines 6 and 13; **do not open the file on screen: line 5 holds the account ID**; show only `grep -n -E "plan_sha256|^destroy" experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/dev/cleanup-20261123T055909Z/plan-session/plan-manifest.env`, whose two output lines were checked off screen to hold no 12-digit number), `plan.sha256` in the same directory, and `Apply complete! Resources: 0 added, 0 changed, 158 destroyed.` in `apply.log` line 621 (shown only with `grep -n "Apply complete" .../plan-session/apply.log`; do not open `apply.log` itself, it contains the ID). The binary `plan.tfplan` is not committed by design (it embeds a state copy); the committed `SHA256SUMS` lists it and the verifier reports it EXPECTED-MISSING (R3).
- **Plan evidence path: ARCHIVED only (human decision, Phase 17, 2026-11-30, decision 2).** Do not run `scripts/plan.sh` live: it would be an AWS session that A-4(c) does not cover. Show the archived checksum tables above. For reference only, the script's usage line is `bash scripts/plan.sh [--env dev|staging] [--dry-run] [--var-file FILE]... [--set-var NAME=VALUE]... [--allow-dirty]`; it never applies.
- **Staging:** code, validated and tested, never applied (`infra/terraform/README.md` residual R2, line 239). OpenSearch is not implemented (step 7.3).

### Step 5.2 EMR capacity plot: scale-out measured, scale-in NOT measured (spec item 20)

- **Class:** REAL-DATA EMR (Hadoop step on the managed-scaling cluster). **ARCHIVED.** **AWS:** no, USD 0. **Time:** 2.5 min.
- **Show:** [capacity-over-time.png](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/capacity-over-time.png) (also [.svg](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/capacity-over-time.svg) and [capacity-series.tsv](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/capacity-series.tsv)), or the evaluation copy [g5_emr_capacity.png](../experiments/eval/results/plots/g5_emr_capacity.png). Narrative: [results.md](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md) section 4.
- **Viewer sees (copied from `results.md` section 4 table):** ContainerPending 0 at 23:33, 6 at 23:34, 208 at 23:36 (peak); CoreNodesRequested 2 to 4 at 23:37; CoreNodesRunning 2 to 3 at 23:40 and 4 at 23:41; ContainerPending 0 from 23:50; CoreNodesRequested back to 2 at 23:50 (a request, not a removal). Request-to-running lag 240 s (`docs/evaluation.md` section 6.1). Times are UTC-6.
- **Say this on camera, verbatim in substance:** **scale-out MEASURED; scale-in NOT MEASURED.** CoreNodesRunning stayed at 4 until the cluster was terminated (termination initiated 23:52:56, cluster end 23:55:13); only the requested count fell. The elasticity gate "one scale-out and one scale-in" is **PARTIALLY MET** (`results.md` sections 4 and 9; `docs/limitations.md` section 15). One run, n10000, driven by the Hadoop step on a run that later FAILED; no fixed-size comparison, so no speed-up claim.
- **Reproduce the figure (no AWS; Python and matplotlib, not replayed by the agent):** `python experiments/exp-a-emr/tools/plot_capacity.py --raw-dir experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/S1 --out-dir <new dir>` (from `results.md` section 10; write to a new directory, never over the frozen plot).
- **CloudWatch dashboard (spec item 19):** the dashboard is defined in Terraform at [infra/terraform/modules/monitoring/main.tf](../infra/terraform/modules/monitoring/main.tf) line 462 (`aws_cloudwatch_dashboard`). **No screenshot or export of the rendered dashboard is archived in the repository** (a file search under `infra/terraform/modules` finds only the definition; the capacity plot above is built from exported CloudWatch metrics, not from the dashboard). The stack is torn down, so a live dashboard cannot be shown without a new approved AWS session (A-4 item c). State this plainly on camera. `TODO(human)`: if you hold a dashboard screenshot from Phase 14 or 15, it is not in the repository and must not be presented as part of this evidence.
- **ECS scaling observation (sub-class REAL-DATA (AWS dev, ECS observation; no EMR data)):** [experiments/exp-s2-scaling/runs/exp-s2-scaling-ee492b089463-20261121T074204Z/results.md](../experiments/exp-s2-scaling/runs/exp-s2-scaling-ee492b089463-20261121T074204Z/results.md): flat, no scaling event, 72 of 467 designed samples (`docs/limitations.md` section 16). Show only if asked. **Do not open this `results.md` on screen: line 12 contains the account ID.** Quote the numbers from `docs/limitations.md` section 16 instead, or show a filtered view made off screen first (`grep -n -v -F -f <ID file kept outside the repository> <that results.md>`).

### Step 5.3 Incidents: 15-INC-01, 15-INC-02, 15-INC-03 (spec item 21)

- **Class:** REAL-DATA EMR (15-INC-02 part A, 15-INC-03); 15-INC-01 is n/a (a partial-stack failure with no data run); 14-INC-01 is AWS-FIXTURE; process records. **ARCHIVED.** **AWS:** no. **Time:** 3 min.
- **Show:** [15-INC-01](incidents/15-INC-01.md) (pointer to [the canonical report](incidents/2026-11-18-s1-partial-stack-left-running.md): "S1 apply failed and the partial dev stack ran unattended for about 21 h"), [15-INC-02](incidents/15-INC-02.md) (pointer file; it holds no account ID, checked 2026-11-29. It points to the canonical report `docs/incidents/2026-11-21-session2-emr-step-argv-and-budget.md`: EMR step failed on its argv, and the budget limit was exceeded. **Do not open the canonical report on screen: line 13 contains the account ID.** Show the pointer file and quote its summary instead), [15-INC-03](incidents/15-INC-03.md). The 15-INC-01 canonical report was checked and holds no account ID.
- **One failure and recovery story to narrate (15-INC-03):** the ER step `er-n10000` FAILED after 8.2 s with `UnsupportedClassVersionError` (class file 61.0, the default `java` on PATH recognised up to 52.0), detected by the Step Functions task failure; the state machine ran `TerminateClusterHAfterFailure` and `FailPipeline`; the stack was torn down (158 destroyed). Status: **FIXED, NOT RE-VALIDATED ON EMR** (no EMR re-check is approved; `docs/incidents/15-INC-03.md`, Status row; `docs/limitations.md` section 14). The fix was proven only on fixtures (`docs/limitations.md` section 14, fixture evidence sentence).
- **Also say:** 15-INC-02 part B (budget) is OPEN (`docs/limitations.md` section 20 table). The incident file `docs/incidents/2026-11-10-s9-snappy-native-lib.md` covers the Phase 14 snappy failure (S9), fixed with an app-owned `/tmp` volume (`docs/agent-runs/phase-14/human-gate-close.md`). The spec's example failure types (poison message to the DLQ, task loss) were designed in experiment F and **NOT RUN** (`docs/limitations.md` section 17).

### Step 5.4 Cost disclosure on one slide

- **Show:** [experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md) section 8: the human note `Nov23 usage 1.0038 = credit; session ~1.00 (cap 2.00); gross ~28.2 (ceiling 30.06); out-of-pocket 0` (`raw/S1/timeline.txt` line 14). That note is historical (read through 2026-11-23). **Speak the current figure: gross USD 28.99 through 2026-11-29 (September 0.64, October 0.64, November 27.71; 0.64 + 0.64 + 27.71 = 28.99), the human's Cost Explorer reading of 2026-11-30 00:34 CST (Phase 17 decisions, decision 1). Credit equals Usage in every month, so out-of-pocket is USD 0. November may adjust slightly as final charges post. The laptop activity (USD 0.132 of the USD 0.50 cap) is already included.** It is a human reading, not a billing export. Instructor exception D-27, ceiling USD 30.06 (`docs/agents.md`, Amendment A-4). **Class:** n/a. **ARCHIVED.** **Time:** 0.5 min.

### Step 5.5 Cleanup or resource inventory evidence (spec item 22)

- **Inventory path: ARCHIVED only (human decision, Phase 17, 2026-11-30, decision 2).** Do not run `scripts/cleanup.sh inventory` live: it is an AWS read that A-4(c) does not cover. For reference only, the usage line from the script header is `bash scripts/cleanup.sh inventory --env dev [--session-dir DIR] [--label before|after]`; `--help` was replayed (R12), exit 0. Inventory output holds the account ID: never show it unfiltered.
- **`apply` and `empty-buckets` are HUMAN-ONLY.** No agent runs them; on camera, name them and do not run or type them in an agent session (the guard also blocks Bash commands that mention them).
- **ARCHIVED inventory of the last teardown (REAL-DATA EMR run, `dev`):** directory [experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/dev/cleanup-20261123T055909Z/](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/dev/cleanup-20261123T055909Z/): `before-inventory.tsv` (536 lines), `after-inventory.tsv` (317 lines), `cleanup-report.txt`. Counts of report lines starting with REMAINS 149, REMOVED 219, UNEXPECTED 168 (R13). **Account ID is inside these files: show only the counts via `grep -c "^REMAINS" ...`, not the file contents.**
- **Retained by design (data tier):** four S3 buckets, ECR repository, KMS key and two secrets, per [results.md](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md) section 7 (the report lines list them with object counts).
- **Say plainly:** the 168 `UNEXPECTED` lines are, per the human's D-38 reading, stale resource-tagging-index entries for deleted resources; the human's direct-check outputs are **not frozen** in the evidence, so this rests on the human's statement (`results.md` section 7).
- **Class:** REAL-DATA EMR (the run it tears down). **Time:** 1.5 min.

### Step 5.6 Reproduction scripts and local bounded run (spec item 17)

- **Show:** the scripts under `scripts/` (listing: `check.sh`, `package.sh`, `plan.sh`, `deploy.sh`, `smoke-test.sh`, `rollback.sh`, `run-bounded-pipeline.sh`, `run-experiment.sh`, `archive-evidence.sh`, `cleanup.sh`, `verify-raw-evidence.sh`, `collect-scaling-evidence.sh`); README sections [Reproducing the agentic workflow](../README.md#reproducing-the-agentic-workflow) and "Bounded local exercise (no AWS)" (README line 144).
- **Run (replayed, no AWS):** `bash scripts/run-bounded-pipeline.sh --help` -> exit 0 (R12): "start the Step Functions bounded pipeline ... with an approved scale and cost". The script makes AWS writes only in `prepare`/`start` and is operated by deploy-engineer after human approval. Do not run `start`.
- **`bash scripts/check.sh`:** NOT REPLAYED BY AGENT (it runs the full gate; the header says the selftest replay takes about 16 minutes on Windows Git Bash, `scripts/check.sh` line 48). No agent operates `scripts/check.sh`, `package.sh` or `archive-evidence.sh` (human or orchestrator only, `docs/agents.md`).
- **Clean-checkout bounded run, say plainly:** a bounded run on AWS from a fresh clone was **not achieved**: the final EMR run stopped at the ER step. The local bounded exercise on real `n10000` exists (REAL-DATA LOCAL, [experiments/A/raw/LOCAL-REHEARSAL/README.md](../experiments/A/raw/LOCAL-REHEARSAL/README.md); [experiments/A/local-v3-n10000/results.md](../experiments/A/local-v3-n10000/results.md)). A clean-checkout `sbt -J-Xmx6g -J-Xss4m clean check` is the human's own run (Phase 17 constraint 6; [limitations](limitations.md) section 28).
- **Class:** FIXTURE. **LIVE** for `--help`. **AWS:** no for what is shown. **Time:** 1.5 min.

---

## Chapter 6. Evaluation and live raw-evidence verification (about 8 minutes)

### Step 6.1 Headline numbers G1 to G7, each linked

All ARCHIVED, AWS: no, USD 0. Show [docs/evaluation.md](evaluation.md) (status table at line 11) and the result file named in each row. Do not add to or round these numbers on camera.

| Group | Headline (copied) | Class | Source |
|---|---|---|---|
| G1 ER | Synthetic gold (168 pairs), ALL kinds: precision 1.0000, recall 0.5360, F1 0.6979, coverage 0.5267 (policy-logic check only). Real data `n10000`, v3: unresolved rate 0.3743, conflict rate 0.0360. **Real-data precision/recall NOT MEASURED.** | FIXTURE (Block A) and REAL-DATA LOCAL (Block B) | [g1_v2_tables.md](../experiments/eval/g1-v2/results/g1_v2_tables.md); `docs/evaluation.md` lines 86 and 126 |
| G2 graph | v3: canonical works 10,095, coauthor edge rows 175,705, referential-integrity violations 0; M1 duplicate-DOI clusters 5 to 2 | REAL-DATA LOCAL | [g2_v2_vs_v3.md](../experiments/eval/g2-v3/results/g2_v2_vs_v3.md), [g2_graph_v3_tables.md](../experiments/eval/g2-v3/results/g2_graph_v3_tables.md) |
| G3 retrieval | 293 queries: recall@10 vector-only 0.4503, rank-fusion `rrf-v1` (exploratory) 0.8532, graph-only 0.9487 (ceiling, not evidence); paired rank-fusion minus vector-only recall@10 +0.4029 [0.3625, 0.4457]. Runtime `fused` NOT EVALUATED; no human labels. | REAL-DATA LOCAL | [e_per_mode_type.csv and e_paired.csv](../experiments/E/derived/E-RETRIEVAL-full-20261130T015222Z/); `docs/evaluation.md` lines 304-306 |
| G4 answers | Spike: PLAN schema valid 15/15, SYNTHESIZE 10/10, claims VERIFIED 26/29 (0.8966), 11 answered / 4 abstained of 15 questions ran of 28 benchmark questions (target 30 not met). Human ratings NOT PERFORMED. | FIXTURE | [g4_answers_final_label.md](../experiments/eval/g4-final/results/g4_answers_final_label.md); `docs/evaluation.md` lines 423-430 |
| G5 performance | EMR Hadoop step 928.2 s COMPLETED; scale-out MEASURED (running 2 to 3 to 4); **scale-in NOT MEASURED**; query load NOT EVALUATED; local Hadoop 10k to 100k ratio 13.39; ER at 100k FAILED (OOM at 8g and 12g) | REAL-DATA EMR and REAL-DATA LOCAL (never summed) | [g5_perf_tables.md](../experiments/eval/results/g5_perf/g5_perf_tables.md), [g5_perf_v3_tables.md](../experiments/eval/g5-v3/results/g5_perf_v3_tables.md) |
| G6 factory | Phases 1 to 15: 73 reviewer report files, 45 APPROVE / 24 REQUEST_CHANGES / 4 unparsed; 0 critical, 46 major; 85 repair files (regex counts, lower bounds). Phase 16: 15 review files, 10 APPROVE, 5 REQUEST_CHANGES, 0 critical, 9 major. | PROCESS | [g6_factory_tables.md](../experiments/eval/results/g6_factory/g6_factory_tables.md), [g6-v2](../experiments/eval/g6-v2/results/g6_phase16_tables.md); `docs/evaluation.md` sections 7.1 and 7.2 |
| G7 reproducibility | Green incremental full `sbt check` 2026-11-29: 5,904 tests, 0 failed, 1 canceled, 377 suites, 0 aborted, 4073 s. Three earlier full runs failed and were repaired (6, 1 and 1 failed tests). The human's clean-checkout run 2026-11-30: 5,904 run, 1 canceled, 1 failed before the test-only fix (`RefreshSpec` race; fixed; then a fresh clone of `7a3f2a4` passed `clean check` with the flags: EXIT=0, every module 0 failed, log human-local; limitations section 29). | PROCESS (the tests that ran are FIXTURE) | [g7_v3_tables.md](../experiments/eval/g7-v3/results/g7_v3_tables.md); `docs/evaluation.md` section 8.2 |

- **Plots to show (optional):** [g5_emr_capacity.png](../experiments/eval/results/plots/g5_emr_capacity.png), [g5_local_scaling_ratio.png](../experiments/eval/results/plots/g5_local_scaling_ratio.png), [g6_reviewer_verdicts.png](../experiments/eval/results/plots/g6_reviewer_verdicts.png).
- **Say plainly:** G3 `graph-only` shares its rules with the relevance labels, so its 1.0 nDCG@10 is a ceiling by construction, not retrieval quality (`docs/evaluation.md` section 4.0). G4 is spike-based on a FIXTURE with 15 of the 28 benchmark questions. G1 Block A is synthetic. Group 6 counts are regex counts over reports and are not a defect rate.
- **Time:** 5 min.

### Step 6.2 LIVE `bash scripts/verify-raw-evidence.sh --clone`

- **Run:** `bash scripts/verify-raw-evidence.sh --clone` (replayed R3: exit 0, 11.9 s). **Class:** FIXTURE (checks committed evidence). **LIVE.** **AWS:** no, USD 0 (it clones the repository into a temporary directory and removes it; no AWS or Terraform call, per the script header). **Time:** 1 min including the pause.
- **Expect (as replayed):** one `SUMS <path> OK=n FAILED=0 EXPECTED-MISSING=n` line per `SHA256SUMS*` file, then `TOTAL sums=44 OK=1210 FAILED=0 EXPECTED-MISSING=1` and `RESULT PASS`. The one EXPECTED-MISSING entry is `dev/cleanup-20261123T055909Z/plan-session/plan.tfplan` (not committed by design). Exit codes: 0 pass, 1 a FAILED entry, 2 usage or environment error (script header).
- **Caveat to say:** `--clone` verifies the committed HEAD. If the Phase 17 documents are not yet committed at recording time, they are not part of what it checks. The totals (44 files, 1210 entries) will change if new `SHA256SUMS` files are committed; re-run before recording and update the numbers you say aloud.
- Optional: `bash scripts/verify-raw-evidence.sh --help`.

---

## Chapter 7. Limitations (about 4 minutes)

All ARCHIVED, AWS: no, USD 0, class n/a (statements about the other chapters). **Show:** [docs/limitations.md](limitations.md) and [docs/evaluation.md](evaluation.md) section 10 ("Missing data / NOT EVALUATED", 36 rows). Each statement below was checked against the cited file; none was re-measured.

### Step 7.1 Not measured and not evaluated (state each)

- Scale-in: NOT MEASURED (`docs/evaluation.md` section 10 row 10; `docs/limitations.md` section 15).
- Query load, concurrent clients: NOT EVALUATED, no load test was run (section 10 row 11).
- Real-data ER precision and recall: NOT MEASURED, GOLD-SET-V2 not labelled (rows 1 and 27; `docs/limitations.md` section 18).
- ER, Spark and the loaders on EMR: never ran (15-INC-03; row 12). Spark ran only locally.
- ER and Spark at n100000: ER failed, Spark skipped, distributed ER out of scope by human decision (SF-3; row 13; step 2.3).
- Runtime `fused` retrieval mode: NOT EVALUATED; `rank-fusion` is exploratory; no human relevance labels; collaboration-path index has 0 vectors (rows 5, 33, 34).
- Answer quality: spike-based on a FIXTURE, 15 of 28 benchmark questions, no human ratings; the 30-question target is NOT MET (rows 7 to 9; `docs/limitations.md` section 18).
- Cost is a human note, no billing export (row 15; `docs/limitations.md` section 11).
- Experiments B, C, D, E (harness only, then E run in Phase 16 as G3) and F: B, C, D and F NOT RUN (`docs/limitations.md` section 17). `TODO(human)`: confirm the E wording with the current `docs/limitations.md` before speaking, because section 17 was written before the Phase 16 G3 run.

### Step 7.2 Open defects and accepted exceptions (cite, do not explain at length)

- ER launcher fix not re-validated on EMR (section 14). 15-INC-02 part B (budget control) OPEN (section 20).
- 14 DBLP works with only a `doi.ieeecomputersociety.org` link have a null `doi`, recorded not fixed (section 21).
- Titan embedding client lives in `storage`, not `rag` (section 22); rag's offline code uses storage's local Parquet readers (section 23); the offline retrieval main is outside the services read-only contract (section 24); the services image has no logging configuration, so on a redeployment it would send DEBUG logs to CloudWatch (not verified, nothing is deployed now); accepted by the human as a disclosed limitation (2026-11-30), no redeploy is planned, fix required before any redeploy (section 25).
- Admin SSO profile used for experiment execution and the laptop vector activity, not least-privilege (section 10).
- `validate-agent-files.sh` warns about 4 unpinned MCP servers (R5).

### Step 7.3 Optional components not implemented, verified

- **OpenSearch: not implemented.** A search of `modules/storage/src` and `modules/services/src` for "opensearch" finds nothing; `modules/core` holds only an optional endpoint key (`modules/core/src/main/scala/scholarchain/core/config/Config.scala` line 239, `"optional tier"`), and the stack module states "Nothing here creates OpenSearch" (`infra/terraform/modules/stack/main.tf` line 6). `docs/architecture.md` line 149 lists it "not implemented".
- **Staging was never applied:** `infra/terraform/README.md` residual R2, line 239: "Staging is never applied in this account." (`environments/staging` is code, validated and tested.)
- **Semantic Scholar is in the manifest but not selected**, with licence `UNVERIFIED` (`datasets/dataset-manifest.yaml` line 834; R4).
- **LLM adjudication in entity resolution was off** in the bounded run (`docs/limitations.md` section 5).
- **Time:** 4 min for chapter 7. `TODO(human)`: closing statement, thanks, and the `/clear` and restart disclosure the Phase 17 prompt (constraint 4) asks to include in the final report.

---

## Cross-reference: the 22 spec items

| # | Spec item (`docs/course-spec.md:2896-2917`) | Chapter and step | Live or archived | Notes |
|---|---|---|---|---|
| 1 | Private repository structure | 0.1 | LIVE | privacy is `TODO(human)` to state |
| 2 | Agent ownership map | 1.1 | LIVE (open file) | |
| 3 | At least one agent role file | 1.1 | LIVE | two files shown |
| 4 | Dangerous-command hook blocking a probe | 1.2 | LIVE | blocked, not executed |
| 5 | Test-stop hook or equivalent gate | 1.3 | LIVE (`--check`) | sbt part is human |
| 6 | Phase report and repair record | 1.4, 1.5 | ARCHIVED, `git log` LIVE | Phase 4 loop and gate |
| 7 | Clean `sbt check` result | 1.3 (step d) | LIVE if run, else ARCHIVED (5,904 tests) | clean-checkout variant is the human's own; its 2026-11-30 run had 1 failed test before the test-only fix (fixed; the clean-checkout gate of `7a3f2a4` then passed, EXIT=0; limitations section 29) |
| 8 | Dataset manifest and actual source samples | 2.1 | LIVE | samples are synthetic; real subsets not committed |
| 9 | Hadoop execution evidence and counters | 2.2, 2.3 | ARCHIVED (REAL-DATA EMR) | |
| 10 | Spark execution evidence and graph outputs | 3.1, 3.3, 3.4 | ARCHIVED (REAL-DATA LOCAL) | Spark never ran on EMR |
| 11 | Neptune graph query | 4.1 | ARCHIVED (AWS-FIXTURE) | graph-node and neighbors smoke checks; stack is torn down |
| 12 | DynamoDB run or query record | 4.1 | **NOT AVAILABLE as item-level evidence** | only indirect idempotency checks; stated plainly |
| 13 | S3 Vectors query returning source pointers | 4.3 | **LIVE today** (human, AWS, laptop vector activity; off-screen dry run 4.3a first); ARCHIVED if recorded after 2026-11-30 | cap USD 0.50, about 0.368 remaining |
| 14 | Complete user query through the API | 4.2 | ARCHIVED (AWS-FIXTURE: ABSTAINED) and FIXTURE tests | no answer with evidence IDs on AWS |
| 15 | Evidence and explain endpoints | 4.2 | FIXTURE tests (human runs sbt); AWS evidence route check FAILED | explain never run on AWS |
| 16 | Claim verification incl. unsupported claim | 4.4 | LIVE (human, sbt) | exact `testOnly` commands given |
| 17 | Reproduction scripts, replay instructions, clean-checkout bounded run | 5.6 (and README) | LIVE (`--help`) | AWS bounded run from a clean checkout not achieved |
| 18 | Terraform plan or deployed-resource evidence | 5.1 | LIVE (`fmt`, `validate`), ARCHIVED (plan checksums) | plan evidence is ARCHIVED only (human decision, 2026-11-30); no live `plan.sh` |
| 19 | CloudWatch elasticity dashboard | 5.2 | **definition only; rendered dashboard NOT archived** | stated plainly |
| 20 | Scale-out and scale-in evidence | 5.2 | ARCHIVED (REAL-DATA EMR) | scale-out measured, scale-in NOT measured |
| 21 | One failure and recovery example | 5.3 | ARCHIVED | 15-INC-03 (fixed, not re-validated on EMR) |
| 22 | Cleanup or resource inventory evidence | 5.5 | ARCHIVED only (human decision, 2026-11-30); no live `inventory` | `apply` and `empty-buckets` are HUMAN-ONLY |

## Time budget (approximate, on camera)

| Chapter | Minutes | Notes |
|---|---|---|
| 0 Intro | 3 | |
| 1 Agentic factory | 9 | plus the `sbt check` wait (4073 s archived), which should be cut |
| 2 Datasets and Hadoop | 9 | |
| 3 ER v3 and Spark | 7 | |
| 4 Storage and runtime | 12 | includes the live step 4.3 (3 min); the off-screen dry run 4.3a is not on camera and is not counted; sbt start-up time not measured; `TODO(human)` |
| 5 Terraform, EMR, incidents, cleanup | 11 | steps 5.1 and 5.5 are archived only (no live AWS time) |
| 6 Evaluation and verify | 8 | |
| 7 Limitations | 4 | |
| **Total** | **about 63** | `TODO(human)`: cut to the planned video length; the minutes are the author's estimates, not measurements. |

## Suggested live-versus-archived checklist for the day of recording

1. Before recording: `git status` (clean tree is required by the deploy and experiment scripts, not by this demo), `bash .claude/hooks/verify-tests-ran.sh --check` (FRESH), `bash scripts/verify-raw-evidence.sh --clone` (PASS), `terraform -chdir=infra/terraform/environments/dev validate`.
2. Human decisions (Phase 17, 2026-11-30, decision 2): step 4.3 (laptop vector query, A-4(c), cap USD 0.50) is LIVE and is allowed only on or before 2026-11-30; steps 5.1 and 5.5 use the ARCHIVED path only (section 0, rule 4).
2a. Off screen, before step 4.3: set the environment variables off screen, run step 4.3a (the dry run), and check its output with `grep -c -F -f <ID file kept outside the repository> <captured output>` (the count must be 0). Before opening any raw file: `grep -c -F -f <ID file kept outside the repository> <path>`; for `*.gz` use `gzip -dc <file> | grep -c -F -f <idfile>`; also check the output of filtered commands and of the live run (4.3) (section 0, rule 2).
3. Close or hide: `.ops/`, the bucket-bearing files listed in section 0, terminal environment, SSO windows.
4. Record the sbt steps (1.3, 4.2, 4.4) in one block so JVM start-up is paid once; then cut waiting time.
