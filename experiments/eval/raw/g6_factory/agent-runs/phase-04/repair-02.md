# Phase 4 repair-02: D1-D9 (hadoop-engineer), decision comments (domain-engineer), Greek folding

Assembled by the orchestrator per `docs/agent-runs/README.md`, "Repair records".

## Trigger

test-engineer round 1 (`test-report.md` §1) returned `STATUS: BLOCKED-ON hadoop-engineer`. Its
`sbt check` exited 1: crossModuleTests 72/87, with 15 failures. They traced to production defects
D1-D9 in `modules/hadoop`:

> D1 numeric source IDs rounded (`sources/Js.scala:49`); D2 oversize-group sample depends on value order (`common/BoundedGroup.scala:32`); D3 record-like text in a comment becomes a phantom work; D4 CDATA containing `<article ` cuts the real record; D5 `</article >` not recognised (all `dblp/DblpRecordScanner.scala`); D6 nested entity expansion via `&#38;` (`dblp/DblpEntities.scala:22`); D7 invalid/undeclared encodings accepted as U+FFFD (`dblp/DblpExtractJob.scala:82`); D8 TextNorm (a) ignorables become token breaks, (b) U+1E9E not idempotent, (c) Indic vowel signs stripped (`common/TextNorm.scala:39-47`); D9 flag on an accepted record counted as SCHEMA_FAILURE (`common/EntityReducer.scala:52`).

