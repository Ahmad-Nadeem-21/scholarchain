# Phase 4 agent reports

Assembled by the orchestrator (the main session). Per `docs/agent-runs/README.md`, each owning
agent's final report appears verbatim, in invocation order. No hidden model reasoning,
scratchpad content, or private transcript is stored.

Phase 4 ran a long repair loop. To avoid duplicating text, this file holds the two primary
implementation reports from hadoop-engineer. Every other owner report appears verbatim in the
repair record that triggered it, and every test-engineer report is in `test-report.md`.

## Invocation order (all routed by the orchestrator; no subagent invoked another)

| # | Agent | Work order | STATUS | Report location |
|---|---|---|---|---|
| 1 | hadoop-engineer | Phase 4 dispatch #1 | BLOCKED-ON domain-engineer | Section 1 below |
| 2 | domain-engineer | repair-01 (core contracts) | BLOCKED-ON hadoop-engineer | `repair-01.md` |
| 3 | hadoop-engineer | dispatch #3 (adapt to new core) | COMPLETE | Section 2 below |
| 4 | test-engineer | adversarial round 1 | BLOCKED-ON hadoop-engineer (D1-D9) | `test-report.md` §1 |
| 5 | domain-engineer | repair-02 (decision comments) | BLOCKED-ON hadoop-engineer | `repair-02.md` |
| 6 | hadoop-engineer | repair-02 (D1-D9) | BLOCKED-ON human (Greek folding) | `repair-02.md` |
| 7 | hadoop-engineer | repair-02 follow-up (Greek) | COMPLETE | `repair-02.md` |
| 8 | test-engineer | adversarial round 2 (stopped by a usage limit, resumed) | BLOCKED-ON hadoop-engineer (D10-D13) | `test-report.md` §2 |
| 9 | hadoop-engineer | repair-03 (D10-D13) | BLOCKED-ON human (final sigma) | `repair-03.md` |
| 10 | test-engineer | sigma literals and round 3 | BLOCKED-ON hadoop-engineer (D14, D15) | `test-report.md` §3 |
| 11 | hadoop-engineer | repair-04 (D14, D15) | COMPLETE | `repair-04.md` |
| 12 | code-reviewer | first review | REQUEST_CHANGES | `review-report.md` |
| 13 | domain-engineer | repair-05 core part | COMPLETE | `repair-05.md` |
| 14 | dataset-engineer | DBLP format questions | COMPLETE | `repair-05.md` |
| 15 | dataset-engineer | bounded 1 MiB DBLP read (human-approved) | COMPLETE | `repair-05.md` |
| 16 | dataset-engineer | extractor boundary fix (stopped by a usage limit, resumed) | COMPLETE | `repair-05.md` |
| 17 | hadoop-engineer | repair-05 hadoop part (stopped by a usage limit, resumed) | COMPLETE | `repair-05.md` |
| 18 | test-engineer | repair-05 test part | COMPLETE | `test-report.md` §4 |
| 19 | code-reviewer | re-review | APPROVE | `repair-05.md` |
| 20 | hadoop-engineer | repair-06 (N1 documentation) | see `repair-06.md` | `repair-06.md` |

The marker checks the orchestrator ran after each COMPLETE report are in `commands.md`.

---

## 1. hadoop-engineer (dispatch #1)

Work order: the Phase 4 work order (`prompt.md`) plus these orchestrator constraints: no AWS or
EMR; shared contracts go to domain-engineer; match policy belongs to entity-resolution-engineer;
nothing hardcoded; build changes go to build-engineer; no edits under `tests/**`.

Orchestrator verification after the report: `bash .claude/hooks/verify-tests-ran.sh --check`
gave FRESH, exit 0. `git status --short` showed only `?? docs/agent-runs/phase-04/` and
`?? modules/hadoop/`.

