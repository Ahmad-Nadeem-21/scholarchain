# Phase 4 review report

Assembled by the orchestrator (the main session) per `docs/agent-runs/README.md`. This is
code-reviewer's first Phase 4 review, reproduced verbatim. No hidden model reasoning, scratchpad
content, or private transcript is stored.

Verdict: **REQUEST_CHANGES** (0 critical, 1 major, 6 minor, 5 nit). The human's disposition of the
findings and the repair are in `repair-05.md`. The re-review after the repair (verdict
**APPROVE**) is reproduced verbatim in `repair-05.md`, section "Re-review". The documentation
follow-up for the re-review's new minor finding N1 is in `repair-06.md`.

Review state at the time: `sbt check` exit 0 (core 192, hadoop 119, crossModuleTests 186), marker
FRESH (orchestrator check, `commands.md`).

---

## 1. Summary

I reviewed everything Phase 4 changed against `dab8147`:
- `modules/hadoop/**`: all of main and the test layout. I read every main source file except `DblpEncoding.scala`.
- `modules/core/**`: Records, SchemaVersions, StableIds, Validation, WireCodec, the Enums diff, and the core tests (spot checks).
- `tests/**`: the registration trap, determinism, counter reconciliation, giant team, oversize sample, and the sigma specs.
- `build.sbt`: module edges and scopes.

**Verdict: REQUEST_CHANGES.** The gate items are met and the human decisions are implemented faithfully. One verified major remains: the blocking job's map output grows with the square of team size, and nothing bounds or counts it. This is the same blow-up the work order requires team-pairs to guard against.

## 2. Artifacts changed

None (read-only reviewer).

## 3. Tests/commands run

None (no Bash). I relied on:
- The orchestrator's statement that `sbt check` exits 0 (core 192, hadoop 119, crossModuleTests 186) and that the marker is fresh. `docs/agent-runs/phase-04/` contains only `prompt.md`, so I saw no command output myself.
- Source reads of the files listed in the findings.

## 4. Gate status

**REQUEST_CHANGES.** Critical 0, major 1, minor 6, nit 5.

**Gate items from prompt.md:**
- **Real MapReduce jobs:** met. All six jobs set a mapper, the stable partitioner, a reducer and a reducer count, and there are no driver-side collections.
- **DBLP record boundaries:** met. The byte lexer gives records to the split that holds their `<`, re-lexes from byte 0, and reads past the split end to finish a record. Split-versus-whole tests exist.
- **Pair fixtures:** met for 0, 1, 2, 3, 5, 7, 25, 101, 200, 201 and 1000 authors.
- **Counters and rejects visible:** met. The ten required counters are registered at zero, and the reconciliation spec checks them against reject and flag lines.
- **Repeat runs equivalent:** met (byte-identical rerun, logical identity for a different reducer count, rerun skips).
- **Provenance:** met on every core output kind.

**Operational requirements:**
- Partitioning is explicit (`StableKeyPartitioner`).
- Map-output compression is always on.
- There are no defaults in code.
- Hadoop jars are `Provided` (`build.sbt:145`).
- No mutable state is shared across tasks.

**Boundaries:**
- core imports no Hadoop, Spark, AWS, HTTP or LLM code.
- hadoop depends on core only.
- No production code uses the testkit (decision 3 holds).

**Human decisions 1 to 6:** implemented as stated. On decision 7 (markers), see nit 2.

**Sigma literal edits:** acceptable. `TextNormV2AdversarialSpec` lines 23-24, 26, 39-41, 48-50 and 63, and `UnicodeNormalizationSpec:59` (the line you cited as 57; 57-58 are the comment above it), are still exact-equality assertions. The cross-form equalities (lines 27, 41, 48) are kept, so nothing was weakened beyond "always σ". `FinalSigmaFoldSpec` adds stronger checks: no ς in any output, and idempotence.

## 5. BLOCKED-ON

None.

## 6. Open issues

**1. MAJOR: blocking map output grows with the square of team size, with no bound or counter.**
- **Where:** `modules/hadoop/src/main/scala/scholarchain/hadoop/blocking/BlockingJob.scala`, lines 136-160 (`mentionMember`, `coauthorNames = sortedDistinct(w.authors.filter(_.position != m.position)...)`), 167-174 and 189-193.
- **Failure input:** one work with n author mentions and the default families `mention-normalized-name` and `mention-surname-initial`.
- **What happens:** each of the n mention members carries the n-1 other names, and each is emitted once per mention family. Map output is about families × n × (n-1) × average name length:
  - n = 1000 (the size in GiantTeamSpec): about 30 MB from one record.
  - n = 5000: about 750 MB from one record, plus about 25M String references held in the mapper (`lazy val mentions`).
