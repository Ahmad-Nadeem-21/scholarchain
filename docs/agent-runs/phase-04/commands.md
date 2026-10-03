# Phase 4 deterministic command output

Run by the orchestrator (the main session) through the Bash tool (Git Bash) on the human architect's
Windows machine. The working directory is the repository root `C:/Users/konum/Documents/scholarchain`.
Entries are in chronological order. Where output was filtered (`grep`, `tail`), the filter is shown
in the command, and only the printed lines are reproduced. Nothing was edited. No secrets appear in
any output below. The orchestrator ran no network command and no AWS or EMR command.

Section 3 is the final consolidated gate run, after the last source change of the phase. It is the
evidence the Phase 4 gate relies on. Sections 1-2 are the intermediate marker checks cited in
`agent-report.md` and the repair records. Each was run after an agent reported COMPLETE, or before
routing.

Agent-run command output (`sbt check` runs inside subagents, selftests, the bounded fetch) is quoted
in each agent's verbatim report. It is not repeated here.

## 1. Starting state (before Phase 4 work)

```text
$ git log --oneline -5   (from the session's starting snapshot)
dab8147 Record Phase 3 ratified commit hash
423fb2b Phase 3: ratify dataset manifest and core data contracts (repair-01 applied; N1-N3 and nits 7-12 logged as known risk)
56f7c84 Record Phase 2 ratified commit hash
6fe56e0 Phase 2: ratify sbt build and repository skeleton (repair-01 applied; m1/n1/n2 logged as known risk)
7260aac Phase 1: close post-ratification probes against repair-05 (bac7819)
```

Working tree: clean.

## 2. Intermediate marker checks (orchestrator)

Each entry is `bash .claude/hooks/verify-tests-ran.sh --check`. All printed exactly:

```text
FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.
exit=0
```

| # | When | Accompanying check |
|---|---|---|
| 2.1 | After hadoop-engineer dispatch #1 (BLOCKED-ON) | `git status --short`: `?? docs/agent-runs/phase-04/`, `?? modules/hadoop/` |
| 2.2 | After hadoop-engineer dispatch #3 (COMPLETE) | `git status --short`: only `modules/core/**` (M), core wire resources (??), `docs/agent-runs/phase-04/`, `modules/hadoop/` |
| 2.3 | After hadoop-engineer repair-02 follow-up (COMPLETE) | `git status --short` filtered for paths outside `modules/hadoop/`, `tests/`, `docs/agent-runs/phase-04/`: only `modules/core/**` |
| 2.4 | Before test-engineer round 2 resume (after the usage-limit stop) | `find tests -name '*.scala' -newer .claude/.last-test-run -not -path '*/target/*'` printed nothing (no partial files) |
| 2.5 | After hadoop-engineer repair-04 (COMPLETE) | `git status --short` filtered as in 2.3: only `modules/core/**` |
| 2.6 | After domain-engineer repair-05 (COMPLETE) | none |
| 2.7 | After hadoop-engineer repair-05 (COMPLETE) | none |
| 2.8 | After test-engineer repair-05 (COMPLETE) | none |

While an agent was still building, the Stop hook refused the orchestrator's own stop four times
because sources were newer than the marker. Each time the orchestrator ended with
`STATUS: BLOCKED-ON <the building agent>`, as `CLAUDE.md` requires, and did not run `sbt check` at
the same time as the agent's build.

## 3. Final consolidated gate (after repair-06, the last source change)

