# Phase 17 human gate: RATIFIED

Ratified by the human on 2026-11-30 (statement at the end of this file). The accepted commit hash is in commit.txt. This file began as the orchestrator's draft v2 and its addenda; all content below is kept as the record, and these header edits were made by the orchestrator at the human's instruction.

- Run status: RATIFIED by the human, 2026-11-30 (built from draft v2 and its addenda). Deadline Mon 2026-11-30 20:00 CST (instructor's final due time).
- Base commit: `b4165c0` (main). Every Phase 17 change is uncommitted in the working tree.
- Scope (human constraint 1): documentation and release artifacts only. **No production code, test, script, Terraform or constitutional file was changed** (code-reviewer P17-RV1, ownership check).

## Work orders

| WO | Agent | Result | Report |
|---|---|---|---|
| P17-D1 | documentation-engineer | `docs/demo-script.md` (chapters 0-7, 22-item cross-reference) | [agent-report.md](agent-report.md) |
| P17-T1 | test-engineer | Frozen gate g7-v3 confirmed, no sbt run | [test-report.md](test-report.md) |
| P17-D2 | documentation-engineer | The full doc set, plus new `reports/final-report.md` and `docs/deliverables.md` | [agent-report.md](agent-report.md) |
| P17-R1 | deploy-engineer | `reports/releases/release-phase17-final.{md,json}` (record only) | [agent-report.md](agent-report.md) |
| P17-RV1 | code-reviewer | REQUEST_CHANGES: 0 critical, 2 major (1 DOC, 1 CODE latent), 7 minor, 5 nit | [review-report.md](review-report.md) |
| P17-D3 | documentation-engineer | Repaired DOC findings 1, 3-14 | [agent-report.md](agent-report.md) |
| P17-RV2 | code-reviewer | **APPROVE**: 0 critical, 0 major, 3 minor, 2 nit | [review-report.md](review-report.md) |
| P17-D4 | documentation-engineer | RV2 M1, M2, N1, N2, plus disclosure of M3. **Result: see the addendum below.** | [agent-report.md](agent-report.md) |

## Gate evidence

- **Tests (constraint 6):** FROZEN EVIDENCE, g7-v3.
  - `sbt check` on 2026-11-29: 5,904 run, 0 failed, 1 canceled, 377 suites, 0 aborted, 4073 s.
  - The marker is FRESH. No source file is newer than the marker, and Phase 17 changed no sources.
  - g7-v3 records no commit SHA, so coverage of HEAD is inferred from file mtimes.
  - **Pending, human:** `sbt clean check` from a clean checkout. Compare its result against 5,904 / 0 / 1 / 377.
- **Raw evidence:** `bash scripts/verify-raw-evidence.sh --clone`: PASS (44 sums, 1,210 OK, 0 FAILED, 1 EXPECTED-MISSING). Replayed by documentation-engineer on 2026-11-29.
- **Factory checks** (replayed): `validate-agent-files.sh` exit 0 (4 warnings), `terraform fmt -check` and `validate` exit 0.
- **Link check:** 704 links in P17-D2, 0 broken. 240 links after P17-D3, 0 broken.

## Findings disclosed, not fixed (constraint 1)

- **Services logging gap** (review-16 #3 / Q4; P17-RV1 #2). Rated **major, latent, not critical**.
  - What it is: the services image has logback-classic with no `logback.xml`. ECS sends stdout to CloudWatch, so on any redeploy it would log at DEBUG.
  - Open question: whether AWS SDK v2 logs SigV4 request details at DEBUG. If it does, this becomes critical on redeploy.
  - Must be fixed before any redeploy. Owners: service-engineer and build-engineer. Disclosed in `docs/limitations.md` §25, threat-model T18, the runbook and the README.
- **M3:** `CauseChainSpec.scala:17-18` holds the real account ID as a "planted" test value. Owner: storage-engineer. Disclosed in `docs/limitations.md`.
- **Release record wording:** `reports/releases/release-phase17-final.md:229` says the image "sends" DEBUG logs. It should say "would send, on deployment (not verified)". The human accepted the record as is (decision 5).
- **Other deferred items:** all code findings from `deferred-to-phase-17.md` are listed in `docs/limitations.md` §26.

## Human decisions (Phase 17, 2026-11-30)

The decisions below are copied verbatim from the human's message of 2026-11-30:

> (1) Cost figure: Cost Explorer gross through 2026-11-29 = USD 28.99 (Sep 0.64, Oct 0.64, Nov 27.71; read 2026-11-30 00:34 CST; Credit equals Usage every month; out-of-pocket USD 0; instructor-exception ceiling USD 30.06). November may adjust slightly as final charges post; say so. The laptop activity (USD 0.132 of the 0.50 cap) is already included in that gross. Update the final report, demo script and README; remove the 28.2/28.3 TODO.
> (2) Demo: steps 5.1 (plan.sh) and 5.5 (cleanup.sh inventory) use the ARCHIVED path. Step 4.3 is LIVE today (laptop S3 Vectors query, within the USD 0.50 cap), with the environment variables set off-screen because the bucket name embeds the account ID; add an off-screen dry-run step before it.
> (3) No account-ID redaction (private repo; identifier, not secret; consistent with Phase 16 decision 5).
> (4) Services logging gap: accepted as a disclosed limitation; no redeploy is planned.
> (5) Release record line 229: accepted as-is; the gate notes the correct wording "would send, on deployment (not verified)".
> (6) I fill the TODO(human) items myself (email, course, tag, SHA, video link, narration, cleanup date).
> (7) D20 → PARTIAL: cite the three session-teardown before/after inventories (cleanup-20261119T072331Z, cleanup-20261121T082146Z, cleanup-20261123T055909Z), their direct checks, and the retained-state explanation; the final full cleanup (including the 9,862 S3 Vectors and the data tier) is planned for 2026-12-15, after grading and the instructor's archival approval. D19 → PENDING until I add the video link.
> A-2 label: record in the gate as a factory note only; no constitutional change.
> A human `sbt clean check` from a clean checkout of b4165c0 is running now; I will add its result to the gate.
> No further review.

How each decision was applied:

| # | Applied by | Where |
|---|---|---|
| 1 | documentation-engineer, P17-D5 | `reports/final-report.md`, `docs/demo-script.md`, `README.md`. The 28.2 vs 28.3 TODO is removed. The parts add up: 0.64 + 0.64 + 27.71 = 28.99. |
| 2 | P17-D5 | `docs/demo-script.md`: steps 5.1 and 5.5 show archived evidence. Step 4.3 runs live, after the new off-screen dry-run step 4.3a. |
| 3 | P17-D5 | `docs/limitations.md` §8 and the other docs now state that no redaction will be done. The demo still keeps the ID off screen. |
| 4 | P17-D5 | `docs/limitations.md` §25 and the docs that cross-reference it now say the gap is accepted as a disclosed limitation and that no redeploy is planned. |
| 5 | this gate | `reports/releases/release-phase17-final.md:229` is accepted as is. **Correct wording: "would send, on deployment (not verified)".** The record itself is unchanged. |
| 6 | human | The human fills in the `TODO(human)` placeholders. |
| 7 | P17-D5 | `docs/deliverables.md`: D20 is PARTIAL, citing the three session-teardown inventories, with the final full cleanup planned for 2026-12-15. D19 stays PENDING until the video link is added. |

**Human clean-checkout gate:** the human is running `sbt clean check` from a clean checkout of `b4165c0`. superseded: see the final addendum, final clean-checkout gate PASSED. To compare, the frozen g7-v3 gate recorded 5,904 tests run, 0 failed, 1 canceled, 377 suites.

## Notes for factory-engineer (not fixed: constitutional)

- `docs/agents.md:162-164` still lists A-2 as "proposed", while CLAUDE.md treats it as in force. **Human decision: record it as a factory note only. There is no constitutional change.**
- Guard over-blocks seen in Phase 17, all fail-closed, and nothing was executed:
  - `find modules ... -exec ls`, rule `constitutional-file-write`.
  - Prose or heredocs naming protected files, rules `constitutional-file-write` and `secret-read`.
  - A python loop and a bash for-loop computing hashes, rules `opaque-write-argument` and `opaque-command-head`.

## Process disclosure (constraint 4)

"/clear was sometimes used between phases instead of a full restart; ratified constitutional changes (A-4, A-5, agent files) may not have been reloaded until the full restart on 2026-11-29; those changes only tightened rules." This text is verbatim in `reports/final-report.md:57`.

## Manual actions required (human)

- Run `sbt clean check` from a clean checkout.
- Fill in the `TODO(human)` placeholders.
- Record the video using `docs/demo-script.md`.
- Commit Phase 17 and record the hash in `commit.txt`.
- Tag the release.
- Write `human-gate.md` with the ratification statement.
- Run the final cleanup (human-only `cleanup.sh empty-buckets` and `apply`) once grading evidence is safe. Vectors in S3 Vectors are idle cost; see runbook cleanup gaps C1 and C2.

## Addendum: P17-D4 result

P17-D4 is COMPLETE. Re-review findings M1, M2, N1 and N2 are fixed in `docs/demo-script.md`, `docs/limitations.md` and `docs/runbook.md`, and M3 is disclosed in `docs/limitations.md` §26. The link check found 0 broken links out of 146. The touched files contain 0 occurrences of the account ID. These repairs were **not re-reviewed** by code-reviewer. The last review verdict is P17-RV2 APPROVE. A further re-check is available if the human wants one.

## Addendum: P17-D5 result (2026-11-30)

P17-D5 is COMPLETE. Decisions 1, 2, 3, 4 and 7 are applied, with 0 broken links and no account ID in the touched files. There was no further review, per the human.

**D20 gap, for the human:** the repository tracks before/after inventories only for `cleanup-20261123T055909Z`. `cleanup-20261119T072331Z` and `cleanup-20261121T082146Z` have no tracked inventory files (the orchestrator checked with `git ls-files`). For those two, `docs/deliverables.md` cites the recorded decisions and incident reports instead. If the human holds those inventories, for example in `.ops/dev/`, adding them would make D20's citation complete.

**Factory note:** `docs/agents.md` still quotes cumulative gross as "about 28.2". This is a dated quote, now superseded by the human's 28.99 reading. There is no constitutional change.

## Addendum: the human's clean-checkout `sbt clean check` (2026-11-30)

- **Attempt 1: FAILED.** Command: cold `sbt -batch clean check` from a clean clone of `b4165c0`, run on 2026-11-30.
  - sbt itself ran out of memory (`java.lang.OutOfMemoryError: Java heap space`) while compiling the test sources of `tests/` and `modules/storage`. No test ran.
  - The repository sets no sbt heap: there is no `.jvmopts` or `.sbtopts`, and `SBT_OPTS` is empty. Incremental builds have never hit this error.
  - Log: `C:/Users/konum/sc-clean-check.log`. It is on the human's machine, not in the repository.
  - Recorded by the human. P17-D6 documents it in the README prerequisites, `docs/runbook.md` and `docs/limitations.md`. There is no build change: a tracked `.jvmopts` would be build-engineer's work and is out of scope.
- **Attempt 2:** `sbt -J-Xmx6g -J-Xss4m -batch clean check`. Log: `C:/Users/konum/sc-clean-check-r2.log`.
  - **Result (recorded by the human, 2026-11-30): FAILED, 1 test.**
    - **Counts:** 5,904 tests ran, matching g7-v3. 1 canceled, **1 failed**.
    - **Failing test:** services `RefreshSpec`, "a tick that swaps the run while a request is in flight leaves that request on its own run". At `RefreshSpec.scala:88` the request got the new run `bbbb…` instead of `aaaa…`.
    - **Reproduced:** it fails 3/3 when run alone in the clone, also in the main repo, and in a fresh shell with no `SCHOLARCHAIN_` or `AWS_` variables.
    - **Earlier pass:** it passed in the green gate of 2026-11-29 16:30, in 117 ms (`.ops/sbt-check-p16cs6.log:3396`). Failing runs take 1.3–2.2 s.
    - **Log:** `C:/Users/konum/sc-clean-check-r2.log`, human-local.
  - **Diagnosis (service-engineer P17-S1, read-only; nothing changed, nothing run):**
    - **Root cause: a race in the test.** It is not clock-dependent or date-dependent.
    - **What the test assumes:** it waits for job phase RUNNING (`:72`) and assumes the pipeline has already pinned its graph session.
    - **What actually happens:**
      - RUNNING is set first, by `board.markStarted` (`QueryService.scala:319-320`).
      - The worker then runs `QuerySessions.begin` (`QueryPipeline.scala:262-280`).
      - Only after that does it pin the session, through `graph.current()` (`QueryPipeline.scala:395`).
      - Meanwhile the test thread swaps the run to `bbbb` and ticks (`:75-77`). So a request that has not yet started pins `bbbb`.
    - **Why it passed before:** the window is milliseconds in a warm JVM and up to seconds in a cold one. That is inferred, not measured.
    - **Clock and date:** there is no date dependence. ManualClock uses a fixed epoch (`TestKit.scala:475`), and no services-classpath source changed after the gate.
    - **Classification:** test flaw. **No production defect was found.** The invariant that an in-flight request stays on its run holds once the session is taken (`PortRefresher.scala:61-63, 211-219`).
    - **Confidence:** high that the test premise is wrong. Medium to high that this race is the observed cause.
    - **Proposed fix:** not implemented, per the human's no-code rule for Phase 17. It is a test-only change in `RefreshSpec.scala`, owned by service-engineer. Wait for `rig.plannerLlm.calls.get >= 1`, with a bound, before swapping the run and ticking. Prove the fix with 3 cold-JVM isolated runs plus one full-suite run, then a green `sbt check`.
    - **Other tests with the same pattern** (possible cold-JVM flakiness): `ExplainSpec.scala:106` and `JobsSpec.scala:30,92`. Timing-dependent: `RefreshSpec.scala:116-133`, `QuerySpec.scala:22`, `LifecycleSpec.scala:88,92`, `SpecSupport.scala:24`.
  - **Gate status:** the frozen incremental gate g7-v3 (2026-11-29) is green. The human's clean-checkout gate (2026-11-30) is **not green**: 1 test failed. The failure is diagnosed as a test flaw and is disclosed in `docs/limitations.md` and in the final report's failures section (P17-D8). Fixing it needs a human decision to allow a test-only change.
- **Note:** the frozen g7-v3 gate was an incremental `sbt check`, not a clean build. Attempt 2 is the first clean-build evidence.

## Follow-up 1 (D20 evidence)

The human asked for the two older teardown directories (`.ops/dev/cleanup-20261119T072331Z/` and `.ops/dev/cleanup-20261121T082146Z/`) to be frozen next to `cleanup-20261123T055909Z`. The freeze covers text files only, with no plan binaries, and each directory gets a SHA256SUMS. This was routed to experiment-engineer as P17-X1, because the target is under `experiments/**`. After that, `docs/deliverables.md` D20 will be updated to cite all three teardowns. D20 status stays PARTIAL, and the final full cleanup is planned for 2026-12-15. **Result:** see the next addendum.

## Addendum: follow-ups 1 and 2 done (P17-X1, P17-D6, P17-D7), 2026-11-30

- **P17-X1 (experiment-engineer), freeze of the two older teardowns:** COMPLETE.
  - Location: next to the 2026-11-23 teardown, under `experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/dev/`. The two new directories are `cleanup-20261119T072331Z/` and `cleanup-20261121T082146Z/`.
  - Contents of each: 14 text files, a README, and its own SHA256SUMS. `cmp` shows the copies are byte-exact, and `sha256sum -c` passes 15/15.
  - Excluded: `plan.tfplan`, which is binary. So `plan.sha256` cannot be checked from the frozen copy.
  - Secrets check: no credentials found.
  - Existing evidence is unchanged.
  - **The two directories are untracked until the human commits them.** After that commit, `verify-raw-evidence.sh` will discover their SUMS files (sums=46 expected, not verified).
- **P17-D7 (documentation-engineer), D20:**
  - `docs/deliverables.md` D20 now cites all three teardowns, and the status stays PARTIAL. The cleanup-report counts are:
    - `cleanup-20261119T072331Z`: removed 209, remains 149, unexpected 117.
    - `cleanup-20261121T082146Z`: removed 222, remains 149, unexpected 140.
    - In all three reports, the 149 remaining resources are the data tier, kept by design.
  - The final full cleanup is planned for 2026-12-15.
  - The remaining `sbt clean check` lines are updated to `sbt -J-Xmx6g -J-Xss4m clean check`.
  - The README's "6 GB" wording is now labelled an inference from the flag, not a measurement.
- **P17-D6 (documentation-engineer), heap finding:** covered in the clean-checkout addendum above, and in `docs/limitations.md` §28.
- Checks: 0 broken links, and 0 12-digit numbers in the touched docs. No sbt and no AWS calls were run, and there was no further review, per the human.
- **Still `TODO(human)`:** the result of attempt 2 (see the clean-checkout addendum).

## Addendum: RefreshSpec test-only fix (human-authorised), 2026-11-30

The human's decision, verbatim: "Authorised: service-engineer implements the test-only RefreshSpec.scala fix exactly as diagnosed (no production code, no other files) ... (2) D04: keep DONE; downgrade to PARTIAL only if the clean re-run fails."

This is the one code change in Phase 17. It is an exception to constraint 1, made by the human's own decision.

- **P17-S2 (service-engineer):** changed `modules/services/src/test/scala/scholarchain/services/RefreshSpec.scala` only (7 lines added, 1 replaced; checked with `git diff --stat -- modules`). After the RUNNING wait, the test now waits up to 10 s for `rig.plannerLlm.calls.get >= 1` before it swaps the run. No production code changed. The same-pattern tests are listed and were not changed.
- **P17-T2 (test-engineer):**
  - `sbt -J-Xmx6g "services/testOnly *RefreshSpec"`: 6 runs, all exit 0. Each run: 6 succeeded, 0 failed. That gives at least 5 valid sequential passes.
  - `sbt -J-Xmx6g "services/test"`: exit 0, 17 suites, 233 succeeded, 0 failed.
  - Marker: **STALE** until `sbt check` runs.
  - **java.exe PID 51112** appeared during the runs and is still alive, at about 3.9 GB. It is unidentified and was not killed. **The human should identify it.**
- **P17-RV3 (code-reviewer, the one allowed pass):** **APPROVE**.
  - The wait is a sufficient precondition, and the invariant is now tested more strictly.
  - Minor, outside the diff: a related latent race in `ExplainSpec.scala:106` and `JobsSpec.scala:33-35` (`queryId` may be null just after RUNNING). Not changed.
  - Unverified: scalafmt may want the `while`/`sleep` lines merged. Only `sbt check` will show this.
- **Status:** test fixed (test-only). Pending the clean-checkout re-run. D04 stays DONE. Downgrade it to PARTIAL if the clean re-run fails.
- **P17-D9 (documentation-engineer):** updating `docs/limitations.md` §29, the final report and the cross-references to this status.
- **Clean-checkout re-run:** `TODO(human)`. Run `sbt -J-Xmx6g -J-Xss4m clean check` on the committed fix. That run also checks the format and refreshes the marker.

## Addendum: final clean-checkout gate PASSED (2026-11-30)

The human's result, verbatim: "Final clean-checkout gate: `sbt -J-Xmx6g -J-Xss4m -batch clean check` on a fresh clone of 7a3f2a4 (includes the RefreshSpec test-only fix), 2026-11-30 ~03:07–04:xx: EXIT=0, every module 0 failed (log C:/Users/konum/sc-clean2.log)."

- **Gate status: PASSED.** The clean-checkout `sbt check` passed after the test-only fix. It also ran the scalafmt check, so the formatting question raised in P17-RV3 is resolved.
- **History, kept:**
  - Attempt 1: sbt OOM at the default heap (§28).
  - Attempt 2: 5,904 tests ran, 1 failed (the RefreshSpec race, §29).
  - Then the test-only fix (P17-S2), with P17-T2 passing and P17-RV3 APPROVE.
  - Then this pass.
- **Per-module counts:** not given by the human. They are in the human-local log `C:/Users/konum/sc-clean2.log`, which is not in the repository.
- **D04:** DONE (human decision 2).
- **Commit:** `7a3f2a4` is a real commit on `main`; the orchestrator checked it with `git cat-file`. Its message is "phase-17: documentation, final report, …, RefreshSpec race test-only fix (§29); reviews APPROVE".
- **Marker note (orchestrator check, 2026-11-30):**
  - The clean check ran in a separate clone. So `.claude/.last-test-run` in the working repository was not refreshed.
  - `bash .claude/hooks/verify-tests-ran.sh --check` here still reports STALE for `RefreshSpec.scala` (rc=1).
  - That is a fact about the timestamp in this working copy, not a test result. Under the CLAUDE.md definition of done, the working repository's marker would need an `sbt -J-Xmx6g check` run here. Whether to run one is the human's choice.
- **Uncommitted after `7a3f2a4`:** the docs and evidence updates made since that commit (the P17-D9 and P17-D10 cross-references, and this gate draft and the reports).
- **Still open (human):**
  - Identify PID 51112.
  - Fill in the `TODO(human)` items.
  - Commit the remaining doc updates.
  - Write `human-gate.md` and `commit.txt`.
- **P17-D10 (documentation-engineer):** recording the pass in `docs/limitations.md` §28 and §29, the final report, README, deliverables and the cross-references. Result: see `agent-report.md`.

Ratified by Ahmad Nadeem (anade7@uic.edu) on 2026-11-30. Reviewed: Phase 17 documentation set, final report, demo script, deliverable index, release manifest, review reports (final APPROVE), and the clean-checkout gate (sbt -J-Xmx6g -J-Xss4m clean check on a fresh clone of 7a3f2a4: EXIT=0 after the test-only RefreshSpec fix). Accepted with the limitations disclosed in docs/limitations.md (incl. §25 services logging gap, §28 clean-build heap, §29 RefreshSpec race fixed) and D20 PARTIAL pending final cleanup on 2026-12-15. Process disclosures: /clear used between some phases; commit 7a3f2a4 was made before the orchestrator's RefreshSpec review was reported; the final working-copy sbt check was restarted after duplicate starts (the final log is from one clean run). The one Phase 17 code change, the test-only RefreshSpec.scala fix (P17-S2, reviewed APPROVE in P17-RV3), was authorised by me as an exception to the docs-only scope.