- **Impact:** `pairs.max-team-size` exists to stop exactly this kind of quadratic expansion, but blocking never consults it and no counter records it. One giant-team record can cause mapper OOM or very large shuffle on EMR.
- **Fix:** bound the per-mention coauthor context with a configured cap, for example by reusing `pairs.max-team-size` or adding a blocking setting (no hardcoded value). Above the cap:
  - omit `coauthorNames`, so `coauthor.shared_names` is absent, meaning "not comparable";
  - count it in a new detail counter.

  Add a feature test that runs the 1000-author fixture through blocking and asserts that the context is bounded and counted.
- **Owner:** hadoop-engineer.

**2. MINOR, risk (d): EntityReducer holds every value of a key in memory, and venue, institution and topic keys are naturally hot.**
- **Where:** `common/EntityReducer.scala:162-163` (`all = values.asScala...toVector`) and 222-238.
- **Failure input:** a full DBLP run. Every `journals/corr/*` record emits the same Venue key, so hundreds of thousands of identical JSON strings are held in one reducer. The same happens with OpenAlex institutions and topics, which are emitted once per authorship or work.
- **Impact:** reducer heap grows linearly with corpus size. That is probably survivable at DBLP scale but has no bound.
- **Fix:** for derived entities, stream the values. Keep a small sorted distinct set and a count instead of materialising `all`. Work, profile and pair keys are bounded and fine as they are. TeamPairReducer keys (per pair and per team) are bounded, so no change is needed there.
- **Owner:** hadoop-engineer.

**3. MINOR: the pipeline aborts when blocking writes no blocks.**
- **Where:**
  - `HadoopPipeline.scala:74-84`: `defaultInput` sets `input.blocks` to `""` when `blocking/blocks` does not exist.
  - `Settings.scala:37-40`: an empty value counts as missing.
  - `MatchCandidateJob.run` then throws.
- **Failure input:** a bounded sample where every block is a singleton or oversize.
- **Impact:** `match-candidates` throws "required setting is missing". `team-pairs`, which is listed after it in `third`, never runs, and every rerun fails the same way.
- **Fix:** when the blocks directory is absent, record match-candidates as a zero-result stage instead of failing, and run team-pairs independently. Add a test.
- **Owner:** hadoop-engineer.

**4. MINOR: nothing checks that the inputs match the run ID, and some output paths lack a snapshot.**
- **Where:** `JobSupport.scala:85-94` (the guard looks only at `<root>/run=<id>/<job>/_SUCCESS`); `Settings.scala` (run ID, snapshots and input paths are independent settings). The `blocks/`, `match-candidates/`, `identifier-groups/` and `oversize-*` paths have no `snapshot=` segment, although the work order asks for "paths containing run ID and dataset snapshot".
- **Failure input:** a rerun with the same `run-id` but a corrected `snapshot.dblp` or different input paths.
- **Impact:** every job reports `skipped` and returns the old outputs. The README's idempotency claim depends on an assumption that nothing checks.
- **Fix:** on first run, write a run-inputs record into the run directory (input URIs, snapshot labels, settings digest). On a rerun, compare it and fail on mismatch. Document the snapshot-free layout as an explicit deviation, or add the joined snapshot label to the cross-source paths.
- **Owner:** hadoop-engineer.

**5. MINOR, risk (a): unknown JSON keys are silently dropped on decode.**
- **Where:** `modules/core/src/main/scala/scholarchain/core/json/WireCodec.scala:26-44`. No test covers it; grep found none.
- **Failure input:** a MatchCandidate line carrying `"score": 0.9`. It decodes, validates, and the score disappears.
- **Impact:** contract drift, such as a decision smuggled into a candidate, goes undetected. This affects every record kind.
- **Fix:** in `decodeValue`, reject object keys that are not fields of the target record (compare against the keys of `writeJs` of the decoded value) with `DecodeError`. Add a frozen negative example.
- **Owner:** domain-engineer.

**6. MINOR, risk (c): each split re-lexes the file from byte 0.**
- **Where:** `DblpRecordScanner.scala:50-56` and 393-404; `DblpXmlInputFormat.scala:80-87`.
- **Failure input:** an uncompressed DBLP file of about 4.5 GB in about 36 splits.
- **Impact:** the cluster lexes about 81 GB, and the last split reads the whole file. Correctness is preserved, and `.gz` input is not split anyway.
- **Verdict:** acceptable as a documented known risk for Phase 4.
- **Fix (later):** a sync-point index, or a single pre-pass job that emits safe split offsets.
- **Owner:** hadoop-engineer.