```text
$ sbt -batch -no-colors check > <scratchpad>/final-check.log 2>&1; echo "exit=$?"
exit=0

$ grep -E "welcome to sbt|verifyBuildPins|verifySourceCoverage|Total number of tests run|Suites: completed|Tests: succeeded|All tests passed|markTestRun|\[success\]|\[error\]|LOCAL-RUN-STATS" <scratchpad>/final-check.log
[info] welcome to sbt 1.10.11 (Eclipse Adoptium Java 17.0.20.1)
[success] Total time: 5 s, completed Oct 2, 2026, 11:30:30 PM
[success] Total time: 0 s, completed Oct 2, 2026, 11:30:30 PM
[info] verifyBuildPins: 11 dependencies pinned from the ledger
[success] Total time: 0 s, completed Oct 2, 2026, 11:30:30 PM
[info] verifySourceCoverage: all 98 Scala/Java sources are checked
[success] Total time: 0 s, completed Oct 2, 2026, 11:30:30 PM
[success] Total time: 3 s, completed Oct 2, 2026, 11:30:33 PM
[info] verifyBuildPins: 11 dependencies pinned from the ledger
[info] verifySourceCoverage: all 98 Scala/Java sources are checked
[info] Total number of tests run: 229
[info] Suites: completed 7, aborted 0
[info] Tests: succeeded 229, failed 0, canceled 0, ignored 0, pending 0
[info] All tests passed.
LOCAL-RUN-STATS maxTeamSize=3 largestPairExpansion=3 largestBlock=11 (mention-surname-initial: 'tamarind|b') blocks=22 matchCandidates=251 features=coauthor.shared_names,dblp_key.equal,doi.equal,initials.compatible,name.normalized.equal,orcid.equal,source_author_id.equal,title.normalized.equal,venue.id.equal,work.same,year.delta
[info] Total number of tests run: 135
[info] Suites: completed 18, aborted 0
[info] Tests: succeeded 135, failed 0, canceled 0, ignored 0, pending 0
[info] All tests passed.
[info] Total number of tests run: 245
[info] Suites: completed 28, aborted 0
[info] Tests: succeeded 245, failed 0, canceled 0, ignored 0, pending 0
[info] All tests passed.
[info] markTestRun: all checks passed; wrote C:\Users\konum\Documents\scholarchain\.claude\.last-test-run
[success] Total time: 311 s (0:05:11.0), completed Oct 2, 2026, 11:35:44 PM

$ bash .claude/hooks/verify-tests-ran.sh --check; echo "verify-exit=$?"
FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.
verify-exit=0

$ git rev-parse HEAD
dab81470165d46a77ca52590c5c634e18c89b8a3

$ git status --short --untracked-files=normal
 M datasets/dataset-manifest.yaml
 M datasets/schemas/dblp-xml.md
 M datasets/scripts/lib/extract_sample.py
 M datasets/scripts/selftest.sh
 M modules/core/src/main/scala/scholarchain/core/ids/StableIds.scala
 M modules/core/src/main/scala/scholarchain/core/json/WireCodec.scala
 M modules/core/src/main/scala/scholarchain/core/model/Enums.scala
 M modules/core/src/main/scala/scholarchain/core/model/Records.scala
 M modules/core/src/main/scala/scholarchain/core/model/SchemaVersions.scala
 M modules/core/src/main/scala/scholarchain/core/validation/Validation.scala
 M modules/core/src/test/scala/scholarchain/core/EnumWireSpec.scala
 M modules/core/src/test/scala/scholarchain/core/Fixtures.scala
 M modules/core/src/test/scala/scholarchain/core/StableIdsSpec.scala
 M modules/core/src/test/scala/scholarchain/core/ValidationSpec.scala
 M modules/core/src/test/scala/scholarchain/core/WireContractSpec.scala
?? datasets/scripts/lib/__pycache__/
?? docs/agent-runs/phase-04/
?? modules/core/src/test/resources/wire/negative/
?? modules/core/src/test/resources/wire/v1/match-candidate.json
?? modules/core/src/test/resources/wire/v1/publication-mention-team.json
?? modules/core/src/test/resources/wire/v1/source-author-profile-s2.json
?? modules/core/src/test/resources/wire/v1/source-author-profile.json
?? modules/core/src/test/resources/wire/v2/
?? modules/core/src/test/scala/scholarchain/core/CoreSources.scala
?? modules/core/src/test/scala/scholarchain/core/RecordStrictnessSpec.scala
?? modules/core/src/test/scala/scholarchain/core/TestRegistrationSpec.scala
?? modules/hadoop/
?? tests/
```

