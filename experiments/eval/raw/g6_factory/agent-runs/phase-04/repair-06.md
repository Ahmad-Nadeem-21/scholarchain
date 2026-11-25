# Phase 4 repair-06: N1 resolved by documentation (hadoop-engineer)

Assembled by the orchestrator per `docs/agent-runs/README.md`, "Repair records".

## Trigger

code-reviewer's re-review (`repair-05.md`, "Re-review", verdict APPROVE) raised new minor N1:

> Whether `coauthor.shared_names` is present now depends on `pairs.max-team-size`. That setting is not part of `featureVersion`, `candidateId` ... or `provenance.policyVersion`. ... two runs over the same inputs with max-team-size 50 and 5000 emit MatchCandidates with the same `candidateId` and the same `featureVersion` but different feature maps.

Human decision (the human's answer to the orchestrator): **resolve N1 by documentation, with no ID
or version change.** Log N2-N5 as known risks. No re-review loop.

## Blocked agent and owning agent

No agent was blocked. Owner: hadoop-engineer.

## Work order given to the owner (verbatim)

````text
WORK ORDER: Phase 4, repair-06 (hadoop-engineer). Fresh context. Documentation-only change.

## Context
- Phase 4: `docs/agent-runs/phase-04/prompt.md`. Module: `modules/hadoop/**`.
- code-reviewer APPROVED the Phase 4 diff after repair-05. It raised one new minor finding, N1. The human chose to resolve N1 by documentation only: no ID change and no version change.
- Current state: `sbt check` exits 0 (core 229, hadoop 135, crossModuleTests 245), and the marker is fresh.

## N1 (the reviewer's evidence)
Whether `coauthor.shared_names` is present now depends on `pairs.max-team-size`, which bounds the per-mention coauthor context in `blocking/BlockingJob.scala:154-155`. That setting is not part of:
- `featureVersion` (`hadoop-mc-features-v1`),
- `candidateId` (`MatchCandidateId.of(..., Version)`, `matching/MatchFeatures.scala:124`),
- `provenance.policyVersion`.

So two runs over the same inputs with different caps can emit MatchCandidates with the same `candidateId` and `featureVersion` but different feature maps. Within one run the setting is fixed and digested in `_RUN_INPUTS.json`, and `contentHash` differs between such runs.

## Task
Documentation only. Do not change behaviour, IDs, versions, or tests.
1. In `matching/MatchFeatures.scala`, on the feature list or the `coauthor.shared_names` definition, state that under `hadoop-mc-features-v1` the presence of `coauthor.shared_names` is a function of the run setting `pairs.max-team-size`.
2. Add the same statement to the README's MatchCandidate section, and say that consumers comparing candidates across runs must use `runId` or `provenance.contentHash` together with `candidateId`. `_RUN_INPUTS.json` records the setting for each run.
3. Mark it "Human-approved decision (Phase 4, repair-06): N1 resolved by documentation; no ID or version change."

## Finish
- Format with `hadoop/scalafmtAll` only.
- Run `sbt check`. It must exit 0, because a comment change still makes the marker stale. Report its actual output.
- Do not stage or commit.
- Use the structured final report format from docs/agents.md.
````

## Owner's final report (verbatim)

````text
STATUS: COMPLETE
OWNER: hadoop-engineer
WORK ORDER: Phase 4, repair-06. Resolve N1 by documentation only, with no change to behaviour, IDs, versions, or tests.

## 1. Summary
I documented N1 in two places, the `MatchFeatures` scaladoc and the module README. Under `hadoop-mc-features-v1`, whether `coauthor.shared_names` is present depends on the run setting `pairs.max-team-size`. Consumers comparing candidates across runs must pair `candidateId` with `runId` or `provenance.contentHash`, and `_RUN_INPUTS.json` records the setting for each run. Both places carry the label "Human-approved decision (Phase 4, repair-06): N1 resolved by documentation; no ID or version change." `sbt check` exited 0 and the marker is fresh.

## 2. Artifacts changed
- modified: `C:\Users\konum\Documents\scholarchain\modules\hadoop\src\main\scala\scholarchain\hadoop\matching\MatchFeatures.scala`. Added a "Run-setting dependence (N1)" paragraph to the object scaladoc, right after the MENTION_MENTION `coauthor.shared_names` definition. Only comments changed.
- modified: `C:\Users\konum\Documents\scholarchain\modules\hadoop\README.md`. Added a bullet right after the "MatchCandidate provenance" bullet, in "Decisions that are not match policy".
- FILES CREATED: none. Nothing was deleted and no tests changed.

## 3. Tests/commands run
- `sbt hadoop/scalafmtAll`: exit 0. "scalafmt: Formatting 1 Scala sources (...modules\hadoop)... [success] Total time: 4 s".
- `sbt check` (output in a scratchpad log): EXIT=0.
  - core: "Tests: succeeded 229, failed 0, canceled 0, ignored 0, pending 0 / All tests passed."
  - hadoop: "Tests: succeeded 135, failed 0, canceled 0, ignored 0, pending 0 / All tests passed."
  - crossModuleTests: "Tests: succeeded 245, failed 0, canceled 0, ignored 0, pending 0 / All tests passed."
  - "markTestRun: all checks passed; wrote C:\Users\konum\Documents\scholarchain\.claude\.last-test-run"
  - "[success] Total time: 312 s (0:05:12.0)"
- `bash .claude/hooks/verify-tests-ran.sh --check`: exit 0. "FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source."
- I did not rerun the local bounded pipeline. With only comments and README text changed, the job outputs cannot differ.

## 4. Gate status
- `sbt check`: PASS (evidence above).
- No behaviour changed, so the other gates carry over from repair-05 without a rerun: at least two real MapReduce jobs, record-boundary handling, pair-generation fixtures, visible counters and rejects, repeat-run equivalence, and provenance in samples. The 135 hadoop tests still pass.
- No new feature test was needed because no behaviour changed. Test-engineer adversarial cases and code review are still pending for this repair.

## 5. BLOCKED-ON
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none

## 6. Open issues
- The work order mentions the README's MatchCandidate section, but the README has no section with that title. I placed the statement in the existing MatchCandidate bullets under "Decisions that are not match policy", next to the provenance bullet, and cross-referenced the "Coauthor context bound" bullet there.
- The docs say `contentHash` differs between runs with different caps. That rests on the reviewer's evidence and on `contentHash = ContentHash.of(left._2 + "\n" + right._2)` (MatchFeatures.scala, in `candidate`), which hashes the serialized members, including their coauthor context. I did not re-verify it with a two-run experiment.
- Nothing else changed from repair-05: job graph, key-value contracts, partition counts, reject outputs, output paths, and size bounds. No requests were declined.

## 7. Handoff to orchestrator
VALIDATION RESULTS: marker FRESH (exit 0).
ASSUMPTIONS: the README placement is equivalent to the "MatchCandidate section" in the work order.
RISKS: none beyond N1 itself, which is now documented.
MANUAL ACTION REQUIRED: the human reviews and commits. Nothing was staged or committed.
NEXT GATE: route to code-reviewer to confirm N1 is closed by these documentation changes, then Phase 4 acceptance by the human.
````

## Gate rerun evidence

After this report, the orchestrator ran the final consolidated gate itself (`commands.md` §3):
`sbt -batch -no-colors check` exit 0, with core 229, hadoop 135 and crossModuleTests 245. Then
`bash .claude/hooks/verify-tests-ran.sh --check` gave FRESH, exit 0.

## Re-review

None was run. The human chose to resolve N1 by documentation, with no re-review loop. The change is
comment and README text only. hadoop-engineer asked for a re-review in its report, and that request
is left for the human at the phase gate.

## Outcome

Resolved by documentation, as the human decided.