**7. MINOR, risk (f): the determinism tests cannot catch reducers that depend on value order.**
- **Where:** `tests/integration/.../DeterminismSpec.scala:104-124`. LocalJobRunner merges values in a deterministic order, so "byte-identical" passes even if a reducer depended on arrival order.
- **What the code does today:** it sorts correctly (`EntityReducer.scala:163`, `KeyedRecords`), and BoundedGroup is permutation-tested in `OversizeSampleDeterminismSpec`.
- **Gap:** nothing tests EntityReducer's or KeyedRecords' choice of version under permuted values.
- **Fix:** add reducer-level tests that feed shuffled iterables.
- **Owner:** test-engineer.

**8. NIT, risk (b): additive reject codes and the `inputFile` change without a version bump.**
- **Where:** `RejectRecord.scala:8-15` and 89-94.
- **Verdict:** acceptable. The policy that new codes may be added is documented, nothing has been published, and the README records the change.
- **Owner:** hadoop-engineer (no action needed).

**9. NIT, risk (e): no registration guard outside hadoop.**
- **Finding:** grep found no detached `{` bodies in `tests/**` or `modules/core/src/test/**`, so nothing is unregistered today. Only hadoop has `TestRegistrationSpec`.
- **Fix:** add an equivalent guard. test-engineer for `tests/**`, domain-engineer for core.

**10. NIT: decision markers are inconsistent.**
- **Where:** `TextNorm.scala:17,28,75`, `DblpRecordScanner.scala:40` and `PairExpansion.scala:89` use "human decision, Phase 4 repair-0x" instead of the exact marker "Human-approved decision (Phase 4, repair-0x)". `Records.scala:233-238` (`sameSourceAuthor`) has no marker at all.
- **Impact:** a grep audit misses them. The content is accurate.
- **Owners:** hadoop-engineer and domain-engineer.

**11. NIT: stale test comment contradicts decision 4.**
- **Where:** `tests/adversarial/.../UnicodeNormalizationSpec.scala:60-61` says "й folds to и". The implementation keeps й, and the assertion does not check it.
- **Fix:** correct the comment and assert `n("Дмитрий Иванов") == "дмитрий иванов"`.
- **Owner:** test-engineer.

**12. NIT: TextNorm doc is ambiguous about marks after digits.**
- **Where:** `TextNorm.scala:20` reads as if a mark on a digit base might be kept. The code (line 93) removes it, and the tests expect removal.
- **Fix:** reword the doc.
- **Owner:** hadoop-engineer.

**Unverified questions:**
- **DBLP `orcid` attributes:** real DBLP `<author>` elements may carry an `orcid` attribute. The parser (`DblpRecordParser.scala:69-79`) ignores child attributes, and `datasets/schemas/dblp-xml.md` does not mention it. Owners: dataset-engineer to confirm the upstream format, then hadoop-engineer.
- **DBLP venue-name variants:** many booktitle variants per stream key (for example "ICSE (1)" and "ICSE (2)") would produce many `DERIVED_ENTITY_CONFLICT` flags and inflate `CONFLICT_RECORDS`. This depends on the unverified stream-key assumption (decision 6).
- **JVM Unicode version:** TextNorm output depends on the JVM's Unicode tables. The EMR JVM version versus the local one is not pinned in the evidence.

## 7. Handoff to orchestrator

- **hadoop-engineer:** #1 (major), #2, #3, #4, #6 (accept as a known risk), #8 (no action), the hadoop-side markers in #10, and #12. Also the DBLP `orcid` question once dataset-engineer has confirmed the format.
- **domain-engineer:** #5, the core registration guard in #9, and the `Records.scala` marker in #10.
- **test-engineer:** #7, the `tests/**` guard in #9, and #11.
- **dataset-engineer:** confirm whether DBLP `<author>` carries an `orcid` attribute, and the DBLP stream-key assumption.
- **After repair:** re-review the blocking change together with its feature test.

Key files:
- `C:\Users\konum\Documents\scholarchain\modules\hadoop\src\main\scala\scholarchain\hadoop\blocking\BlockingJob.scala`
- `C:\Users\konum\Documents\scholarchain\modules\hadoop\src\main\scala\scholarchain\hadoop\common\EntityReducer.scala`
- `C:\Users\konum\Documents\scholarchain\modules\hadoop\src\main\scala\scholarchain\hadoop\HadoopPipeline.scala`
- `C:\Users\konum\Documents\scholarchain\modules\hadoop\src\main\scala\scholarchain\hadoop\common\JobSupport.scala`
- `C:\Users\konum\Documents\scholarchain\modules\core\src\main\scala\scholarchain\core\json\WireCodec.scala`
- `C:\Users\konum\Documents\scholarchain\tests\integration\scholarchain\tests\integration\DeterminismSpec.scala`
- `C:\Users\konum\Documents\scholarchain\tests\adversarial\scholarchain\tests\adversarial\UnicodeNormalizationSpec.scala`