```text
STATUS: BLOCKED-ON
OWNER: hadoop-engineer
WORK ORDER: Phase 4, raw ingestion and Hadoop MapReduce (orchestrator dispatch #1), docs/agent-runs/phase-04/prompt.md

## 1. Summary
I built five real MapReduce jobs and ran them with Hadoop's LocalJobRunner over datasets/samples: dblp-extract, source-normalize, identifier-keys, blocking and team-pairs. `sbt check` passes: hadoop has 50 tests, core has 139, and the marker is FRESH. Work-order job 5 (MatchCandidate feature construction) is not built. Pair records also cannot carry author positions. Both are because core contracts are missing, so I am returning BLOCKED-ON domain-engineer.

## 2. Artifacts changed (all created; everything is in modules/hadoop/**)
- C:\Users\konum\Documents\scholarchain\modules\hadoop\README.md (job documentation kept in the module)
- Main code, under modules/hadoop/src/main/scala/scholarchain/hadoop/:
  - HadoopPipeline.scala: job graph and the Tool entry point.
  - common/: Settings, Counters, RejectRecord, JobSupport (partitioner, output guard, job builder), EntityReducer, WorkBuilder, TextNorm, BoundedGroup.
  - dblp/: DblpRecordScanner, DblpXmlInputFormat, DblpEntities, DblpRecordParser, DblpNormalizer, DblpExtractJob.
  - sources/: Js, SourceNormalizers, SourceNormalizeJob.
  - ids/IdentifierKeysJob.scala, blocking/BlockingJob.scala, teams/PairExpansion.scala, teams/TeamPairJob.scala.
- Tests, under modules/hadoop/src/test/scala/scholarchain/hadoop/:
  - Suites: LocalPipelineSpec, common/TextNormSpec, dblp/DblpRecordScannerSpec, dblp/DblpParseSpec, sources/SourceNormalizersSpec, teams/PairExpansionSpec.
  - testkit/: LocalHadoop, PermissionlessLocalFs, PipelineFixture, Works.
- A temporary SpikeSpec.scala was created and then deleted.
- FILES MODIFIED: none outside modules/hadoop. Nothing was staged or committed.

## 3. Tests and commands run
- `sbt -batch "hadoop/testOnly scholarchain.hadoop.SpikeSpec"`: the first run failed with "HADOOP_HOME and hadoop.home.dir are unset", and the second with `UnsatisfiedLinkError NativeIO$Windows.access0`. After adding the test-only harness it passed (1 test). The spike was then deleted.
- `sbt -batch "hadoop/testOnly scholarchain.hadoop.dblp.* ...teams.* ...sources.* ...common.*"`: exit 0, "Tests: succeeded 37, failed 0".
- Mutation check: I changed the split-ownership guards in DblpRecordScanner from `>=` to `>` and reran DblpRecordScannerSpec. 3 tests failed ("split at byte 766" and others), so the tests catch that bug. The original code is restored.
- `sbt -batch "hadoop/testOnly scholarchain.hadoop.LocalPipelineSpec"`:
  - First run: 2 failures, both mistakes in my tests. I had miscounted the bad-XML fixture (8 records, not 9), and the split test used the wrong run ID. Both are fixed.
  - Rerun: exit 0, "Tests: succeeded 13, failed 0".
- `sbt -batch "hadoop/scalafmtAll"`: exit 0. It reformatted only modules/hadoop sources.
- `sbt -batch check`: exit 0. Output:
  - "verifyBuildPins: 11 dependencies pinned from the ledger"
  - "verifySourceCoverage: all 46 Scala/Java sources are checked"
  - core: "Tests: succeeded 139, failed 0"
  - hadoop: "Tests: succeeded 50, failed 0"
  - "markTestRun: all checks passed; wrote ...\.claude\.last-test-run"
- `bash .claude/hooks/verify-tests-ran.sh --check`: exit 0, "FRESH".

### Counters from the local sample run (LOCAL-PIPELINE-REPORT; all 10 required counters are always reported, including zeros)
| Job | Required counters | Detail counters |
|---|---|---|
| dblp-extract | INPUT 6, ACCEPTED 5, REJECTED 1, all other required counters 0 | UNSUPPORTED 1 (www), MENTIONS_WRITTEN 11, DERIVED_ENTITIES_WRITTEN 2, DERIVED_ENTITY_DUPLICATES_MERGED 3 |
| source-normalize | INPUT 20, ACCEPTED 9, REJECTED 11, CONFLICT 1, all others 0 | UNSUPPORTED 11, FLAGGED 1, MENTIONS 20, DERIVED 6, MERGED 2 |
| identifier-keys | INPUT 14, all others 0 | KEYS_EMITTED 17, GROUPS_WRITTEN 4, SINGLETONS 3 |
| blocking | INPUT 14, OVERSIZE_BLOCKS 0, all others 0 | BLOCK_KEYS_EMITTED 58, BLOCKS_WRITTEN 14, BLOCK_SINGLETONS 4 |
| team-pairs | INPUT 14, EMITTED_PAIRS 22, ACCEPTED 21, REJECTED 1, all others 0 | PAIRS_WRITTEN 21, PAIRS_DIVERTED_SAME_SOURCE_AUTHOR 1, TEAMS_SINGLE_AUTHOR 2 |

I worked these counts out by hand before running, and they match. For example, the 22 pairs are 3+1+1+0+3 from DBLP, 5 from OpenAlex, 4 from Crossref and 5 from S2.

Other test runs:
- **Hand-made teams of 1, 2, 3, 4 and 6 with max-team-size 5** (team-pairs MR): EMITTED_PAIRS 13 and DUPLICATE 3 (one work was fed in twice), ACCEPTED 10, OVERSIZE_AUTHOR_TEAMS 1, OVERSIZE_TEAM_PAIRS_NOT_EXPANDED 15. The position sets produced are exactly {}, {(1,2)}, {(1,2),(1,3),(2,3)} and all 6 pairs for the 4-author team.
- **Bad-DBLP MR**: INPUT 8, ACCEPTED 2, REJECTED 5, DUPLICATE 1, CONFLICT 1, MISSING_KEY 1, SCHEMA_FAILURE 2.
- **Blocking with cap 4**: OVERSIZE_BLOCKS 3 and OVERSIZE_BLOCK_MEMBERS_NOT_EMITTED 23 ("alda quorvane" 9, "bexley tamarind" 9, "zoe angstrom voel" 5), each reported in oversize-blocks/.

## 4. Gate status
- **At least two real MR jobs: PASS.** Five jobs ran through mapper, shuffle and reducer on LocalJobRunner.
- **Record boundaries: PASS.** Every 2-way split point of sample.xml, plus split sizes 1, 2, 7, 64, 100, 257 and 1000 bytes, gives the same records. An MR run with split.maxsize=256 (at least 10 splits, asserted) gives the same logical output, and the mutation above is caught.
- **Pair-generation fixtures (1, 2, 3, 4, 5 authors, oversize 6 and 7): PASS.**
- **Counters and rejects visible: PASS.** Required counters are always present, and rejects and flags go to versioned rejects/ and flags/ outputs.
- **Repeat-run equivalence: PASS.**
  - A second run into a new root is byte-identical in every file and in the counters.
  - A rerun into the same root skips every job and leaves all files unchanged.
  - A partial output directory is refused and left as it is.
- **Provenance in samples: PASS.** Every output line decodes through core WireCodec.decode, with validation. Run ID, snapshot, source dataset and record ID, content hash and policy version are all present.
- **`sbt check`: PASS.**
- **Pair records carry author positions: FAIL (contract).** The core CoauthorPairCandidate has no position fields. Positions are computed in memory and checked in tests, but they are not written.
- **Job 5, MatchCandidate feature construction: NOT RUN (blocked).**
- **EMR bounded run: NOT RUN.** It is out of scope here and needs human approval through infra and deploy.
- Test-engineer adversarial cases and code review are still pending.

## 5. BLOCKED-ON
BLOCKED-ON OWNER: domain-engineer

BLOCKED-ON EVIDENCE (modules/core/src/main/scala/scholarchain/core/model/Records.scala and SchemaVersions.scala):
1. **No MatchCandidate type or RecordKind.** I need a record with these fields:
   - a candidate ID, using a stable ID function
   - candidateType (work-work or mention-mention)
   - leftId and rightId, in canonical order
   - left and right source datasets
   - blockingFamily and blockingKey
   - features: Map[String, Double], finite values only
   - featureVersion and provenance
   - RecordKind "match-candidate-v1"
2. **CoauthorPairCandidate (Records.scala:130) lacks author positions**, which the work order and law 3 require. Requested: `positionA: Int` and `positionB: Int`, with validation that MentionId.of(workId, positionX) equals mentionX.
3. **PublicationTeam (Records.scala:119) holds resolved researcherIds.** Hadoop runs before entity resolution, so it needs a mention-level team record: workId, year, ordered mentionIds, teamSize, provenance.
4. **WorkRecord has no fields for:** recordType, ee and url links, venue name when there is no venue ID, externalIds (for example S2 `externalids.DBLP`), and topicIds. AuthorMention has no affiliation IDs. These values are currently lost, and the raw record survives only as provenance.contentHash.
5. **No source author-profile record.** OpenAlex authors, S2 authors and ORCID records are all rejected as UNSUPPORTED_NO_CORE_CONTRACT: 11 records in the sample run.
6. **No VenueId function.** Hadoop currently uses `dblp-venue:<key prefix>` itself.
7. Optional: config-contract keys for the Hadoop thresholds. For now they are required job settings passed with `-D`.

## 6. Open issues
- **Job graph:** dblp-extract and source-normalize (independent of each other) feed works/ into identifier-keys, blocking and team-pairs. Job 7 (graph export) is the partitioned output layout `<root>/run=<runId>/<job>/<kind>/dataset=<d>/snapshot=<s>/part-r-*`. It is not a separate job.
- **Key-value contracts:** the per-job mapper and reducer contracts are in the README table.
  - Map output is Text→Text: a `<kind>\t<id>` key and a JSON value.
  - The partitioner is StableKeyPartitioner, a hash of the full key.
  - There is no combiner, by design, to keep counters deterministic.
  - Map output compression uses the configured codec (DefaultCodec in tests).
- **Partition counts:** set per job with `reducers.<job>`. The local run used 2 per job; the split test used 1. Map splits were 1 per sample file by default, and at least 10 in the split test (exact count not printed).
- **Rejected records in the sample run:**
  - 1 DBLP `www` record (UNSUPPORTED_RECORD_TYPE).
  - 11 author-profile records (no contract).
  - 1 flag: DERIVED_ENTITY_CONFLICT on openalex:S0000000002, which has two display names.
  - 1 team-pairs reject: SAME_SOURCE_AUTHOR_PAIR for the repeated "Bexley Tamarind" on conf/scsynthconf/TamarindTQ22.
- **Output paths:** under the output root, `run=run_v1_<hex>/...`. The local run ID was run:v1:ace657e7df8950f453730d9d89a1bbc5. Tests write only under modules/hadoop/target/test-runs/.
- **Observed sizes:**
  - Maximum team size: 3.
  - Largest pair expansion: 3 pairs.
  - Largest blocking group: 9 (mention-normalized-name "alda quorvane", and also "bexley tamarind").
- **Assumptions, not match policy:**
  - Normalization `hadoop-normalize-v1` (NFKD, fold, lower-case, strip punctuation), recorded in provenance.policyVersion.
  - DBLP homonym suffix stripped from the normalized name only.
  - Only exact-equality blocking families are implemented. Initials, coauthor context, venue and affiliation keys are entity-resolution policy that does not exist yet.
  - Identifier groups and blocks are hadoop-internal intermediates, not cross-module contracts.
  - Same-source-author pairs are diverted to rejects/. Entity resolution may want this decision.
  - Source formats follow the samples: one JSON object per line, author order is array order. DBLP ee links on doi.org and arxiv.org map to DOI and arXiv.
  - The samples' snapshot label is "synthetic-sample". No date was invented.
- **Risks:**
  - The test harness for Windows initializes Hadoop's `Shell` under a non-Windows os.name and uses a permission-less local filesystem. It is test-only and does nothing on Linux.
  - The scanner assumes `<record` never appears inside comments or CDATA.
  - Real DBLP needs `dblp.dtd-path`, and max-prologue-bytes must be at least the size of the DTD.
  - JsonLinesMapper reads TaggedInputSplit through reflection.
  - The EntityReducer and TeamPairReducer hold all values of one key in memory. Identifier and blocking reducers are capped.
- **Declined:** I did not author any EMR smoke-run script (infra-engineer), make build changes (none needed), or write under tests/** (test-engineer).

## 7. Handoff to orchestrator
- Route BLOCKED-ON items 1–6 to domain-engineer. Item 1 (MatchCandidate) also needs entity-resolution-engineer's feature and policy definitions before job 5 can be built. Then rerun hadoop-engineer fresh.
- test-engineer: adversarial XML, Unicode, giant-team and common-name cases. code-reviewer: review modules/hadoop.
- Human decisions:
  - Accept or reject diverting same-source-author pairs, the `dblp-venue:` namespace, and the Windows-only test harness.
  - Any EMR run needs approval through infra-engineer and deploy-engineer.

NEXT GATE: domain-engineer contract repair, then a hadoop-engineer rerun for job 5 and pair positions; then test-engineer adversarial tests and code-reviewer APPROVE.
MANUAL ACTION REQUIRED: none for this run.
```