Ownership check on that status: every changed path is under `datasets/**` (dataset-engineer),
`modules/core/**` (domain-engineer), `modules/hadoop/**` (hadoop-engineer), `tests/**`
(test-engineer), or `docs/agent-runs/phase-04/` (human-owned evidence, assembled by the
orchestrator). `datasets/scripts/lib/__pycache__/` is a generated artifact that must not be
committed. The human removes it, because a subagent's deletion was denied by the permission system.

```text
$ bash datasets/scripts/validate-datasets.sh 2>&1 | tail -4; echo "validate-exit=${PIPESTATUS[0]}"
  UNVERIFIED datasets.semantic_scholar.privacy_notes[2]
  UNVERIFIED datasets.semantic_scholar.limitations[0]
  UNVERIFIED datasets.semantic_scholar.limitations[1]
RESULT: PASS (structure, prefixes, samples, checksums); placeholders remain, see markers above
validate-exit=0

$ bash datasets/scripts/selftest.sh 2>&1 | tail -2; echo "selftest-exit=${PIPESTATUS[0]}"

selftest: 51 passed, 0 failed
selftest-exit=0
```

## 3a. ORCID form check on the fetched 1 MiB DBLP prefix (human request, 2026-10-03)

The human asked whether the scheme-less form `orcid.org/<iD>`, which repair-05 flags as malformed,
appears in the approved 1 MiB prefix (untracked,
`datasets/.work/dblp/dblp.xml.gz.first-1048576-bytes.decompressed-prefix.xml`). Only aggregate
counts were printed, never values. The first attempt combined the counts into one command with
several `$(...)` substitutions inside quoted strings. guard-dangerous refused it (rule
`opaque-write-argument`, documented over-block, limitation 23), and it was not executed. The counts
were then rerun as separate commands with literal paths:

```text
$ grep -o 'orcid="[^"]*"' <prefix> | wc -l
2051
$ grep -oE 'orcid="[0-9]{4}-[0-9]{4}-[0-9]{4}-[0-9]{3}[0-9Xx]"' <prefix> | wc -l
2051
$ grep -oiE 'orcid="[^"]*orcid\.org[^"]*"' <prefix> | wc -l
0
$ grep -oiE "orcid='[^']*'" <prefix> | wc -l
0
$ grep -oi 'orcid\.org' <prefix> | wc -l
0
```

Here `<prefix>` stands for the literal path above. Result: all 2051 values are bare iDs, and the
scheme-less form never appears. The prefix holds only `reference/` records (see `repair-05.md`,
Part 3), so this is not a claim about the full dump. The scheme-less form stays a known risk, as
the human decided.

## 4. Gate summary (from `prompt.md`)

| Gate item | Status | Evidence |
|---|---|---|
| At least two real MapReduce jobs | Met (six jobs) | `agent-report.md` §2; review-report "Real MapReduce jobs: met" |
| DBLP parser handles record boundaries | Met | Split tests in hadoop and `tests/**`; `DblpRealLayoutSpec` |
| Pair generation for 1, 2, 3 and larger author lists | Met | `PairExpansionSpec`, `GiantTeamSpec` |
| Counters and reject outputs visible | Met | `CounterReconciliationSpec`; review-report |
| Repeat runs give equivalent output | Met | `LocalPipelineSpec`, `DeterminismSpec`, `ReducerValueOrderSpec` |
| Sample results contain provenance | Met | `HadoopOutputStrictDecodeSpec`; review-report |
| test-engineer adversarial cases (XML, Unicode, missing-field, duplicate-ID, common-name, giant-team) | Met | `test-report.md` §1-§4 |
| code-reviewer APPROVE | Met | `repair-05.md`, "Re-review" |
| `sbt check` | Pass, exit 0 | Section 3 above |