Human decisions (from the human's answers to the orchestrator):
- **D8(c):** fold Latin diacritics only, and keep marks that carry meaning in other scripts.
- **The three earlier choices are accepted as they stand and recorded as code comments:**
  - the blocking families and `hadoop-mc-features-v1`;
  - the MatchCandidate provenance convention;
  - the profile-key prefixes, the `dblp-venue:` scheme, and the decision that the v1 forms are unreadable.

## Blocked agent and owning agents

Blocked: test-engineer (its gate needs 87/87). Owners: domain-engineer (comments in core) and
hadoop-engineer (D1-D9 and the baseline comment). They ran one after the other, so their
`sbt check` runs could not race.

---

## Part 1: domain-engineer (decision comments)

### Work order (verbatim)

````text
WORK ORDER: Phase 4, repair-02 (domain-engineer part). Record human-ratified contract decisions as doc comments in core.

Scope: `modules/core/**` only. This is **documentation only**: no change to behaviour, signatures, wire format, validation, or schema versions. If you think a behaviour change is needed, report it. Do not make it.

The human accepted all of the following, as they currently stand in your repair-01 changes. Record each one as a concise doc comment at the definition site. Mark each comment as a human-approved decision (Phase 4, repair-02) so a reviewer can see it was ratified and not chosen ad hoc.

1. **`MatchCandidate` provenance convention** (Records.scala, on `MatchCandidate`). hadoop-engineer produces it as follows, and the human accepted it:
   - `provenance.sourceDataset` = `scholarchain`, because the candidate is derived, not a source record.
   - `sourceRecordId` = the left member ID.
   - `snapshot` = the members' distinct snapshot labels, sorted and joined with `+`.
   - `contentHash` covers both members' feature inputs.

   Also document that a MatchCandidate carries no score or decision, and that its features are mechanical under the producer's `featureVersion`. The Phase 4 baseline is hadoop's `hadoop-mc-features-v1`, and entity-resolution may replace it in Phase 5.
   - If the comment states a rule that core validation does not enforce (for example the `+`-joined snapshot), say so plainly: "producer convention, not validated here".
2. **StableIds.scala:**
   - the profile-key prefixes `dblp-person`, `openalex-author`, `s2-author`, and `orcid-record` (on `SourceAuthorNamespace` or `SourceAuthorKey`, wherever the prefixes live);
   - the `dblp-venue:<DBLP key minus last segment>` venue scheme and `openalex:S<digits>` (on `VenueId`/`VenueNamespace`). Keep the note that the DBLP stream-key assumption is still UNVERIFIED and that dataset-engineer must confirm it.
3. **SchemaVersions.scala:** the v1 forms of `work`, `author-mention`, and `coauthor-pair-candidate` are deliberately no longer readable. The human approved this, and no v1 outputs had been accepted.

Run `sbt check` after your edit and report the actual output. The repository was at `sbt check` exit 1 because of 15 failures in `crossModuleTests` that belong to hadoop-engineer (production defects found by test-engineer; hadoop-engineer repairs them next). If `sbt check` fails only on those, report STATUS: BLOCKED-ON hadoop-engineer and quote the failure summary. Your own gate is `core/test` plus `core/scalafmtCheck core/Test/scalafmtCheck`. Run those and report them.

Do not run the repo-wide `sbt fmt`. Do not stage or commit. Use the structured final report format from docs/agents.md.
````

### Owner's final report (verbatim)

````text
STATUS: BLOCKED-ON
OWNER: domain-engineer
WORK ORDER: Phase 4, repair-02 (domain-engineer part). Record human-ratified contract decisions as doc comments in core.

1. Summary
I added the three human-approved decisions as doc comments at their definition sites, each marked "Human-approved decision (Phase 4, repair-02)". Only comments changed: no behaviour, signatures, wire format, validation, or schema versions. My own gate passes (core format checks plus 192 of 192 core tests). `sbt check` still exits 1, and the only failures are the same 15 in `crossModuleTests` that belong to hadoop-engineer.

2. Artifacts changed (all modified, comments only, all inside modules/core/**)
- C:\Users\konum\Documents\scholarchain\modules\core\src\main\scala\scholarchain\core\model\Records.scala: on `MatchCandidate`:
  - The provenance convention: `sourceDataset` = `scholarchain` (SourceType.Scholarchain), `sourceRecordId` = `leftId`, `snapshot` = the members' distinct snapshot labels sorted and joined with `+`, and `contentHash` covers both members' feature inputs.
  - A plain statement that these four rules are "a producer convention, not validated here". Core validation only checks that provenance is present and well formed (Validation.scala lines 145-165).
  - No score, confidence, or decision. Features are mechanical under the producer's `featureVersion`. The Phase 4 baseline is hadoop-engineer's `hadoop-mc-features-v1`, and entity-resolution may replace it in Phase 5.
  - scalafmt rewrapped one comment line (`core/scalafmtOnly` on this one file only).
- C:\Users\konum\Documents\scholarchain\modules\core\src\main\scala\scholarchain\core\ids\StableIds.scala:
  - On the `VenueNamespace` doc: the venue schemes `dblp-venue:<DBLP record key minus its last segment>` and `openalex:S<digits>`, keeping the note that the DBLP stream-key assumption is still UNVERIFIED and dataset-engineer must confirm it.
  - On `SourceAuthorKey`: the profile-key prefixes `dblp-person`, `openalex-author`, `s2-author`, `orcid-record`.
- C:\Users\konum\Documents\scholarchain\modules\core\src\main\scala\scholarchain\core\model\Enums.scala: on `SourceAuthorNamespace`, where the prefix values are actually defined, the same prefix decision.
- C:\Users\konum\Documents\scholarchain\modules\core\src\main\scala\scholarchain\core\model\SchemaVersions.scala: a version-history entry saying the v1 forms of `work`, `author-mention`, and `coauthor-pair-candidate` are deliberately no longer readable. The human approved this because no v1 outputs had been accepted.

3. Tests/commands run
- `sbt -batch "core/scalafmtCheck" "core/Test/scalafmtCheck" "core/test"` (first run): exit 1. Output: "Records.scala isn't formatted properly! ... scalafmt: 1 files must be formatted". The cause was my new comment's line wrap.
- `sbt -batch "core/scalafmtOnly modules/core/src/..."`: error. The path must be relative to the module, so this attempt failed to read the file and changed nothing.
- `sbt -batch "core/scalafmtOnly src/main/scala/scholarchain/core/model/Records.scala"`: "[success] ... Reformatted 1 Scala sources". This was a one-line comment rewrap.
- `sbt -batch "core/scalafmtCheck" "core/Test/scalafmtCheck" "core/test"`: EXIT=0. "Total number of tests run: 192 / Suites: completed 5, aborted 0 / Tests: succeeded 192, failed 0, canceled 0, ignored 0, pending 0 / All tests passed. / [success]".
- `sbt -batch check`: EXIT=1.
  - Format checks passed.
  - core: 192 succeeded, 0 failed.
  - Another module suite: 72 succeeded, 0 failed.
  - crossModuleTests: "Total number of tests run: 87 / Suites: completed 9, aborted 0 / Tests: succeeded 72, failed 15".
  - Failed suites: SourceMissingFieldsSpec, DeterminismSpec, DblpXmlAdversarialSpec, UnicodeNormalizationSpec, DuplicateIdSpec, CommonNameBlockingSpec, DblpExtractMrAdversarialSpec.
  - "[error] (crossModuleTests / Test / test) sbt.TestsFailedException: Tests unsuccessful".
  - The 15 failures are: the S2 corpusid above 2^53 (2 tests), the reducer-count logical output, XML comment record, CDATA record text, end tag with whitespace, entity `&` char reference, Devanagari collapse, zero-width characters, sharp s idempotence, capital/small sharp s, Crossref DOI case, the oversize report order/reducer count, invalid UTF-8 U+FFFD, and the ISO-8859-1 decode.
  - `markTestRun` did not run, so `.claude/.last-test-run` is stale relative to my edits.

4. Gate status
- Contract tests (core/test): PASS (192/192).
- core/scalafmtCheck and core/Test/scalafmtCheck: PASS.
- `sbt check`: FAIL, only on the 15 hadoop-owned crossModuleTests failures, the same count as before this repair.
- Provenance validation, pair-ordering, and time-window tests: PASS (inside core/test, unchanged).
- Code review: pending.

5. BLOCKED-ON
- BLOCKED-ON OWNER: hadoop-engineer
- BLOCKED-ON EVIDENCE: `sbt -batch check` exits 1 with "(crossModuleTests / Test / test) sbt.TestsFailedException: Tests unsuccessful" (87 run, 72 succeeded, 15 failed, suites listed above). No core test fails.

6. Open issues
- The MatchCandidate convention (sourceDataset=scholarchain, sourceRecordId=leftId, `+`-joined sorted snapshot, contentHash coverage) is documented but not enforced by core validation, as the work order asked. Enforcing it would be a behaviour change needing a new work order. I did not make one.
- The DBLP venue stream-key assumption is still UNVERIFIED; dataset-engineer must confirm it.
- No schema version changed. Current versions: work-v2, author-mention-v2, coauthor-pair-candidate-v2, match-candidate-v1, source-author-profile-v1, publication-mention-team-v1.
- No downstream owner needs to adapt to this repair (documentation only).
- The marker is stale until `sbt check` passes end to end.

7. Handoff to orchestrator
- Route the 15 crossModuleTests failures to hadoop-engineer (planned next).
- After that repair, rerun `sbt check` so `markTestRun` refreshes the marker, then confirm with `bash .claude/hooks/verify-tests-ran.sh --check`.
- Then send code-reviewer the four comment-only diffs.
- No human decision is needed beyond the already-ratified items.

FILES CREATED: none
FILES MODIFIED: the four files listed in section 2
MANUAL ACTION REQUIRED: none
NEXT GATE: hadoop-engineer repair, then full `sbt check`, then code review
````

---

## Part 2: hadoop-engineer (D1-D9 and the baseline comment)

### Work order (verbatim)

````text
WORK ORDER: Phase 4, repair-02 (hadoop-engineer part). Fresh context.

## Context
- Phase 4 work order and gate: `docs/agent-runs/phase-04/prompt.md`.
- Your module: `modules/hadoop/**`. Read its README. It has 6 MapReduce jobs over the new core contracts, and `hadoop/test` passes 72/72.
- test-engineer added 87 adversarial, contract, and integration tests under `tests/**` (sbt project `crossModuleTests`). 15 of them fail. All 15 are production defects in `modules/hadoop`.
- `sbt check` exits 1 with: crossModuleTests 87 run, 72 succeeded, 15 failed. core 192/192 and hadoop 72/72 pass.
- You may read `tests/**` to understand each failing test. **Never edit `tests/**`.** If you think a test is wrong, say so in your report with evidence and leave it failing. Do not weaken production behaviour to get around a test either.

## Defects to repair
Each has its failing test. Production paths are under `modules/hadoop/src/main/scala/scholarchain/hadoop/`.

**D1. Numeric source IDs are rounded.**
- Location: `sources/Js.scala:49`, `BigDecimal(n).toBigInt` on a ujson Double.
- Input: `{"corpusid": 9007199254740993}` produces `s2:9007199254740992`, and two different large IDs collapse into one work ID.
- Fix: keep integers exact by reading the raw JSON number text, or reject values that can't be represented exactly. Never round.
- Tests: SourceMissingFieldsSpec "S2 papers: a numeric corpusid above 2^53 is kept exactly or rejected, never rounded" and "two different large corpusids never collapse to one work ID".

**D2. The oversize-group sample depends on arrival order.**
- Location: `common/BoundedGroup.scala:32` keeps the first cap+1 distinct values in arrival order. That feeds `sampledMemberSourceCounts` (`blocking/BlockingJob.scala:221`, `ids/IdentifierKeysJob.scala:138`).
- Example: 3 DBLP + 3 S2 mentions of "Chen Wei" with cap 2 give `{"dblp":3}` with 1 reducer and `{"semantic_scholar":3}` with 3 reducers.
- Fix: make it order-independent while keeping reducer memory bounded. For example, keep the smallest cap+1 values by a deterministic order, or use secondary sort.
- Tests: DeterminismSpec "a different reducer count gives the same logical output", and CommonNameBlockingSpec "the oversize report of a mixed-source block does not depend on input order or reducer count".

**D3. Record-like text inside an XML comment becomes a phantom work.**
- Location: `dblp/DblpRecordScanner.scala`, findStart around line 79.
- Example: `<!-- <article key="journals/x/Ghost">…</article> -->` is accepted.
- Test: DblpXmlAdversarialSpec "a complete record inside an XML comment must not become an accepted work".

**D4. CDATA containing `<article ` cuts off the enclosing record.**
- Location: the same scanner, around line 125.
- Test: DblpXmlAdversarialSpec "record-like text inside CDATA in a title must not cut the enclosing record".

**D5. A valid end tag with whitespace (`</article >`) is not recognised.**
- Location: the scanner compares exactly `</name>` (line 101), so the record is lost when it is the last one before `</dblp>`.
- Test: DblpXmlAdversarialSpec "an end tag with whitespace before '>' (valid XML) closes the record, also as last record".

D3, D4, and D5 must keep every existing split-boundary guarantee: any split point gives the same records, and a split that starts inside a comment or CDATA must not misread its contents. Add hadoop unit tests for split points that fall inside comments and CDATA.

**D6. Entities can nest through character references.**
- Location: `dblp/DblpEntities.scala:22`. `SafeValue` allows `&#38;`, which decodes to `&`. As a result `<!ENTITY b "&#38;a;&#38;a;">` makes `&b;` expand to "xx", which contradicts the documented "expansion cannot nest".
- Test: DblpXmlAdversarialSpec "an entity value that encodes '&' as a character reference must not create nested expansion".

**D7. Invalid or undeclared encodings are silently replaced with U+FFFD.**
- Location: `dblp/DblpExtractJob.scala:82`, `value.toString`. Hadoop Text decodes with replacement, and the parser assumes UTF-8.
- Fix: decode strictly. A record with invalid UTF-8 is rejected with a reason code and counted, never accepted as U+FFFD. A file declared in another encoding (for example ISO-8859-1) is either decoded as declared or rejected. The decision must be deterministic under splitting.
- Tests: DblpExtractMrAdversarialSpec "invalid UTF-8 bytes in a record are never accepted as U+FFFD replacement characters", and "a file declared ISO-8859-1 is decoded as declared or rejected, never mis-decoded".

**D8. TextNorm defects** (`common/TextNorm.scala:39-47`).
- (a) Zero-width and other default-ignorable characters (U+200B, U+200C, U+200D, U+2060, U+FEFF, U+00AD) become token breaks: "Al\u200Bda" gives "al da". They must be removed, not turned into token breaks.
- (b) U+1E9E (ẞ) breaks idempotence: GROẞ gives "groß", then "gross". Capital and small sharp s must normalise identically, and normalise(normalise(x)) == normalise(x).
- (c) **Human decision: fold Latin diacritics only.** Remove combining marks only when they follow a Latin-script base character (é→e, ü→u, and so on). Keep marks that carry meaning in other scripts, for example Devanagari vowel signs (कोमल must stay distinct from कमल).

Bump the normalization policy version (`hadoop-normalize-v1` → v2) because outputs change, and update the README.
- Tests: UnicodeNormalizationSpec "visibly different Devanagari names do not collapse to one normalized name", "zero-width and other default-ignorable characters do not split a name into tokens", "normalization is idempotent, including capital sharp s (U+1E9E)", and "capital and small sharp s normalize to the same string".

**D9. A flag on an accepted record is counted as a schema failure.**
- Location: `common/EntityReducer.scala:52`. `categoryCounter` maps the flag MALFORMED_IDENTIFIER_DROPPED (raised on an accepted record) to `SCHEMA_FAILURE_RECORDS`.
- Fix: required counters must reconcile with rejects. A flag on an accepted record must not count as a schema failure.
- Test: DuplicateIdSpec "Crossref DOIs that differ only in case are one work key; different content conflicts" (expects SCHEMA_FAILURE_RECORDS = 0).

## Baseline comment (human-approved decision)
The human accepted, as the Phase 4 baseline:
- your three exact-key blocking families (`mention-surname-initial`, `mention-orcid`, `work-doi`) plus the existing ones;
- the `hadoop-mc-features-v1` feature list;
- the MatchCandidate provenance convention: sourceDataset `scholarchain`, sourceRecordId = left member ID, snapshot = sorted distinct member labels joined with `+`, contentHash over both members' feature inputs. domain-engineer has now documented it on core's `MatchCandidate`.

Record this as a concise doc comment at the definition sites in `matching/` and `blocking/`, and in the README. Mark it "Human-approved decision (Phase 4, repair-02): Phase 4 baseline, not match policy; entity-resolution may replace it in Phase 5."

## Constraints
- Scope: `modules/hadoop/**` only.
- Every fix needs a hadoop unit or feature test in `modules/hadoop/src/test/**` that fails without it, in addition to test-engineer's tests.
- No hardcoded thresholds.
- Repeat-run byte-identity must still hold.
- No AWS, no EMR.
- If you need core changes, return BLOCKED-ON domain-engineer with the exact spec.
- Format with `hadoop/scalafmtAll` only.
- Do not stage or commit.

## Finish
Run `sbt check`. It must exit 0, with crossModuleTests at 87/87. Report its actual output and re-report the local pipeline counters and stats, since normalization v2 may change them. Use the structured final report format from docs/agents.md, and include a per-defect line: fixed, test name, file:line.
````

### Owner's final report (verbatim)

````text
STATUS: BLOCKED-ON
OWNER: hadoop-engineer
WORK ORDER: Phase 4, repair-02 (hadoop-engineer part): D1 to D9 plus the baseline doc comments.

BLOCKED-ON OWNER: human
BLOCKED-ON EVIDENCE: One of the 87 cross-module tests contradicts the human decision on D8(c) ("fold Latin diacritics only... keep marks that carry meaning in other scripts"). The test is `tests/adversarial/scholarchain/tests/adversarial/UnicodeNormalizationSpec.scala:57`, "non-Latin scripts keep their letters (CJK, Greek, Cyrillic, Arabic, Hebrew, Hangul)". It asserts `n("Γιώργος Παπαδόπουλος") == "γιωργος παπαδοπουλος"`, which means the Greek tonos must be removed. Greek is not Latin script, so under the human rule the tonos stays. Actual output from `sbt check`:
`"γι[ώργος παπαδό]πουλος" did not equal "γι[ωργος παπαδο]πουλος" (UnicodeNormalizationSpec.scala:57)`
I followed the human decision and left the test failing, as the work order requires. I did not edit `tests/**` and did not widen the rule. The human needs to pick one of two options:
- (a) extend folding to Greek (and possibly Cyrillic) letters. That is a one-line script-set change in `TextNorm.dropIgnorablesAndLatinMarks`, plus a test update.
- (b) keep "Latin only" and have test-engineer change that one assertion. The other assertions in the same test (Cyrillic stays Cyrillic with 2 tokens, CJK, Hebrew, Arabic, Hangul) pass.

## 1. Summary
All nine defects are fixed in `modules/hadoop`, each with new hadoop unit, feature, or MapReduce tests. hadoop has 96/96 passing (was 72) and core 192/192. crossModuleTests is at 86/87. The only failure is the Greek-tonos assertion above, which conflicts with the human's "Latin only" decision. So `sbt check` exits 1 and the test marker was not updated.

## 2. Artifacts changed (all under modules/hadoop/**; the whole tree is still untracked in git)
Main (`modules/hadoop/src/main/scala/scholarchain/hadoop/`):
- `dblp/DblpRecordScanner.scala`: modified. Rewritten as a byte-level lexer, with new `forSplit`.
- `dblp/DblpXmlInputFormat.scala`: modified. The reader lexes from byte 0 and returns only the split's own records.
- `dblp/DblpEncoding.scala`: created. Encoding detection and strict decoding.
- `dblp/DblpExtractJob.scala`: modified. Strict decoding, INVALID_ENCODING and UNSUPPORTED_ENCODING rejects, end tags with whitespace accepted in the RECORD_TOO_LARGE check.
- `dblp/DblpEntities.scala`: modified. New `isSafeValue`, and the internal subset is found at byte level and decoded with the file's charset.
- `common/RejectRecord.scala`: modified. Two reason codes added (additive within hadoop-reject-v1).
- `common/EntityReducer.scala`: modified. `categoryCounter` now returns `Option[Counter]`.
- `common/BoundedGroup.scala`: modified. Keeps the smallest cap+1 values; oversize format bumped to `hadoop-oversize-group-v2`.
- `common/TextNorm.scala`: modified. Now `hadoop-normalize-v2`.
- `sources/Js.scala`: modified (exact-integer guard).
- `blocking/BlockingJob.scala`, `matching/MatchFeatures.scala`: modified (baseline doc comments).

Tests (`modules/hadoop/src/test/scala/scholarchain/hadoop/`):
- Created: `dblp/DblpEncodingSpec.scala`, `dblp/DblpEntitiesSpec.scala`, `dblp/DblpExtractEncodingSpec.scala` (real MapReduce), `common/BoundedGroupSpec.scala`.
- Modified: `dblp/DblpRecordScannerSpec.scala` (+5 tests), `common/TextNormSpec.scala` (+4 tests), `sources/SourceNormalizersSpec.scala` (+1 test).

Docs: `modules/hadoop/README.md`, modified. Adds a DBLP reader section, normalize-v2, oversize-group-v2, the counter rule, the numeric-ID rule, and the human-approved baseline note.

## Per-defect status
- **D1, fixed.** `sources/Js.scala:60`. A whole JSON number at or above 2^53 is rejected as MALFORMED_FIELD, never rounded. Below 2^53 it is exact. A JSON string ID is kept exactly. Test: SourceNormalizersSpec "numeric source IDs are exact below 2^53 and rejected at or above it, never rounded".
- **D2, fixed.** `common/BoundedGroup.scala:30-42` keeps the cap+1 smallest distinct values, so the result does not depend on order. Format is now `hadoop-oversize-group-v2`. Tests: BoundedGroupSpec "the kept sample of an oversize group does not depend on arrival order" (every permutation) and "the oversize report counts the sources of the order-independent sample".
- **D3, fixed.** `dblp/DblpRecordScanner.scala:196,224-233`. Comments, CDATA, processing instructions and the DOCTYPE are lexed. A split starts lexing from byte 0 via `forSplit` (line 330, used in `DblpXmlInputFormat`). Tests: DblpRecordScannerSpec "record-like text in comments, CDATA, PIs, and the DOCTYPE never becomes a record" and "every two-way split point, also inside comments and CDATA, gives the same records". DblpExtractEncodingSpec "comments, CDATA, and spaced end tags give the same works for whole-file and tiny splits" covers the same at MapReduce level.
- **D4, fixed.** `dblp/DblpRecordScanner.scala:145,286`: CDATA inside a record is copied without being interpreted. Tests: the same scanner tests, plus "three-way splits 1..9 bytes apart and one-byte splits give the same records" and "an oversize record is lexed through its real end: record-like text in its tail is ignored".
- **D5, fixed.** `dblp/DblpRecordScanner.scala:291-297` accepts `</name` followed by optional whitespace then `>`. The mapper's RECORD_TOO_LARGE check uses `</el\s*>$` (`DblpExtractJob.scala`). Test: DblpRecordScannerSpec "an end tag with whitespace before '>' closes the record, also as the last record".
- **D6, fixed.** `dblp/DblpEntities.scala:32,47`. A character reference that decodes to `&` or `<`, or to a non-XML character, makes the value unsafe. Tests: DblpEntitiesSpec "character references that decode to '&' or '<' make an entity value unsafe" and "an entity spelled with '&#38;' is not declared, so using it rejects the record".
- **D7, fixed.** `dblp/DblpEncoding.scala:38` handles detection. `dblp/DblpExtractJob.scala:150` handles strict decoding.
  - UTF-8, US-ASCII and ISO-8859-1 are decoded as declared.
  - An invalid byte rejects the record with INVALID_ENCODING. The reject's raw text shows the byte as `\xFC`, never U+FFFD.
  - Any other declared encoding rejects every record with UNSUPPORTED_ENCODING.
  - A UTF-16/32 file fails the job.
  - Every mapper reads the same file head, so the decision is the same for every split.
  - Tests: DblpEncodingSpec (3 tests); DblpExtractEncodingSpec "invalid UTF-8 rejects its record with INVALID_ENCODING; no U+FFFD anywhere", "a file declared ISO-8859-1 is decoded as declared, also with tiny splits", and "an unsupported declared encoding rejects every record with UNSUPPORTED_ENCODING".
- **D8, fixed with one human conflict (see BLOCKED-ON).** `common/TextNorm.scala`: lines 56 and 68 handle ignorable characters and the Latin-only mark rule; line 35 is the version.
  - The pipeline is: NFKD, remove default-ignorables, remove marks only after a Latin letter or with no base, lowercase, fold letters (ẞ becomes ß, then ss), collapse non-word runs, then NFC.
  - Version is now `hadoop-normalize-v2`, and the README is updated.
  - Tests in TextNormSpec: "the algorithm version is hadoop-normalize-v2", "default-ignorable characters are removed, not turned into token breaks", "capital and small sharp s both become ss, and normalization stays idempotent", and "only Latin diacritics are folded; marks of other scripts are kept".
  - The four D8 cross-module tests named in the work order now pass.
- **D9, fixed.** `common/EntityReducer.scala:43,52-60`. A flag counts only as a conflict, and only when the flag reports one. Other flags count in FLAGGED_RECORDS only, never as SCHEMA_FAILURE. Test: BoundedGroupSpec "a flag on an accepted record is never counted as a schema failure". The cross-module DuplicateIdSpec test now passes.
- **Baseline comment, done.** The exact text "Human-approved decision (Phase 4, repair-02): Phase 4 baseline, not match policy; entity-resolution may replace it in Phase 5." is on `BlockingFamily` (blocking/BlockingJob.scala), on the `MatchFeatures` object, and on `MatchFeatures.candidate` (provenance convention), and is in the README.

## 3. Tests/commands run
1. `sbt -batch "hadoop/scalafmtAll" "hadoop/test" "crossModuleTests/test"` (first pass): exit 1. hadoop 72/72; crossModuleTests 86 passed, 1 failed (UnicodeNormalizationSpec, the Greek tonos test).
2. Same command after adding my tests: exit 1. hadoop "Tests: succeeded 96, failed 0"; crossModuleTests "Tests: succeeded 86, failed 1", same test.
3. `sbt -batch "hadoop/scalafmtAll" check`: **exit 1**. Output:
   - core: `Tests: succeeded 192, failed 0`
   - crossModuleTests: `Tests: succeeded 86, failed 1` — `scholarchain.tests.adversarial.UnicodeNormalizationSpec` "non-Latin scripts keep their letters ..." `"γι[ώργος παπαδό]πουλος" did not equal "γι[ωργος παπαδο]πουλος" (UnicodeNormalizationSpec.scala:57)`
   - hadoop: `Tests: succeeded 96, failed 0`
   - `[error] (crossModuleTests / Test / test) sbt.TestsFailedException: Tests unsuccessful`
   - markTestRun did not run, so `.claude/.last-test-run` is stale.

Local bounded pipeline counters (LocalPipelineSpec over `datasets/samples`, 2 reducers per job, from this `sbt check`):
| Job | Input | Accepted | Rejected | Other non-zero counters |
|---|---|---|---|---|
| dblp-extract | 6 | 5 | 1 | UNSUPPORTED 1; MENTIONS_WRITTEN 11; DERIVED_ENTITIES_WRITTEN 2; DERIVED_ENTITY_DUPLICATES_MERGED 3 |
| source-normalize | 20 | 20 | 0 | CONFLICT 1; FLAGGED 1; MENTIONS 20; PROFILES 11; DERIVED 6, merged 4 |
| identifier-keys | 14 | — | 0 | KEYS_EMITTED 30; GROUPS_WRITTEN 6; SINGLETONS 12 |
| blocking | 14 | — | 0 | BLOCK_KEYS_EMITTED 105; BLOCKS_WRITTEN 22; BLOCK_SINGLETONS 6 |
| match-candidates | 22 | 251 | 0 | GENERATED 251; WRITTEN 251 |
| team-pairs | 14 | 22 | 0 | EMITTED_PAIRS 22; PAIRS_WRITTEN 22; PAIRS_SAME_SOURCE_AUTHOR 1; TEAMS_WRITTEN 14; TEAMS_SINGLE_AUTHOR 2 |

In every job DUPLICATE, MISSING_KEY, SCHEMA_FAILURE, OVERSIZE_BLOCKS and OVERSIZE_AUTHOR_TEAMS are 0. In source-normalize the MALFORMED_IDENTIFIER_DROPPED flag now counts only in FLAGGED_RECORDS (the D9 rule).

Stats line: `LOCAL-RUN-STATS maxTeamSize=3 largestPairExpansion=3 largestBlock=11 (mention-surname-initial: 'tamarind|b') blocks=22 matchCandidates=251 features=coauthor.shared_names,dblp_key.equal,doi.equal,initials.compatible,name.normalized.equal,orcid.equal,source_author_id.equal,title.normalized.equal,venue.id.equal,work.same,year.delta`

Repeat-run results:
- LocalPipelineSpec "a second run over the same inputs into a new root writes byte-identical output": PASS.
- "rerunning into the same output path skips completed jobs": PASS.
- crossModuleTests DeterminismSpec: all passed, including "a different reducer count gives the same logical output".

## 4. Gate status
- At least two real MapReduce jobs: PASS (six jobs on LocalJobRunner).
- Record-boundary handling: PASS. Every split point and every 3-way cut in fixtures with comments, CDATA, PIs, DOCTYPE and spaced end tags, plus MapReduce runs with 17- and 23-byte splits.
- Pair-generation fixtures for 1, 2, 3, 4 authors and an oversize team: PASS.
- Visible counters and rejects: PASS.
- Repeat-run equivalence: PASS.
- Provenance in samples: PASS.
- `sbt check`: FAIL (1 cross-module test, the human-decision conflict above).
- test-engineer adversarial rerun and code review: pending.

## 5. BLOCKED-ON
`BLOCKED-ON human`: decide Greek (and possibly Cyrillic) diacritic folding versus the "Latin only" rule. Evidence is above. After the decision, the route is hadoop-engineer (option a) or test-engineer (option b).

## 6. Open issues
- **Job graph and contracts:** unchanged. The mapper value for dblp-extract is now raw record bytes, decoded strictly in the mapper. Partitioning is StableKeyPartitioner with reducers per job from settings (2 in tests). Output paths are unchanged: `run=<runId>/<job>/<kind>/dataset=<ds>/snapshot=<snap>/`.
- **Format changes:**
  - `hadoop-oversize-group-v1` became v2, because the sample rule changed.
  - `hadoop-reject-v1` gained INVALID_ENCODING and UNSUPPORTED_ENCODING. This is additive; test-engineer's fixtures pin "hadoop-reject-v1".
  - `hadoop-normalize-v2` changes `normalizedName` and `normalizedTitle` for non-Latin marks, ignorable characters and ẞ. Sample counters did not change.
- **Split-reading cost:** a split re-lexes the bytes before its start, so cost is O(file) per split. This is correct but means quadratic reads for large uncompressed files. Real DBLP comes as `.xml.gz`, which is never split. infra should prefer gz input or large splits for EMR.
- **D1 residual:** ujson exposes only Doubles, so a fractional literal that rounds to a whole number below 2^53 (for example `5.0000000000000001`) is read as 5. Exact handling would need a raw-number JSON visitor.
- **Mapper edge case:** RECORD_TOO_LARGE is inferred from the record's length and the absence of an end tag. A truncated record whose first max bytes end in an end tag inside a comment would be rejected as MALFORMED_SYNTAX instead. Either way it is rejected, never accepted.
- **Guard over-block:** the Bash guard blocked a test-file heredoc containing `.drop(` (rule `database-drop`). I wrote the file with the Edit tool instead; no workaround of the guard itself. This is an over-block to note for factory-engineer.
- **Formatter behaviour:** scalafmt turns `\uXXXX` escapes in test strings into literal (sometimes invisible) characters. My tests build such inputs from explicit code points instead.
- **Declined:** nothing outside `modules/hadoop/**`, and no core change was needed.

## 7. Handoff to orchestrator
- **Human decision first:** Greek and Cyrillic diacritic folding versus "Latin only" (UnicodeNormalizationSpec:57). Then route to hadoop-engineer (extend the folded script set) or test-engineer (change that assertion).
- **After that:** rerun `sbt check`, then test-engineer's adversarial rerun, then code-reviewer.
- **Do not accept COMPLETE:** the marker is stale because `check` failed.
- No EMR or AWS action was taken, and nothing was staged or committed.

FILES CREATED: dblp/DblpEncoding.scala; test dblp/DblpEncodingSpec.scala, dblp/DblpEntitiesSpec.scala, dblp/DblpExtractEncodingSpec.scala, common/BoundedGroupSpec.scala (under modules/hadoop/src/...)
FILES MODIFIED: as listed in section 2
ASSUMPTIONS: the human's "Latin only" rule governs Greek; additive reason codes are allowed within hadoop-reject-v1
RISKS: the split re-read cost; the D1 fractional-literal edge case
MANUAL ACTION REQUIRED: the human decision above
NEXT GATE: human decision, then `sbt check` 87/87, then test-engineer and code-reviewer
````

Human decision (the human's answer to the orchestrator): **fold Latin and Greek diacritics.**
Cyrillic marks are kept (й and ё are distinct letters), and Indic marks are kept, as decided before.

---

## Part 3: hadoop-engineer (Greek folding follow-up, fresh context)

### Work order (verbatim)

````text
WORK ORDER: Phase 4, repair-02 follow-up (hadoop-engineer). Fresh context, small scoped change.

## Context
- Phase 4 is in `docs/agent-runs/phase-04/prompt.md`. Your module is `modules/hadoop/**`; read its README.
- The previous hadoop-engineer run fixed defects D1 to D9. Name normalization is now `hadoop-normalize-v2` in `modules/hadoop/src/main/scala/scholarchain/hadoop/common/TextNorm.scala`. That run left this pipeline:
  1. NFKD.
  2. Remove default-ignorable characters.
  3. Remove combining marks only when they follow a Latin letter, or have no base.
  4. Lowercase.
  5. Fold letters (ẞ to ß to ss).
  6. Collapse non-word runs.
  7. NFC.
- The function is around `dropIgnorablesAndLatinMarks` (around lines 56 and 68).
- `sbt check` currently fails on exactly one test: `tests/adversarial/scholarchain/tests/adversarial/UnicodeNormalizationSpec.scala:57`, "non-Latin scripts keep their letters (CJK, Greek, Cyrillic, Arabic, Hebrew, Hangul)". The output was:
  `"γι[ώργος παπαδό]πουλος" did not equal "γι[ωργος παπαδο]πουλος"`
- core passes 192/192, hadoop 96/96, and crossModuleTests 86/87.

## Human decision (binding)
Fold Latin **and Greek** diacritics. Remove combining marks that follow a Greek-script base letter too, for example tonos and dialytika, so `ώ` becomes `ω` and `ϊ` becomes `ι`. Keep all other marks:
- **Cyrillic marks are kept.** й and ё are distinct letters and must not fold to и and е.
- Indic and other scripts keep their marks. कोमल stays distinct from कमल.

## Required
- Implement the rule in `TextNorm.scala`. Update the doc comment and the README to say "Latin and Greek diacritics are folded; other scripts keep their marks (human decision, Phase 4 repair-02)".
- Keep the version at `hadoop-normalize-v2`. No v2 output has been accepted or published yet, so this refines the same unreleased version. Say this in the README.
- Add or extend hadoop tests in `modules/hadoop/src/test/**`. They must fail without the change. Cover:
  - Greek tonos and dialytika are folded;
  - Cyrillic й and ё are kept;
  - Devanagari vowel signs are kept;
  - idempotence for Greek.
- Never edit `tests/**`.
- Scope is `modules/hadoop/**` only. Format with `hadoop/scalafmtAll` only. Do not stage or commit.

## Finish
- Run `sbt check`. It must exit 0, with crossModuleTests at 87/87.
- Report its actual output, plus the LOCAL-RUN-STATS line and any changed pipeline counters.
- Use the structured final report format from docs/agents.md.
````

### Owner's final report (verbatim)

````text
STATUS: COMPLETE

## 1. Summary
`hadoop-normalize-v2` now removes diacritics from Greek letters as well as Latin ones, so `ώ` becomes `ω` and `ϊ` becomes `ι`. Cyrillic, Devanagari and every other script keep their marks. `sbt check` exits 0, and crossModuleTests now pass 87/87 (before: 86/87).

OWNER: hadoop-engineer
WORK ORDER: Phase 4, repair-02 follow-up (Greek diacritic folding, human decision)

## 2. Artifacts changed
All within `modules/hadoop/**`. `modules/hadoop/` is still untracked, so these are working-tree edits.
- modified `C:\Users\konum\Documents\scholarchain\modules\hadoop\src\main\scala\scholarchain\hadoop\common\TextNorm.scala`
  - New `FoldedMarkScripts = Set(LATIN, GREEK)`. A mark is kept only after a letter whose script is outside that set.
  - `dropIgnorablesAndLatinMarks` is renamed to `dropIgnorablesAndFoldedMarks` (it is private).
  - The doc comment for step 3 now says "Latin and Greek diacritics are folded; other scripts keep their marks (human decision, Phase 4 repair-02)", with examples for Cyrillic й/ё and Devanagari कोमल/कमल.
  - `Version` is still `hadoop-normalize-v2`.
- modified `C:\Users\konum\Documents\scholarchain\modules\hadoop\README.md` ("Decisions that are not match policy")
  - The normalization paragraph states the new rule.
  - It explains that the version stays `hadoop-normalize-v2` because no v2 output has been accepted or published, so this refines the same unreleased version.
- modified `C:\Users\konum\Documents\scholarchain\modules\hadoop\src\test\scala\scholarchain\hadoop\common\TextNormSpec.scala`
  - The existing Latin-only test is renamed. Its Greek assertion used to expect the tonos to be kept; it now expects `γιωργος`.
  - 4 new tests:
    - "Greek tonos and dialytika are folded, precomposed or decomposed" (U+03CE, U+03CA, U+0390, U+03AB, U+03AC, decomposed forms, polytonic U+1FA4, "Γιώργος Παπαδόπουλος" becomes "γιωργος παπαδοπουλος")
    - "Cyrillic short i and io keep their marks and stay distinct from i and ie" (й, ё, decomposed forms recompose, й ≠ и, ё ≠ е)
    - "Devanagari vowel signs are kept" (कोमल ≠ कमल, vowel sign I and virama kept)
    - "Greek normalization is idempotent" (n(n(s)) == n(s), and no non-spacing mark is left after NFD)

## 3. Tests/commands run
- `sbt "hadoop/scalafmtAll" "hadoop/testOnly scholarchain.hadoop.common.TextNormSpec"` exited 0. scalafmt reformatted 1 source, and the spec passed 12/12.
- Fail-without-change check: I temporarily set `FoldedMarkScripts` back to `Set(LATIN)`, ran the same testOnly, then restored the Greek entry.
  - Result: `Tests: succeeded 9, failed 3`, including `"γι[ώ]ργος" did not equal "γι[ω]ργος" (TextNormSpec.scala:94)` and `"[ώ]" did not equal "[ω]" (TextNormSpec.scala:104)`, plus the Greek idempotence test.
  - The Cyrillic and Devanagari tests pass both with and without the change. They guard against over-folding; they do not demonstrate this change.
- `sbt check` exited 0. Output went to the scratchpad `check.log`; key lines:
  - core: `Total number of tests run: 192` / `Tests: succeeded 192, failed 0`
  - crossModuleTests: `Total number of tests run: 87` / `Suites: completed 9, aborted 0` / `Tests: succeeded 87, failed 0, canceled 0, ignored 0, pending 0`
  - hadoop: `Total number of tests run: 100` / `Suites: completed 11, aborted 0` / `Tests: succeeded 100, failed 0` (96 before, plus the 4 new tests)
  - `[info] markTestRun: all checks passed; wrote C:\Users\konum\Documents\scholarchain\.claude\.last-test-run`
  - `[success] Total time: 81 s (0:01:21.0)`
- `LOCAL-RUN-STATS maxTeamSize=3 largestPairExpansion=3 largestBlock=11 (mention-surname-initial: 'tamarind|b') blocks=22 matchCandidates=251 features=coauthor.shared_names,dblp_key.equal,doi.equal,initials.compatible,name.normalized.equal,orcid.equal,source_author_id.equal,title.normalized.equal,venue.id.equal,work.same,year.delta`
- Team/pair job counters printed in the check log: INPUT_RECORDS 14, ACCEPTED_RECORDS 22, EMITTED_PAIRS 22, PAIRS_WRITTEN 22, PAIRS_SAME_SOURCE_AUTHOR 1, TEAMS_SINGLE_AUTHOR 2, TEAMS_WRITTEN 14, and 0 for rejected, duplicate, conflict, missing-key, schema-failure, oversize team and oversize block.
- No pipeline counter should change. A grep for Greek code points (U+0370–03FF, U+1F00–1FFF) and Greek numeric entities in `datasets/samples/**` and `modules/hadoop/src/test/resources/**` found nothing, so the sample inputs contain no Greek text and the pipeline's output cannot change.
- `bash .claude/hooks/verify-tests-ran.sh --check` (after a plain `cd` to the repo root) printed `FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.` and exited 0.
- `git -C ... status --short` shows no paths outside the pre-existing set. `tests/**` and core are untouched by me.
- One command was blocked by the guard (rule `unknown-cwd-target`). It combined log reads, git status and the marker check, with the `cd` placed mid-command. I re-ran the parts as separate read-only commands with absolute paths, which is the guard's stated safe alternative; no work was skipped.

## 4. Gate status
- Rule change implemented, with tests that fail without it: PASS (3 failures with the change reverted, shown above).
- crossModuleTests 87/87: PASS. The adversarial `UnicodeNormalizationSpec.scala:57` now passes.
- `sbt check`: PASS (exit 0, marker fresh).
- Repeat-run equivalence: PASS ("a second run over the same inputs into a new root writes byte-identical output").
- Counters and rejects visible: PASS (no changes).
- At least two real MapReduce jobs, record boundaries, pair fixtures, provenance: PASS. The existing suites are unchanged and green.
- Still pending: test-engineer adversarial cases and code review.

## 5. BLOCKED-ON
none

## 6. Open issues
- Pipeline shape, key-value contracts, output paths, rejects and partitioning are all unchanged by this follow-up. Max team size is 3, the largest pair expansion is 3, and the largest blocking group is 11 ('tamarind|b').
- The fold is by script, not a list of named marks. Every combining mark after a Greek letter is removed, including the polytonic breathings and ypogegrammeni (iota subscript). That fits "fold Greek diacritics", but a reviewer should confirm that removing the iota subscript is acceptable.
- Coptic is its own Unicode script, so Coptic letters still keep their marks.
- `README.md` records the reasoning for keeping v2: an earlier repair-02 draft kept Greek marks and was never published.
- Nothing was declined.

## 7. Handoff to orchestrator
- Route next to test-engineer for an adversarial rerun (no change to `tests/**` is needed; the target test now passes), then code-reviewer.
- Human decision needed: confirm that keeping the `hadoop-normalize-v2` version string is acceptable, given the algorithm changed for Greek before any v2 output was published.

FILES CREATED: none
FILES MODIFIED: modules/hadoop/src/main/scala/scholarchain/hadoop/common/TextNorm.scala; modules/hadoop/README.md; modules/hadoop/src/test/scala/scholarchain/hadoop/common/TextNormSpec.scala
TEST RESULTS: core 192/192, hadoop 100/100, crossModuleTests 87/87; sbt check exit 0
VALIDATION RESULTS: marker FRESH (exit 0)
ASSUMPTIONS: removing the polytonic breathings and iota subscript counts as Greek diacritic folding
RISKS: removing the iota subscript could merge distinct polytonic spellings (low impact for author names)
MANUAL ACTION REQUIRED: none (the human commits the phase)
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: test-engineer rerun, then code-reviewer
````

The orchestrator told the human that two points would stand unless the human objected: the iota
subscript is removed, and the version string stays `hadoop-normalize-v2`. The human did not object.

## Gate rerun evidence

After Part 3, the orchestrator ran `bash .claude/hooks/verify-tests-ran.sh --check`: FRESH, exit 0.
`git status --short` showed changes only under `modules/core/**`, `modules/hadoop/**`, `tests/`,
and `docs/agent-runs/phase-04/`. Both are in `commands.md`.

## Blocked-agent rerun

test-engineer ran again in a fresh context (round 2, `test-report.md` §2) against the repair-02
code. All 87 earlier tests pass. Its new tests found D10-D13 (`repair-03.md`).

## Outcome

Resolved. D1-D9 are fixed. The decision comments are in place in core and hadoop. Normalization
follows the human's Latin-and-Greek folding rule.