Human decisions taken after this report (recorded by the orchestrator from the human's answers):
fix all six core contract items now, including MatchCandidate; emit same-source-author pairs with a
flag instead of rejecting them; accept the Windows test-only harness.

---

## 2. hadoop-engineer (dispatch #3, adaptation to the repair-01 core contracts)

The work order is reproduced verbatim in `repair-01.md`, section "Blocked-agent rerun". This run
used a fresh context.

Orchestrator verification after the report: `bash .claude/hooks/verify-tests-ran.sh --check`
gave FRESH, exit 0. `git status --short` showed only `modules/core/**`, `modules/hadoop/**`, and
`docs/agent-runs/phase-04/`.

```text
STATUS: COMPLETE

## 1. Summary
The Hadoop module compiles against the new core contracts again, and `sbt check` passes (exit 0). The stage now has six real MapReduce jobs, including the new `match-candidates` job (job 5). Pairs carry author positions and `sameSourceAuthor`. A `PublicationMentionTeam` is emitted for every retained work. OpenAlex authors, S2 authors and ORCID records become `SourceAuthorProfile` records instead of rejects.

## 2. Artifacts changed
All paths are under `C:\Users\konum\Documents\scholarchain\modules\hadoop\`. The module is untracked in git, so these are relative to the previous run's state.

- **Modified (main):**
  - `README.md`
  - `src/main/scala/scholarchain/hadoop/HadoopPipeline.scala`
  - `.../common/WorkBuilder.scala`, `EntityReducer.scala`, `RejectRecord.scala`, `Counters.scala`, `BoundedGroup.scala`
  - `.../dblp/DblpNormalizer.scala`
  - `.../sources/SourceNormalizers.scala`, `SourceNormalizeJob.scala`
  - `.../ids/IdentifierKeysJob.scala`
  - `.../blocking/BlockingJob.scala`
  - `.../teams/PairExpansion.scala`, `TeamPairJob.scala`
- **Created (main):** `.../matching/MatchFeatures.scala`, `.../matching/MatchCandidateJob.scala`
- **Modified (test):** `src/test/scala/scholarchain/hadoop/LocalPipelineSpec.scala`, `dblp/DblpParseSpec.scala`, `teams/PairExpansionSpec.scala`, `sources/SourceNormalizersSpec.scala`, `testkit/Works.scala`, `testkit/PipelineFixture.scala`
- **Created (test):** `src/test/scala/scholarchain/hadoop/matching/MatchFeaturesSpec.scala`
- **Deleted:** none. Nothing outside `modules/hadoop/**` was touched. I formatted with `hadoop/scalafmtAll`, not the repo-wide `sbt fmt`, so domain-engineer's uncommitted core files were left alone.

## 3. Tests/commands run
1. `sbt -no-colors hadoop/compile`: exit 0. One unused-import warning, which I then fixed.
2. `sbt -no-colors hadoop/test`: exit 0. `Suites: completed 7, aborted 0`; `Tests: succeeded 72, failed 0`.
3. `sbt -no-colors hadoop/scalafmtAll`: exit 0. Reformatted 4 + 6 sources.
4. `sbt -no-colors check`: **EXIT=0**. Core and other suites: `Tests: succeeded 192, failed 0`. Hadoop: `Tests: succeeded 72, failed 0`. Also `verifyBuildPins: 11 dependencies pinned`, `verifySourceCoverage: all 49 Scala/Java sources are checked`, and `markTestRun: all checks passed; wrote ...\.claude\.last-test-run`. No source change came after this.
5. The documented read-only `find ... -newer .claude/.last-test-run -print` printed nothing, so the marker is fresh.
   - My first attempt combined `bash .claude/hooks/verify-tests-ran.sh --check` with an `awk` pipeline in one command. The guard blocked it under `constitutional-file-write`. This is the documented over-block (limitation 10), caused by how I wrote the command. I did not retry it. The orchestrator should still run `--check` itself.

**Local bounded pipeline counters** (from `sbt check`, LocalJobRunner over `datasets/samples/`, 2 reducers per job; run `run:v1:aa2577283d060cc4d4153d33bb0d652c`). Every count matches the value I worked out by hand before the first run.

| Job | INPUT | ACCEPTED | REJECTED | DUPLICATE | CONFLICT | OVERSIZE_BLOCKS | OVERSIZE_TEAMS | EMITTED_PAIRS | MISSING_KEY | SCHEMA_FAIL | Detail counters |
|---|---|---|---|---|---|---|---|---|---|---|---|
| dblp-extract | 6 | 5 | 1 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | UNSUPPORTED 1, MENTIONS 11, DERIVED 2, MERGED 3 |
| source-normalize | 20 | 20 | 0 | 0 | 1 | 0 | 0 | 0 | 0 | 0 | PROFILES 11, MENTIONS 20, DERIVED 6, MERGED 4, FLAGGED 1 |
| identifier-keys | 14 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | KEYS 30, GROUPS 6, SINGLETONS 12 |
| blocking | 14 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | KEYS 105, BLOCKS 22, SINGLETONS 6 |
| match-candidates | 22 | 251 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | GENERATED 251, WRITTEN 251 |
| team-pairs | 14 | 22 | 0 | 0 | 0 | 0 | 0 | 22 | 0 | 0 | PAIRS_WRITTEN 22, PAIRS_SAME_SOURCE_AUTHOR 1, TEAMS_WRITTEN 14, TEAMS_SINGLE_AUTHOR 2 |

`LOCAL-RUN-STATS maxTeamSize=3 largestPairExpansion=3 largestBlock=11 (mention-surname-initial: 'tamarind|b') blocks=22 matchCandidates=251`

## 4. Gate status
- **At least two real MapReduce jobs: PASS.** Six jobs, each with a mapper, the shuffle and a reducer; there is no combiner.
- **DBLP record boundaries: PASS.** Reading the DBLP file in ≥10 small 256-byte splits gives the same logical output as reading it whole. Unterminated records, undeclared entities, missing keys and duplicates are all handled.
- **Pair-generation fixtures: PASS.** Teams of 0, 1, 2, 3, 4 and 5 authors and an oversize team of 6 or 7 are tested, both in unit tests and in a MapReduce run. Pairs now carry `positionA`/`positionB`, checked against `MentionId.of`.
- **Counters and rejects visible: PASS.** All ten required counters are registered (zero included). Rejects use the versioned `hadoop-reject-v1` format. Oversize teams and oversize blocks are reported, not dropped.
- **Repeat-run equivalence: PASS.** A second run into a new output root is byte-identical across all files, including `match-candidates/`. A rerun into the same path skips all six jobs and changes nothing.
- **Provenance in samples: PASS.** Every accepted record kind (works, mentions, profiles, venues, institutions, topics, teams, pairs, match candidates) decodes through `WireCodec.decode`, so core validation runs. Each carries run ID, snapshot, source record ID, content hash and policy version.
- **`sbt check`: PASS** (exit 0, marker fresh).
- **Still pending:** test-engineer's adversarial cases and code review.

## 5. BLOCKED-ON
none. BLOCKED-ON OWNER: none. BLOCKED-ON EVIDENCE: none.

## 6. Open issues

**Job graph:**
```
dblp-extract, source-normalize → works/
works/ → identifier-keys
works/ → blocking → blocks/ → match-candidates
works/ → team-pairs
```

**Mapper → reducer key-value contracts:**
- `work\t<workId>`, `profile\t<profileKey>`, and `venue|institution|topic\t<id>` → EntityReducer.
- `idkey\t<ns>\t<value>` → MemberRef.
- `block\t<family>\t<key>` → BlockMember.
- `cand\t<candidateId>` → MatchCandidate.
- `team\t<workId>` → PublicationMentionTeam.
- `pair\t<mentionA>\t<mentionB>` → CoauthorPairCandidate.
- `oversize\t...` → OversizeTeam or OversizeGroup.
- `reject|flag\t...` → RejectRecord.
- The partitioner is `StableKeyPartitioner` (hash of the full key bytes, modulo reducer count).

**Partition counts:** `reducers.<job>` is a required setting for each of the six jobs; local runs use 2. Map-output compression is always on with the configured codec.

**Rejected records:**
- Sample run: 1 reject (`UNSUPPORTED_RECORD_TYPE`, `homepages/00/0001`, the DBLP `www` record) and 1 flag (`DERIVED_ENTITY_CONFLICT`, `openalex:S0000000002`).
- The 11 profile rejects from the previous run are gone; those records are now accepted profiles.
- `UNSUPPORTED_NO_CORE_CONTRACT` and `SAME_SOURCE_AUTHOR_PAIR` were removed from `hadoop-reject-v1`, since nothing produces them any more.

**Output paths:**
- `modules/hadoop/target/test-runs/<prefix><n>/run=run_v1_aa2577283d060cc4d4153d33bb0d652c/<job>/<kind>/dataset=<ds>/snapshot=synthetic-sample/part-r-NNNNN`
- Match candidates go to `match-candidates/match-candidates/candidateType=<t>/family=<f>/`.

**Observed sizes:** maximum team size 3; largest pair expansion 3; largest blocking group 11 (`mention-surname-initial`, key `tamarind|b`).

**MatchCandidate count:** 251.

| Family | Candidates |
|---|---|
| mention-normalized-name | 87 |
| mention-surname-initial | 120 |
| mention-orcid | 6 |
| work-normalized-title | 13 |
| work-normalized-title-year | 13 |
| work-doi | 12 |

**Feature list** (featureVersion `hadoop-mc-features-v1`):
- WORK_WORK: `doi.equal`, `arxiv.equal`, `dblp_key.equal`, `title.normalized.equal`, `year.delta`, `venue.id.equal`, `coauthor.shared_names`.
- MENTION_MENTION: `name.normalized.equal`, `initials.compatible`, `orcid.equal`, `source_author_id.equal` (only when both mentions come from the same dataset), `work.same`, `title.normalized.equal`, `year.delta`, `venue.id.equal`, `coauthor.shared_names`.
- A feature is present only when both records carry its inputs.
- Candidates carry no score or decision. Maps are written as TreeMaps (sorted keys), so output is byte-deterministic even with more than 4 features; a test covers this.

**Assumptions and risks for review:**
1. I added three hadoop-declared exact-key blocking families: `mention-surname-initial`, `mention-orcid` and `work-doi`. They are config-selectable and documented as not policy. entity-resolution-engineer and the human should confirm or replace them in Phase 5.
2. Identifier-keys now also keys `dblp`, `openalex` and `s2` work IDs (each work's own ID plus its `externalIds`). This is how the S2 → DBLP link appears as a group.
3. MatchCandidate provenance is defined by me:
   - dataset `scholarchain`;
   - `sourceRecordId` = left member ID;
   - snapshot = the members' distinct snapshot labels, sorted and joined with `+`;
   - content hash over both members' feature inputs.
4. `match-candidates` fails with a Hadoop "input path does not exist" error if blocking wrote no blocks at all. This cannot happen on the sample but is an edge case.
5. `ACCEPTED_RECORDS` in team-pairs counts pairs only; teams are counted in `TEAMS_WRITTEN`.
6. An oversize team still gets a team record (no pairs). A work with no authors gets no team, because core requires `teamSize >= 1`.
7. Some source fields have no core field and stay only in the raw record's content hash: the ORCID works list and employment dates, OpenAlex `works_count`, S2 `papercount`. DBLP `www` person records stay unsupported.
8. The Windows LocalJobRunner harness is still test-only.

**Declined:** nothing in this work order was outside `modules/hadoop/**`.

## 7. Handoff to orchestrator
- **Next routing:** run `bash .claude/hooks/verify-tests-ran.sh --check` on its own. Then route to test-engineer for adversarial XML, Unicode, missing-field, duplicate-ID, common-name and giant-team cases, then to code-reviewer.
- **Human decisions needed:**
  - (a) Accept or replace the three added blocking families and the `hadoop-mc-features-v1` feature list ahead of Phase 5.
  - (b) Accept the MatchCandidate snapshot-label and provenance convention, or have domain-engineer pin one in core.
- No EMR run was performed. Any EMR smoke run needs human approval and infra-engineer's script.

**Report fields:**
- STATUS: COMPLETE
- OWNER: hadoop-engineer
- WORK ORDER: Phase 4 repair-01 follow-up (dispatch #3)
- FILES CREATED / MODIFIED: listed in section 2
- COMMANDS RUN, TEST RESULTS, VALIDATION RESULTS: section 3
- ASSUMPTIONS, RISKS: section 6
- MANUAL ACTION REQUIRED: the human decisions above
- BLOCKED-ON OWNER: none
- BLOCKED-ON EVIDENCE: none
- NEXT GATE: test-engineer, then code-reviewer, then phase acceptance
```

Human decisions taken after this report: (a) and (b) were accepted as the Phase 4 baseline, together
with domain-engineer's contract choices (profile-key prefixes, the `dblp-venue:` scheme, v1 forms no
longer readable). They were then recorded in code comments (see `repair-02.md`).
