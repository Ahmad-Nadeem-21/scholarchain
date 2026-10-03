# Phase 4 repair-05: code-review findings (domain, hadoop, test, dataset) and re-review

Assembled by the orchestrator per `docs/agent-runs/README.md`, "Repair records".

## Trigger

code-reviewer's first review (`review-report.md`) returned **REQUEST_CHANGES**: 0 critical, 1 major
(#1), 6 minor (#2-#7), and 5 nits (#8-#12). It also listed three unverified questions: the DBLP
`orcid` attribute, DBLP venue-name variants, and pinning of the JVM Unicode version.

Human decisions (from the human's answers to the orchestrator):
- **Disposition:** fix #1, #2, #3, #4 and #5. Batch nits #7, #9, #10, #11 and #12 into the same
  work orders. Log #6 (each split re-lexes from byte 0) and #8 (additive reject codes, no version
  bump) as known risks. Route the DBLP questions to dataset-engineer.
- **#4:** a run-inputs check plus documentation. Cross-source paths without `snapshot=` are
  documented as a deliberate deviation.
- After dataset-engineer's findings:
  - read the DBLP `orcid` attribute now, and defer `<stream>`;
  - approve one bounded 1 MiB read of real DBLP into untracked `datasets/.work/`;
  - no larger read for now;
  - whether `reference/` records belong in the subset is deferred to the subset-rule definition.
- The orchestrator stated these as defaults, and the human did not object:
  - keep `hadoop-mc-features-v1`, with no version bump after #1;
  - accept the run-inputs residuals: the same relative layout under another root is accepted, and
    the check runs only through `HadoopPipeline.run`.

## Blocked agent and owning agents

Blocked: the review gate. Owners, in the order they ran: domain-engineer (#5, #9, #10), then
hadoop-engineer (#1, #2, #3, #4, #10, #12, ORCID), then test-engineer (#7, #9, #11, new coverage).
dataset-engineer ran in parallel. Its work touches only `datasets/**` and runs no sbt build.

Two runs stopped early on an API usage limit: hadoop-engineer's part, and the extractor fix. The
orchestrator resumed each with the same work order. It told each to re-read the files it had
touched, because its edits might be partial. Both then completed their gates.

---

## Part 1: domain-engineer (#5, #9, #10)

### Work order (verbatim)

````text
WORK ORDER: Phase 4, repair-05 (domain-engineer part). Fresh context.

Context: Phase 4 is in `docs/agent-runs/phase-04/prompt.md`. code-reviewer returned REQUEST_CHANGES on the Phase 4 diff, and the human approved repairing the findings below. Current state: `sbt check` exits 0 with core 192, hadoop 119, and crossModuleTests 186. Scope is `modules/core/**` only.

## Findings to fix

### #5 (minor, risk a): unknown JSON keys are silently dropped on decode
- Location: `modules/core/src/main/scala/scholarchain/core/json/WireCodec.scala:26-44`.
- Example: a MatchCandidate line carrying `"score": 0.9` decodes and validates, and the score silently disappears. This applies to every record kind.
- Fix: in decoding, reject any object key that is not a field of the target record, with a `DecodeError`. The reviewer suggests comparing against the keys of `writeJs` of the decoded value. Make sure that approach is correct for:
  - nested records (Provenance, AuthorMention inside WorkRecord);
  - Option fields that uPickle may omit when None;
  - Map fields, whose keys are data, not field names;
  - enums.
- Add frozen negative examples, for example under `src/test/resources/wire/`, and contract tests that fail without the fix.
- Do not change any schema version unless your convention requires it. Explain your choice.

### #9 (nit): guard against unregistered tests in core
- In Scala 3, if `{` falls on the line after `test("...")`, the body is detached and the test is never registered.
- hadoop added a guard for this: `modules/hadoop/src/test/scala/scholarchain/hadoop/TestRegistrationSpec.scala`. Read it as a model.
- Add an equivalent guard for `modules/core/src/test/**`, and report declared vs registered counts. The reviewer found no detached bodies in core today.

### #10 (nit): decision marker on `sameSourceAuthor`
- `Records.scala:233-238` documents `sameSourceAuthor` but has no marker.
- Add "Human-approved decision (Phase 4, repair-01)": the pair is emitted with the flag, not rejected.
- Check that every other human-decision comment in core uses exactly the form "Human-approved decision (Phase 4, repair-0x)".

## Constraints
- Do not edit `modules/hadoop/**` or `tests/**`.
- Strict decoding may make hadoop or `tests/**` fail if they emit or decode extra keys. If `sbt check` fails only for that reason:
  - keep your change;
  - report the exact failures and their owners;
  - return BLOCKED-ON <owner>.
- Run `sbt check` after your last change and report its actual output. Do not run the repo-wide `sbt fmt`. Do not stage or commit.
- Use the structured final report format from docs/agents.md.
````

### Owner's final report (verbatim)

````text
STATUS: COMPLETE
OWNER: domain-engineer
WORK ORDER: Phase 4, repair-05 (domain-engineer part): findings #5, #9, #10

## 1. Summary
I fixed all three findings, and `sbt check` passes (exit 0).
- **#5:** core now rejects any JSON key that is not a field of the target record. This applies at the top level and inside every nested record. Map-field keys still pass through as data.
- **#9:** core has a test-registration guard.
- **#10:** `sameSourceAuthor` carries the decision marker, and the decision markers in core now use one wording.

No schema version changed. hadoop (119) and crossModuleTests (186) passed with no changes, so nothing downstream broke.

## 2. Artifacts changed (all within modules/core/**)
- modified `C:\Users\konum\Documents\scholarchain\modules\core\src\main\scala\scholarchain\core\model\Records.scala`
  - All 27 case classes now carry `@allowUnknownKeys(false)` (`import upickle.implicits.allowUnknownKeys`).
  - The header comment documents the strict-decoding rule.
  - #10 marker added on `CoauthorPairCandidate`: "Human-approved decision (Phase 4, repair-01): a pair whose two mentions share a source author key is emitted with `sameSourceAuthor = true`, not rejected."
- modified `C:\Users\konum\Documents\scholarchain\modules\core\src\main\scala\scholarchain\core\json\WireCodec.scala`: documentation only (the new wire rule and why there is no version bump).
- modified `C:\Users\konum\Documents\scholarchain\modules\core\src\test\scala\scholarchain\core\WireContractSpec.scala`: a comment at line 92 said "Phase 4 repair-01 decision". It now uses the standard marker form with the correct round: "Human-approved decision (Phase 4, repair-02)", matching `SchemaVersions.scala:19`.
- created `C:\Users\konum\Documents\scholarchain\modules\core\src\test\scala\scholarchain\core\RecordStrictnessSpec.scala` (34 registered tests)
- created `C:\Users\konum\Documents\scholarchain\modules\core\src\test\scala\scholarchain\core\TestRegistrationSpec.scala` (3 tests)
- created `C:\Users\konum\Documents\scholarchain\modules\core\src\test\scala\scholarchain\core\CoreSources.scala`: test helper that locates the source trees.
- created frozen negative examples in `C:\Users\konum\Documents\scholarchain\modules\core\src\test\resources\wire\negative\`:
  - `match-candidate-unknown-key.json`: top-level `"score": 0.9`
  - `work-record-unknown-key-in-author-mention.json`: `authors[1].researcherId`
  - `canonical-researcher-unknown-key-in-provenance.json`: `provenance.reviewer`
  - `coauthor-edge-unknown-key-in-window.json`: `window.inclusive`

## 3. Tests/commands run
- `sbt "core/Test/compile"`: exit 1, 30 syntax errors. An `Edit replace_all` dropped a trailing space (`final case classX`). I repaired it with per-class edits, and `grep` confirmed no remnants.
- `sbt "core/test"`: exit 1. 229 run, 228 passed, 1 failed (`TestRegistrationSpec`). Its spec-count floor was wrong (`7 was not greater than or equal to 8`). I set the floor to 7.
- `sbt "core/scalafmt" "core/Test/scalafmt"`: exit 0. This formats the core module only, not the repo-wide `sbt fmt`. It reformatted 2 sources: the two new specs.
- `sbt check`: exit 0.
  - core: 229 run, 7 suites, 229 succeeded, 0 failed (was 192)
  - hadoop: 119 run, 15 suites, 119 succeeded, 0 failed
  - crossModuleTests: 186 run, 19 suites, 186 succeeded, 0 failed
  - final lines: `markTestRun: all checks passed; wrote ...\.claude\.last-test-run` and `[success] Total time: 319 s`
- `bash .claude/hooks/verify-tests-ran.sh --check`: exit 0, "FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source."
- One Bash command was blocked by the guard: an attempt to list uPickle jar contents with `unzip -l` after `cd "$LOCALAPPDATA/..."`, rule `unknown-cwd-target`. It was outside my Bash allowance anyway, and I did not retry it. Compiling and testing against uPickle 4.1.0 confirmed the annotation instead.

Declared vs registered test counts (#9), as printed by the guard:

| Spec | Declared | Registered |
|---|---|---|
| ConfigSpec | 13 | 13 |
| EnumWireSpec | 6 | 6 |
| RecordStrictnessSpec | 10 | 34 (loop) |
| StableIdsSpec | 24 | 24 |
| TestRegistrationSpec | 3 | 3 |
| ValidationSpec | 55 | 55 |
| WireContractSpec | 15 | 94 (loop) |

There are no detached bodies.

## 4. Gate status
- **Contract tests:** PASS (core 229/229).
- **`sbt check`:** PASS (exit 0, marker fresh).
- **Provenance validation:** PASS. The existing missing/null-provenance tests all pass, and an unknown key inside `provenance` is now rejected.
- **Pair-ordering and time-window tests:** PASS (unchanged, inside the 229). An unknown key inside `YearWindow` is now rejected.
- **Code review:** pending.

## 5. BLOCKED-ON
none

## 6. Open issues

**Design for #5.**
- I used uPickle 4.1.0's own per-class `@upickle.implicits.allowUnknownKeys(false)` instead of the reviewer's `writeJs` comparison. That comparison needs a `Writer[A]`, which would have meant changing `decode[A: Reader]` to `decode[A: ReadWriter]`. That signature change would break generic call sites I may not edit:
  - `tests/contracts/.../HadoopCoreWireContractSpec.scala:61,68` (`[A: Reader: Writer]`, `[A: Reader]`)
  - `modules/hadoop/src/test/.../LocalPipelineSpec.scala:118` (`[A: upickle.default.Reader]`)
- The annotation also makes direct `upickle.default.read` strict, not only `WireCodec.decode`.
- The four cases the work order raised:
  - **Nested records:** each class is annotated, so Provenance, AuthorMention, YearWindow, QueryLimits, RunInput, EvidenceItem, and AnswerClaim are all strict.
  - **Option fields:** None is written as `null` and the key is always present. A test confirms this still decodes.
  - **Map fields:** their keys are free. Tests confirm a new feature name, and even a field name used as a map key, are kept as data.
  - **Enums:** these are string bimaps, so they are unaffected.
- A source-scan test fails if any `final case class` in Records.scala lacks the annotation.
- The injection test adds a key to every JSON object of 25 example records. Inside record objects it requires DecodeError. Inside Map objects it requires that the decoded value never equals the original. Without the annotation, the injection tests and the frozen-negative tests fail by construction: uPickle's default drops unknown keys, which is the reviewer's finding. I did not run a separate revert experiment.

**Schema versions.** None changed. Every valid record's JSON is byte-identical, and all frozen v1/v2 examples are unchanged and pass. The documented contract was already that the wire carries exactly the record's fields. This change makes the reader enforce that rule and does not change any field's meaning.

**Residual risks.**
1. If a JSON object repeats a key, ujson keeps the last value without an error. That is a separate silent-overwrite case, not covered here.
2. Any future producer that adds extra keys will now fail decoding. That failure is intended.

**Decision-marker audit.** Every "Human-approved decision" comment in core now uses the exact form "Human-approved decision (Phase 4, repair-0x)":
- StableIds.scala:266 and :324
- Enums.scala:143
- Records.scala: the MatchCandidate pair and the new sameSourceAuthor marker
- SchemaVersions.scala:19
- WireContractSpec.scala:92 (fixed)

Not changed:
- `Validation.scala:315` "PROVISIONAL POLICY (Phase 3 repair-01, human-directed ...)" belongs to Phase 3 and uses a different label. Whether to normalize it is a human call.
- `StableIds.scala:273` and `SchemaVersions.scala:12-18` are history notes, not decision markers.

**Downstream owners that must adapt:** none required (hadoop and tests/** pass). hadoop-engineer, test-engineer, and future consumers (entity-resolution, spark, storage, rag, services) should know that unknown keys are now a DecodeError.

**Declined requests:** none.

## 7. Handoff to orchestrator
- Route to code-reviewer to re-review findings #5, #9, and #10 against the files above.
- Human decision: whether the Phase 3 "PROVISIONAL POLICY" label at `Validation.scala:315` should be normalized to the "Human-approved decision (Phase N, repair-0x)" form.
- Optional: a follow-up work order for duplicate-key detection, if it is wanted.

FILES CREATED: RecordStrictnessSpec.scala, TestRegistrationSpec.scala, CoreSources.scala, wire/negative/*.json (4)
FILES MODIFIED: Records.scala, WireCodec.scala, WireContractSpec.scala
COMMANDS RUN / TEST RESULTS / VALIDATION RESULTS: see sections 3 and 4
ASSUMPTIONS: sameSourceAuthor decision round is repair-01 (per the work order)
RISKS: duplicate JSON keys (see open issues)
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: n/a
NEXT GATE: code review
````

Orchestrator check after the report: marker FRESH, exit 0 (`commands.md`). On the Phase 3
`PROVISIONAL POLICY` label, the orchestrator recommended leaving it, because it belongs to an
already-ratified phase. The human did not ask for a change.

---

## Part 2: dataset-engineer (DBLP format questions)

### Work order (verbatim)

````text
WORK ORDER: Phase 4, dataset questions raised in code review (dataset-engineer). Fresh context. This is research and manifest/schema notes only.

Context:
- Phase 4 built Hadoop ingestion from `datasets/samples/dblp/sample.xml` and the other samples. code-reviewer raised two DBLP format questions.
- Both affect `modules/hadoop`, but you only confirm and record facts. hadoop-engineer acts on them later.
- Scope is `datasets/**` only: `datasets/dataset-manifest.yaml`, `datasets/schemas/**` (for example `datasets/schemas/dblp-xml.md`), and their license and provenance notes.

## Questions
1. **ORCID on authors.** Do real DBLP XML `<author>` (and `<editor>`) elements carry an `orcid` attribute? If so, what is its exact form (bare iD vs URL), and is it in the DTD? Other relevant attributes may exist too, such as `aux` or `pid`.
2. **Venue stream key.** core's `VenueId.fromDblpKey` takes the DBLP record key minus its last segment as the venue stream (`journals/scsynth/QuorvaneTA19` becomes `dblp-venue:journals/scsynth`), and this is marked UNVERIFIED. Is that a documented property of DBLP keys? Note any exceptions, for example `conf/icse/...` covering several booktitle variants such as "ICSE (1)" and "ICSE (2)", or other key prefixes such as `books/`, `phd/`, `tr/`, and `persons/`.

## Rules
- Use only official dblp sources: dblp.org documentation, the DTD at https://dblp.org/xml/dblp.dtd, and the dblp FAQ or XML documentation. Cite exact URLs.
- If you cannot fetch them (no web access, or blocked), say so and mark the answer UNVERIFIED. Never invent a format or attribute.
- A bounded fetch with the existing `datasets/scripts/fetch-sample.sh` is allowed only if it needs no new approval and stays within its bounded default. Otherwise do not fetch data.
- Record the findings in `datasets/schemas/dblp-xml.md` (and in the manifest if it applies), with source URLs and a verified or UNVERIFIED status. Keep the manifest's existing validation passing, if it has one.
- No Scala and no build changes. Do not stage or commit.
- Use the structured final report format from docs/agents.md. Its section 6 must give a short, exact answer to each question for hadoop-engineer and domain-engineer.
````

### Owner's final report (verbatim)

````text
STATUS: COMPLETE
OWNER: dataset-engineer
WORK ORDER: Phase 4. Answer the two DBLP format questions from code review and record the answers in `datasets/**` only.

## 1. Summary
Both questions are answered from official dblp sources. Q1: the DTD does declare an optional `orcid` attribute on `<author>` and `<editor>`, but no source I could read says whether the value is a bare iD or a URL, so that part is UNVERIFIED. Q2: dblp's own documentation calls the key prefix only a "typical" pointer to the venue, not a guarantee, and since May 2023 the DTD has a dedicated `<stream>` element for the venue. The findings are in `datasets/schemas/dblp-xml.md` (note version v2) and in the DBLP entry of the manifest. That also changes the DBLP license field from unknown to CC0 1.0, verified from the DTD header.

## 2. Artifacts changed
- modified `C:\Users\konum\Documents\scholarchain\datasets\schemas\dblp-xml.md`: rewritten as `dblp-xml-note-v2`. It has a sources table (S1 to S6) with URLs, dates, sha256 and read status, the structure and field table checked against the DTD, a Q1 section and a Q2 section.
- modified `C:\Users\konum\Documents\scholarchain\datasets\dataset-manifest.yaml` (DBLP entry only):
  - `documentation_urls`: the five sources added.
  - `license`: CC0 1.0, `verified: true`, with the source quoted.
  - `release_naming`: monthly snapshots on DROPS, DOI `10.4230/dblp.xml.YYYY-MM-DD`.
  - `upstream_schema_version`: the DTD is versioned by date plus a changelog.
  - `scholarchain_schema_version` set to `dblp-xml-note-v2`.
  - `record_boundary`, `dtd_dependency`, `subset_rule.integrated_run` and `privacy_notes[1]` updated.
  - `limitations`: the homonym-suffix entry is now sourced, and two entries were added (key prefix as venue, `orcid` attribute).
  - `open_questions`: three new items.
- Untracked and not a deliverable: `datasets/.work/dblp/dblp.dtd.first-1048576-bytes` plus its `.sha256` and `.provenance.json`, written by `fetch-sample.sh`. Git status does not list `.work`.
- Nothing under `datasets/samples/` changed, so `SHA256SUMS` is unchanged.

## 3. Tests/commands run
- `bash datasets/scripts/fetch-sample.sh --dataset dblp --url https://dblp.org/xml/dblp.dtd --max-bytes 1048576` → exit 0. "wrote …/datasets/.work/dblp/dblp.dtd.first-1048576-bytes (13134 bytes, sha256 2d864498f9eef9298662df11e3874171ff24cd4a21ab5974f1369c90acdb1ef6)". This is the manifest's own `dtd_command`, within its default bound, and it got the complete DTD.
- Bounded `curl` (max-filesize 2–5 MB) into the scratchpad, all exit 0:
  - `https://dblp.org/xml/CHANGES.txt`: 4945 bytes, read.
  - `https://dblp.org/xml/docu/dblpxml.pdf`: 171415 bytes, text extracted with `pdftotext`.
  - `https://dblp.org/xml/release/`: redirects to `https://drops.dagstuhl.de/entities/collection/10.4230/dblp.xml`, HTTP 200.
  - `https://dblp.org/faq/16154937.html` and `https://dblp.org/faq/`: both returned an "Anubis" bot-challenge page instead of the FAQ. I did not try to get past it.
- I did not fetch `dblp.xml.gz`. The manifest says a data fetch happens "under approval", so it would have needed a new approval.
- `bash datasets/scripts/validate-datasets.sh` → exit 0, "RESULT: PASS (structure, prefixes, samples, checksums); placeholders remain". Markers went from UNVERIFIED=118 PENDING=20 before to UNVERIFIED=112 PENDING=20 after.
- `bash datasets/scripts/selftest.sh` → exit 0, "selftest: 42 passed, 0 failed".

## 4. Gate status
- Manifest validation: PASS (exit 0, above).
- Script syntax: PASS by selftest (42/0). No scripts were changed.
- No large default download: PASS. The only data-script fetch was the 13 KB DTD under the 1 MiB default, and no `--full` was used.
- Sample checksums: PASS (the validator checked 7 samples, and no sample changed).
- License provenance: PASS for DBLP. CC0 1.0 is quoted from the header of `https://dblp.org/xml/dblp.dtd`, retrieved 2026-10-02T08:01:43Z, sha256 above. A second confirmation from the FAQ is still pending because it was unreadable.
- Manifest review: pending (code-reviewer).

## 5. BLOCKED-ON
none

## 6. Open issues: exact answers for hadoop-engineer and domain-engineer

**Q1. ORCID on authors**
- VERIFIED (DTD S1, changelog S2 entry of 2016-10-01): `<!ATTLIST author aux, bibtex, orcid, label CDATA #IMPLIED; type NMTOKENS #IMPLIED>`. `<editor>` has the same attributes except `bibtex`.
- `orcid` is optional and typed `CDATA`. The changelog says it is "intended to hold the ORCIDs of the respective authors/editors".
- **The value form (bare `0000-0000-0000-0000` or `https://orcid.org/…`) is UNVERIFIED.** The DTD does not constrain it, the 2009 documentation predates the attribute, the FAQ could not be read, and no real record was read.
- Until it is checked, hadoop-engineer should accept both forms, normalize to the bare 16-character iD, and reject anything else with a reason code.
- `pid` is **not declared** on `author` or `editor`. A dblp person ID is the `www` record key without its `homepages/` prefix (Ley 2009).
- `aux` is "reserved for future use, no productive auxiliary records" (changelog). The meaning of `bibtex` is not documented.
- The homonym suffix " 0001" (a space and four digits) is VERIFIED from Ley 2009, which is documentation from 2009.

**Q2. Venue stream key**
- "Key minus last segment" is **not a documented guarantee**. Ley 2009 (`https://dblp.org/xml/docu/dblpxml.pdf`) says:
  - "The second part of a DBLP key typically designates the conference series or periodical".
  - The namespace is "coarse and sometimes fuzzy", with series "renamed … split or … joined".
  - "do not make any assumption about the last part of a key".
- `fromDblpKey` therefore stays a heuristic, and its UNVERIFIED tag should stay. Note that the documentation names the *second* segment, which differs from "minus last segment" when a key has more than three segments. Whether such keys exist is UNVERIFIED.
- Multi-volume proceedings share one prefix and are told apart only in `booktitle`, e.g. "ISVC (1)" / "ISVC (2)" (VERIFIED from Ley 2009). So "ICSE (1)" and "ICSE (2)" under one `conf/icse/` prefix is expected, and `booktitle` is not a stable venue key. The ICSE case itself was not checked.
- `proceedings` records share the prefix of their papers (`conf/naa/2008`). LNCS-hosted journal volumes use `journals/…` keys on `proceedings` or `book` records.
- `homepages/` keys belong to person records in `www` elements, and the middle segment is a numeric bucket (`homepages/45/123`). They must never produce a venue ID.
- `books/`, `phd/`, `tr/`, `series/`, `persons/` and `journals/corr` are **UNVERIFIED**. The sources I could read name only `conf/*`, `journals/*` and `homepages/*`.
- The DTD has had a structured `<stream>` child since 2023-05-10. The changelog describes it as "a reference to a stream, e.g., a specific journal or conference series", and it is the documented venue-stream field. Its value format is UNVERIFIED.
- Recommendation for domain-engineer and hadoop-engineer: prefer `<stream>` when present, and use the key-prefix rule only as a labelled fallback.

**Other findings**
- The DTD allows `person` as a record next to `www`, and the 2016 changelog marks it as reserved. `make-sample.sh` does not recognize `person` yet. That is my script, but it was outside this research-only work order.
- The synthetic sample uses `&oelig;`, which `dblp.dtd` does not declare. The sample's internal subset declares it so the sample still parses, but no real DTD-based dump would use it. Parser tests should not treat it as realistic.
- The DTD fixes no order and no cardinality for any child element, including `title` and `year`. Parsers must not assume any child appears exactly once.
- The two new limitation entries in the manifest contain "UNVERIFIED" in the middle of the text, and the validator lists only values that start with the marker. They are visible in the text but not in the validator's marker list.
- Privacy: author names and ORCID iDs are personal data even under CC0. I made no change to `sample_policy`, which still means synthetic samples only.

## 7. Handoff to orchestrator
- Route to code-reviewer to review the manifest and the schema note.
- Then hadoop-engineer:
  - make `orcid` parsing accept both forms;
  - keep `www` and `homepages/` records out of venue derivation;
  - optionally read `<stream>`;
  - stop treating `oelig` as a DTD entity in tests.
- domain-engineer: decide whether `VenueId` should prefer `<stream>` and keep the key-prefix rule labelled as a heuristic.
- Human decisions:
  1. Approve one bounded read of real data: `fetch-sample.sh --dataset dblp`, the default 1 MiB, written to the untracked `datasets/.work/`. That settles the `orcid` value form, the `<stream>` format and the key prefixes.
  2. Decide whether the CC0 finding should allow real DBLP extracts under `datasets/samples/`, given author-name privacy.
  3. Optionally confirm the CC0 license in a browser at `https://dblp.org/faq/16154937.html`.

FILES CREATED: none tracked
FILES MODIFIED: `datasets/dataset-manifest.yaml`, `datasets/schemas/dblp-xml.md`
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: manifest review (code-reviewer), then phase acceptance
````

---

## Part 3: dataset-engineer (bounded 1 MiB read of real DBLP, human-approved)

### Work order (verbatim)

````text
WORK ORDER: Phase 4, bounded real-data read (dataset-engineer). Fresh context.

## Context
Your previous run recorded DBLP findings in `datasets/schemas/dblp-xml.md` (note `dblp-xml-note-v2`) and the DBLP manifest entry. Read both. These points were left UNVERIFIED because no real record had been read:
- the value form of the `orcid` attribute on `<author>` and `<editor>` (bare iD vs URL);
- the value format of `<stream>`;
- which key prefixes occur (`books/`, `phd/`, `tr/`, `series/`, `persons/`, `journals/corr`), and whether keys have more than three segments.

## Human approval (exact scope)
The human approved **one** bounded fetch:
- the command is `fetch-sample.sh --dataset dblp`;
- the size is the default bound, 1 MiB;
- the output goes to untracked `datasets/.work/`.

Nothing beyond that is approved:
- no `--full`;
- no second or larger fetch;
- no copying real data into `datasets/samples/` or any tracked file.

## Task
1. Run the manifest's bounded DBLP data command once, at its default 1 MiB bound. If the command needs a `--url`, take the URL from the manifest. If the manifest has no data URL, take it from an official dblp source you already cited. Report the exact command, the byte count, and the sha256.
   - If the data file is gzip-compressed, the first 1 MiB may not decompress cleanly to the end. Decompress what you can, read it with bounded tools, and say what was readable.
2. From the bytes you read, record:
   - the observed `orcid` value forms, with counts;
   - the observed `<stream>` value forms, with counts;
   - the observed key prefixes and segment counts, with counts.
   Record only aggregate counts and formats, never real names or ORCID iDs. Author names and ORCIDs are personal data.
3. Update `datasets/schemas/dblp-xml.md` and the manifest:
   - change VERIFIED or UNVERIFIED only where the observation settles a point;
   - note that a 1 MiB prefix is not representative of the full dump.
4. Delete nothing. Leave the fetched bytes in `datasets/.work/`, which is untracked.
5. Run `bash datasets/scripts/validate-datasets.sh` and `bash datasets/scripts/selftest.sh`, and report their output.

## Rules
- Scope is `datasets/**` only. No Scala.
- Do not stage or commit.
- If fetching would need anything beyond the approved scope, stop and return BLOCKED-ON human.
- Use the structured final report format from docs/agents.md. Section 6 must give exact answers that hadoop-engineer and domain-engineer can use.
````

### Owner's final report (verbatim)

````text
STATUS: COMPLETE
OWNER: dataset-engineer
WORK ORDER: Phase 4, bounded real-data read (dataset-engineer)

## 1. Summary
I ran the approved 1 MiB DBLP fetch once and read it using aggregate counts only. It answers the `orcid` question: all observed values are bare iDs. It does not answer the `<stream>` question (no `<stream>` elements in the prefix), and it answers the key-prefix question only for `reference/`. It also showed that records do not reliably start at the beginning of a line, which means our own `make-sample.sh` extractor will merge and drop records on real DBLP data.

## 2. Artifacts changed (all within `datasets/**`)
- modified `C:\Users\konum\Documents\scholarchain\datasets\schemas\dblp-xml.md`: note bumped from `dblp-xml-note-v2` to `dblp-xml-note-v3`. Adds source S7, a representativeness warning, an S7 aggregate table, and updates to Structure, the attribute table, Q1 and Q2.
- modified `C:\Users\konum\Documents\scholarchain\datasets\dataset-manifest.yaml` (dblp entry only): `availability`, `documentation_urls`, `encoding`, `record_boundary`, `dtd_dependency`, `size.observed`, `checksums.local`, `scholarchain_schema_version` (now `dblp-xml-note-v3`), `limitations` (DOI, homonym, new non-representativeness entry, key/stream, orcid), and `open_questions` (narrowed, plus a new DEFECT entry).
- Note: both files already had uncommitted edits from my previous Phase 4 run, so `git diff` shows those too.
- Untracked and git-ignored (`datasets/.gitignore` has `.work/`), nothing deleted:
  - `datasets/.work/dblp/dblp.xml.gz.first-1048576-bytes`, with `.sha256` and `.provenance.json`
  - `datasets/.work/dblp/dblp.xml.gz.first-1048576-bytes.decompressed-prefix.xml`, the `gzip -dc` output
- No real names or ORCID iDs were written to any file, tracked or in the scratchpad. Only counts and regex shapes were recorded. The scratchpad holds only entity-name lists.

## 3. Tests/commands run
- `cd /c/Users/konum/Documents/scholarchain && bash datasets/scripts/fetch-sample.sh --dataset dblp`: exit 0. This is the single approved fetch. I passed no `--url`, so the script used its built-in default `https://dblp.org/xml/dblp.xml.gz`, which is also the manifest's `data_urls[0]`. Output:
  ```
  [fetch-sample.sh] dataset:     dblp
  [fetch-sample.sh] source_url:  https://dblp.org/xml/dblp.xml.gz
  [fetch-sample.sh] bound:       first 1048576 bytes (HTTP Range + local cap)
  [fetch-sample.sh] target:      /c/Users/konum/Documents/scholarchain/datasets/.work/dblp/dblp.xml.gz.first-1048576-bytes
  [fetch-sample.sh] wrote /c/Users/konum/Documents/scholarchain/datasets/.work/dblp/dblp.xml.gz.first-1048576-bytes (1048576 bytes, sha256 82261cb8cd9575c5e47ab8afd7c72e76456ea8dfed03cd89678cb39615b6e2f3)
  [fetch-sample.sh] note: a bounded prefix of a compressed file is a truncated archive by design; use make-sample.sh to extract complete records.
  ```
  The provenance sidecar records `retrieved_at_utc` 2026-10-02T08:20:24Z and `bytes_written` 1048576.
- `gzip -dc <prefix> > <...>.decompressed-prefix.xml`: exit 1, `gzip: ...: unexpected end of file`. This is expected for a truncated prefix. It still produced 9425550 bytes and 196416 lines of readable XML. The last record is cut off mid-`<ee>`.
- Read-only aggregations of the decompressed prefix with `grep`, `sed`, `awk`, `sort` and `uniq`. All exited 0, and the results are in section 6. One attempt was blocked by `guard-dangerous.sh` (rule `opaque-write-argument`) because I passed `awk` a variable path after a `cd`. I reran it with the literal absolute path, which is the guard's own stated safe alternative. That was not a workaround: the command and target were the same, just written literally.
- `sha256sum -c dblp.xml.gz.first-1048576-bytes.sha256`: `dblp.xml.gz.first-1048576-bytes: OK`, exit 0.
- `bash datasets/scripts/validate-datasets.sh`: exit 0.
  - Ended with `RESULT: PASS (structure, prefixes, samples, checksums); placeholders remain, see markers above`.
  - Before that: `datasets: crossref, dblp, openalex, orcid, semantic_scholar`, `samples checked: 7`, `markers: UNVERIFIED=110 PENDING=20`.
  - The dblp markers it lists are `snapshot.snapshot_date`, `snapshot.retrieval_date`, `size.observed`, `checksums.local` (PENDING, for the pinned full snapshot), plus `release_naming`, the three `size.expected_*` fields, `checksums.upstream_published`, `subset_rule.integrated_run`, `update_method.incremental`, `update_method.staleness`, `privacy_notes[2]`, and `limitations[2]`, `[5]`, `[6]`.
- `bash datasets/scripts/selftest.sh`: exit 0, `selftest: 42 passed, 0 failed`. That covers `bash -n` on all 6 scripts, all fetch bound and refusal tests, and all make and validate tests.
- `git status --short datasets`: ` M datasets/dataset-manifest.yaml`, ` M datasets/schemas/dblp-xml.md`. `datasets/.work/` shows as `!!` (ignored).

## 4. Gate status
- Manifest validation: PASS (validate-datasets.sh exit 0).
- Script syntax: PASS (selftest's `bash -n` on all 6 scripts). No scripts were changed.
- No large default download: PASS. Selftest passes "dblp dry-run defaults to 1 MiB bound", "default run caps an oversize response" and "above 64 MiB ceiling without --full is refused". The real run wrote exactly 1048576 bytes.
- Sample checksums: PASS (validate-datasets.sh checks samples). Samples are unchanged and no real data went into `datasets/samples/`. The fetched prefix checksum verified with `sha256sum -c`.
- License provenance: unchanged. CC0 1.0 from the dblp.dtd header (S1); the FAQ confirmation is still pending.
- Manifest review: pending (code-reviewer).

## 5. BLOCKED-ON
none

## 6. Open issues: exact answers for hadoop-engineer and domain-engineer
Source S7 is the first 1048576 bytes of `https://dblp.org/xml/dblp.xml.gz`, the daily rolling dump rather than a pinned snapshot. It was retrieved 2026-10-02T08:20:24Z, sha256 `82261cb8cd9575c5e47ab8afd7c72e76456ea8dfed03cd89678cb39615b6e2f3`, and decompressed to 9425550 bytes. **It is not representative.** Every record in it is a `reference/` record (`incollection` 22120, `book` 102, `proceedings` 2; 22224 start tags, 22223 complete). It contains no `article`, `inproceedings`, `www`, `phdthesis`, `mastersthesis`, `person` or `data` records. All counts below are prefix counts, not rates.

**A. `orcid` value form: settled for S7.**
- All 2051 of 2051 values match `^[0-9]{4}-[0-9]{4}-[0-9]{4}-[0-9]{3}[0-9X]$`: the bare 19-character iD, 16 digits plus 3 hyphens.
- 2010 are on `author` and 41 on `editor`. 187 end in upper-case `X`.
- I observed no `https://orcid.org/` or `http://` form and no lower-case `x`.
- `orcid` is the only attribute I saw on `author` or `editor`, so there is no `pid`.
- Recommendation, not policy: treat the bare form as canonical, and reject any other shape with a reason code rather than silently normalizing it. Whether other forms occur elsewhere in the dump is still UNVERIFIED.

**B. `<stream>` value format: not settled.** There were 0 `<stream>` elements in 22224 records. Venue derivation must work when `stream` is absent. The format is still UNVERIFIED.

**C. Key prefixes and segment counts.**
- `reference/` is VERIFIED to occur: 22224 of 22224 keys, all exactly 3 segments (`reference/<work>/<entry>`), with 53 distinct second segments.
- Record attributes: `mdate key publtype` 20259; `mdate key` 1964. `publtype` is always `encyclopedia`. No `cdate`.
- `books/`, `phd/`, `tr/`, `series/`, `persons/`, `journals/corr`, `conf/`, `journals/` and `homepages/` were not observed, so they stay UNVERIFIED from real data. Keys with more than 3 segments were also not observed and stay UNVERIFIED.
- Whether `reference/` encyclopedia chapters belong in the subset rule is a policy question.

**D. Other settled facts, useful to hadoop-engineer.**
- **Encoding:** line 1 is `<?xml version="1.0" encoding="ISO-8859-1"?>`. Decode as ISO-8859-1, not UTF-8. The bytes are pure ASCII with 0 CRs.
- **DOCTYPE:** line 2 is `<!DOCTYPE dblp SYSTEM "dblp.dtd">` (relative). The root `<dblp>` has no `mdate`.
- **Entities:** 38 distinct named entities. All are declared in dblp.dtd except `amp`, which XML predefines. Examples are `eacute`, `uuml` and `reg`. The parser needs the DTD or an equivalent entity table. Numeric references such as `&#8482;` also occur.
- **Record boundaries:** records do NOT reliably start a line. 19296 of 22224 start tags come right after the previous record's close tag on the same line (`</incollection><incollection mdate=... key=...>`). Boundaries must be found by tag, not by line start. Elements inside a record sit one per line, with a maximum line length of 180.
- **`ee`:** `https://doi.org/<doi>` in 20595 of 22477 `ee` elements. Other hosts include publisher pages and `https://www.wikidata.org` (283). `ee type="archive"` appears 83 times.
- **`url`:** always the dblp-relative `db/reference/...`.
- **Homonym suffix:** still current practice. 1524 author or editor values end in a space plus 4 digits.

**E. DEFECT in my own artifact (not fixed; outside this work order's task list).** `C:\Users\konum\Documents\scholarchain\datasets\scripts\lib\extract_sample.py`, `START_RE` at line 34, matches a record start only at the beginning of a line. On the same-line layout in D, it would attach the next record's opening to the previous record and then drop that next record. The selftest does not cover this layout. Until it is fixed, `make-sample.sh --format dblp-xml` must not be used on real DBLP data. This is recorded in the manifest's open_questions.

**F. Still open:** the pinned snapshot date, full size and record count, the upstream checksum, the CC0 second confirmation from the FAQ (bot-challenged), the `<stream>` format, non-`reference/` prefixes, and `<person>` support in the extractor.

## 7. Handoff to orchestrator
- Route to code-reviewer for manifest and schema-note review. Specifically, ask them to check that no real names or iDs appear and that every count matches the commands above.
- Route a follow-up work order to dataset-engineer to fix `extract_sample.py` record-boundary detection, with selftest cases for same-line records and `<person>`. No new fetch is needed for that.
- Tell hadoop-engineer and domain-engineer about section 6 A to D: ISO-8859-1, DTD entities, tag-based boundaries, and the bare ORCID form.
- Human decision required: whether to approve a second, larger bounded read to settle `<stream>` and the non-`reference/` prefixes. Options are `--max-bytes` up to 64 MiB, or a range further into the file (which would need a script change). It is unknown how far the `reference/` section extends, so a bigger prefix may still not reach other key families.
- Human decision required: whether `reference/` encyclopedia records belong in `dblp-subset-v1`.
````

Human decisions after this report: no larger read for now. Whether `reference/` records belong in
the subset is deferred to the subset-rule definition.

---

## Part 4: dataset-engineer (extractor record-boundary fix)

### Work order (verbatim)

````text
WORK ORDER: Phase 4. Fix the DBLP record-boundary defect in the sample extractor (dataset-engineer). Fresh context.

## Context
Your previous run read the approved 1 MiB DBLP prefix, which is untracked at `datasets/.work/dblp/dblp.xml.gz.first-1048576-bytes` plus its decompressed prefix. It found two things:
- 19296 of 22224 record start tags follow the previous record's close tag on the same line (`</incollection><incollection mdate=... key=...>`).
- `datasets/scripts/lib/extract_sample.py`, `START_RE` at line 34, matches a record start only at the beginning of a line. On real data it would attach the next record's opening to the previous record and then drop that record.

You recorded this as a DEFECT in the manifest's open_questions. The DTD also allows `<person>` (reserved), which the extractor does not recognise.

## Task
1. Fix record-boundary detection in `extract_sample.py` so records are found by tag, wherever they occur on a line. Handle:
   - several records on one line;
   - a record start immediately after `>`;
   - every record type the DTD declares, including `person` and `data`, if declared.

   Comments, CDATA and attribute values containing record-like text must not create records. If the extractor cannot handle those safely, it must fail loudly and never mis-extract.
2. Add selftest cases to `datasets/scripts/selftest.sh` (or its fixtures) for:
   - same-line records;
   - three records on one line;
   - a `person` record;
   - a record-like string inside a comment.

   Use only synthetic fixtures with no real names. Each new test must fail without the fix.
3. Optionally, sanity-check the fixed extractor against the untracked decompressed prefix by count only. For example, extracting N records gives N complete records. Do not copy real data anywhere tracked.
4. Update the manifest open_questions entry from DEFECT to fixed, with the evidence.

## Rules
- Scope is `datasets/**` only.
- No new fetch. Nothing real goes into `datasets/samples/`.
- If you change any sample file, update `SHA256SUMS` through the existing process. Prefer not to change samples.
- Run `bash datasets/scripts/selftest.sh` and `bash datasets/scripts/validate-datasets.sh` and report their actual output.
- Do not stage or commit.
- Use the structured final report format from docs/agents.md.
````

Resume message after the usage-limit stop (verbatim):

````text
Resume your work order to fix the DBLP sample extractor's record boundaries. You stopped on an API usage limit while rewriting the extractor, and the limit has reset. Your edits to `datasets/scripts/lib/extract_sample.py` may be partial. Re-read the file before you continue.

Two human decisions arrived meanwhile:
- No larger DBLP read for now.
- Whether `reference/` encyclopedia records belong in `dblp-subset-v1` is to be decided when the subset rule is defined. Record that as an open question in the manifest.

The work order, scope, and rules are otherwise unchanged. Finish with selftest, validate, and the structured report.
````

### Owner's final report (verbatim)

````text
STATUS: COMPLETE
OWNER: dataset-engineer
WORK ORDER: Phase 4. Fix the DBLP record-boundary defect in the sample extractor (resumed after usage-limit stop; two human decisions recorded)

## 1. Summary
I rewrote the DBLP path of `extract_sample.py` as a tag scanner. It finds records by tag, so several records on one line and all ten DTD record types (including `person` and `data`) work. Record-like text inside comments, CDATA or attribute values cannot create a record. Inputs the scanner can't handle safely make it exit 1 instead of guessing. I added 9 synthetic selftest cases. All 9 fail against the HEAD extractor and pass with the fix. On the untracked 1 MiB prefix the old extractor kept only 2928 records; the fixed one gives all 22223 complete records.

## 2. Artifacts changed
- modified `C:\Users\konum\Documents\scholarchain\datasets\scripts\lib\extract_sample.py`
  - `extract_dblp` replaced by a chunked lexical scanner; `SCRIPT_VERSION` "1" to "2"; `RECORD_TAGS` now has all 10 DTD children (adds `person`).
  - It exits 1 on any of these:
    - an unknown child of `<dblp>`
    - non-whitespace text or CDATA between records
    - `<` inside an attribute value
    - mismatched end tags
    - an internal-subset literal that contains markup (literal `<` or `&#60;`/`&#x3c;`)
    - a DOCTYPE after the root
  - Truncated gzip is read with `read1` so bytes before the truncation point are kept.
  - The jsonl path is unchanged.
- modified `C:\Users\konum\Documents\scholarchain\datasets\scripts\selftest.sh`: new section 3b with a `dblp_case` helper (checks the exact record count and exact key list) and heredoc fixtures. All fixtures are synthetic (`synthetic/...` keys, "Synthetic Author X", `example.invalid`). The 9 cases:
  - same-line records in the real `</incollection><incollection ...>` layout
  - three records on one line
  - `person` and `data` records
  - record-like text in a comment, in CDATA, and an attribute containing `>`
  - four fail-loudly cases: stray text, unknown element, an entity value with markup, `<` in an attribute
  - `--records 2` stopping partway through a shared line
- modified `C:\Users\konum\Documents\scholarchain\datasets\dataset-manifest.yaml` (dblp open_questions):
  - The DEFECT entry is now FIXED, with the evidence.
  - I removed the "does not recognize `<person>`" entry, since it is now resolved.
  - I added the reference/ subset question as a human decision, deferred to subset-rule definition.
  - On the larger-read question I recorded "Human decision 2026-10-02: no larger DBLP read for now; this question stays open."
- modified `C:\Users\konum\Documents\scholarchain\datasets\schemas\dblp-xml.md`: two tooling remarks now describe the fix (`person` is recognized; old 2928 vs fixed 22223 on S7). The schema version stays `dblp-xml-note-v3` because only tooling remarks changed, not the schema.
- No sample changed and SHA256SUMS is untouched (`git diff --quiet -- datasets/samples` gave exit 0).

## 3. Tests/commands run
- `bash datasets/scripts/selftest.sh`: exit 0, last line `selftest: 51 passed, 0 failed`. All 9 new 3b cases PASS. Run twice, the second time after the manifest edits, with the same result.
- `bash datasets/scripts/validate-datasets.sh`: exit 0, `RESULT: PASS (structure, prefixes, samples, checksums); placeholders remain, see markers above`, with `markers: UNVERIFIED=110 PENDING=20` and `samples checked: 7`.
- Fail-without-fix proof: I copied `datasets/` to the scratchpad, put `git show HEAD:datasets/scripts/lib/extract_sample.py` into the copy, and ran its selftest. Result: `selftest: 41 passed, 10 failed`.
  - The 9 new cases all FAIL, for example `FAIL make: dblp three records on one line (rc=0, want records=3)`.
  - The 10th failure, `validate-datasets.sh passes`, comes from the scratch copy being outside the repo, where manifest paths don't resolve.
- Count-only check on the untracked prefix, output to the scratchpad, sha256 trimmed from what was printed:
  - gzip prefix, `--records 30000`: `records=22223 truncated_input=true`
  - decompressed prefix, `--records 30000`: `records=22223 truncated_input=true`
  - gzip prefix, `--records 100`: `records=100 truncated_input=false`
  - Both full outputs are byte-identical (sha prefix ba64ad71eab7), with 22223 record start tags, 22223 record end tags and 22223 records anchored one per line. The 100-record output has 100/100/100.
  - The old extractor on the same gzip prefix gave `records=2928`, exactly the line-start count.
  - No real data went to any tracked path.
- `python -m py_compile .../extract_sample.py`: printed `COMPILED`.
- `shellcheck .../selftest.sh`: exit 127, `shellcheck: command not found`.

## 4. Gate status
- Manifest validation: PASS (exit 0, above).
- Script syntax: PASS. The selftest's `bash -n` checks pass for all 6 scripts, and the Python compiles. Shellcheck NOT RUN because it is not installed.
- No large default download: PASS. `fetch-sample.sh` is unchanged and the selftest bound checks pass. No fetch was made in this run.
- Sample checksums: PASS. No sample changed, and the validator's checksum check passes.
- License provenance: unchanged, PASS per the validator.
- Manifest review: pending.

## 5. BLOCKED-ON
none

## 6. Open issues
- **Leftover `__pycache__` directory.** My `py_compile` check created the untracked `datasets/scripts/lib/__pycache__/`. My `rm -rf` of it was denied by the permission system, and I did not work around that. The human should delete it, or approve adding `__pycache__/` to `datasets/.gitignore` (my file) in a follow-up. It must not be committed.
- **External DTD is not read.** The scanner trusts that `dblp.dtd` declares only character entities. That holds for the DTD read on 2026-10-02 and is recorded in the manifest.
- **Byte-based scanning.** It assumes an ASCII-compatible encoding (ISO-8859-1 or UTF-8, which DBLP uses). UTF-16 input is not supported.
- **Record type coverage is unverified on real data.** The S7 prefix still has no article, inproceedings, www, person or data records (human decision: no larger read for now). The `person` and `data` handling is proven only on synthetic fixtures.
- **reference/ records.** Whether they belong in `dblp-subset-v1` is a human decision, deferred to when the subset rule is defined. It is now in open_questions.
- The extractor's output format changed slightly: records are written as exact tag-to-tag slices, one per line. `make-sample.sh` users get `script_version: "2"` in the provenance sidecar.

## 7. Handoff to orchestrator
- Route to code-reviewer to review the extractor, the selftest and the manifest.
- Human: remove `datasets/scripts/lib/__pycache__/` before committing.
- Human: optionally install shellcheck so the script gate can run.
- No Scala sources were touched, so `sbt check` is not affected.

Required fields:
- FILES CREATED: none
- FILES MODIFIED: the four paths above
- ASSUMPTIONS: the DTD of 2023-05-10 is current
- RISKS: see Open issues
- MANUAL ACTION REQUIRED: delete `__pycache__`
- BLOCKED-ON OWNER: none
- BLOCKED-ON EVIDENCE: n/a
- NEXT GATE: code-reviewer, then the manifest review
````

Orchestrator note: the permission system denied dataset-engineer's `rm -rf` of `__pycache__`. The
orchestrator did not run the deletion itself. It passed the deletion to the human as a manual action.

---

## Part 5: hadoop-engineer (#1, #2, #3, #4, #10, #12, DBLP ORCID)

### Work order (verbatim)

````text
WORK ORDER: Phase 4, repair-05 (hadoop-engineer part). Fresh context.

## Context
- Phase 4 is defined in `docs/agent-runs/phase-04/prompt.md`. Your module is `modules/hadoop/**`; read its README.
- code-reviewer returned REQUEST_CHANGES. The human approved fixing the findings below.
- domain-engineer has already finished its part. core now **rejects unknown JSON keys on decode** for every record kind (`@allowUnknownKeys(false)`), so do not emit extra keys.
- Current state: `sbt check` exits 0 with core 229, hadoop 119, and crossModuleTests 186. The marker is fresh.
- Scope: `modules/hadoop/**` only. Never edit `tests/**`.

## Findings to fix (reviewer's evidence; verify each against the code)

**#1 MAJOR: blocking map output grows with the square of team size, with no bound or counter.**
- Location: `blocking/BlockingJob.scala` around lines 136-160 (`mentionMember`, `coauthorNames = sortedDistinct(w.authors.filter(_.position != m.position)...)`), 167-174 and 189-193.
- Each of n mention members carries the other n-1 names, and is emitted once per mention family. n=1000 gives about 30 MB from one record; n=5000 gives about 750 MB, plus mapper memory through `lazy val mentions`.
- Fix:
  - Bound the per-mention coauthor context with a configured cap. Reuse `pairs.max-team-size` or add a blocking setting; no hardcoded value. Document the choice.
  - Above the cap, omit `coauthorNames`, so the feature `coauthor.shared_names` is absent, which means "not comparable". Count it in a new detail counter.
  - Make sure the mapper does not materialise O(n²) data for oversize teams.
- Add a feature test that runs a 1000-author fixture through blocking and asserts the context is bounded and counted. It must fail without the fix.

**#2 minor: EntityReducer holds every value of a key in memory.**
- Location: `common/EntityReducer.scala:162-163` (`all = values.asScala...toVector`) and 222-238.
- Venue, institution and topic keys are naturally hot. For example, every `journals/corr/*` record emits the same venue key.
- Fix: for derived entities, stream the values, keeping a small sorted distinct set plus a count instead of materialising `all`.
- Required behaviour is unchanged: the conflict and flag semantics and byte-identical output, independent of value order.
- Work, profile and pair keys may stay as they are.
- Add a test with a large number of identical and conflicting values.

**#3 minor: the pipeline aborts when blocking writes no blocks.**
- Location: `HadoopPipeline.scala:74-84` sets `input.blocks` to "" when `blocking/blocks` is absent. `Settings.scala:37-40` treats "" as missing, so `MatchCandidateJob` throws and `team-pairs` never runs; every rerun then fails the same way.
- Fix: record match-candidates as a zero-result stage, with counters and a documented marker, and run team-pairs regardless.
- Add a test where every block is a singleton or oversize.

**#4 minor: reruns do not check that inputs match the run.** Human decision: inputs check plus documentation.
- On the first run, write a run-inputs record into the run directory with input URIs, snapshot labels and a digest of the settings.
- On any rerun into the same run directory, compare against it and fail with a clear error on mismatch, before skipping or running any job.
- Document in the README that the cross-source outputs (`blocks/`, `match-candidates/`, `identifier-groups/`, `oversize-*`) deliberately have no `snapshot=` segment, because the run ID together with the run-inputs record identifies the snapshots. State it as an explicit deviation from the work order's wording.
- Add tests for: the same inputs (skips), a changed snapshot (fails), and a changed input path (fails).
- The record must be deterministic and must not break repeat-run byte-identity into a new root. If it contains absolute paths, explain how you keep byte-identity across roots, for example by making paths relative to the input root as D12 does.

**#10 nit:** use the exact marker form "Human-approved decision (Phase 4, repair-0x)" at `TextNorm.scala:17,28,75`, `DblpRecordScanner.scala:40` and `PairExpansion.scala:89`, and anywhere else in hadoop that uses a different wording.

**#12 nit:** `TextNorm.scala:20` reads as if a mark on a digit might be kept. The code (around line 93) removes it. Reword the comment.

## Human-approved addition: DBLP ORCID
dataset-engineer verified from `https://dblp.org/xml/dblp.dtd` and its changelog that `<author>` and `<editor>` may carry an optional `orcid` attribute (CDATA). The value form, bare iD or URL, is still UNVERIFIED. Read `datasets/schemas/dblp-xml.md` (note v2).
- Parse `orcid` on `<author>` in `DblpRecordParser.scala` (around lines 69-79).
  - Accept both a bare `0000-0000-0000-000X` and `https://orcid.org/…` / `http://orcid.org/…`.
  - Normalize with core's ORCID normalization (`ResearcherId.normalizeOrcid` or the equivalent; read core).
  - Fill `AuthorMention.orcid`.
  - A malformed value is not silently dropped. Keep the mention, flag it with a reason code (for example MALFORMED_IDENTIFIER_DROPPED, which is already used for sources), and count it as a flag, not as a schema failure.
- Confirm that `homepages/` and `www` records can never produce a venue ID. Add a test if one is missing.
- dataset-engineer noted that the sample's `&oelig;` is not in the real DTD. Wherever your tests describe `oelig` as realistic, adjust only the comments and names.
- `<stream>` as the venue source is **deferred** to a later phase. Do not implement it.
- The mention-orcid blocking family and the `orcid.equal` feature will now fire for DBLP mentions. Report the sample-run impact.

## Constraints
- Every fix gets a hadoop test that fails without it.
- Keep these working: split-boundary guarantees, repeat-run byte-identity, reducer-count independence, `TestRegistrationSpec`, and no hardcoded thresholds.
- Format with `hadoop/scalafmtAll` only. No AWS, no EMR. Do not stage or commit.
- If you need a core change, return BLOCKED-ON domain-engineer with the exact spec.

## Finish
- Run `sbt check`. It must exit 0, and crossModuleTests must stay 186/186. If a `tests/**` test fails because of an intended behaviour change, report it with evidence and leave it; do not edit it.
- Report the actual output, the LOCAL-RUN-STATS line, counter changes, and one line per finding: fixed, test name, file:line.
- Use the structured final report format from docs/agents.md.
````

Resume message after the usage-limit stop (verbatim):

````text
Resume your Phase 4 repair-05 work order. You stopped on an API usage limit while editing the parser, and the limit has reset. Your edits in modules/hadoop may be partial. Re-read the files you touched before continuing. The work order, scope and rules are unchanged.

dataset-engineer has since read 1 MiB of real DBLP. Here is what affects you:
- All 2051 observed `orcid` values are bare iDs (`^[0-9]{4}-[0-9]{4}-[0-9]{4}-[0-9]{3}[0-9X]$`), and none are URLs. Still accept both forms, as ordered.
- The real file declares `encoding="ISO-8859-1"` and uses `<!DOCTYPE dblp SYSTEM "dblp.dtd">`.
- In 19296 of 22224 cases, a record start tag follows the previous record's close tag on the same line.

No action is needed beyond the work order. Finish with `sbt check` and the structured report.
````

### Owner's final report (verbatim)

````text
STATUS: COMPLETE
OWNER: hadoop-engineer
WORK ORDER: Phase 4 repair-05 (hadoop-engineer part)

## 1. Summary
All findings are fixed: #1, #2, #3, #4, #10 and #12, plus the approved DBLP `orcid` addition. Each fix has a hadoop test. The tests for #2, #3 and #4 fail without their fix. The new #1 and ORCID tests fail without the change but were not run against the old code (see "Tests fail without the fix" below). `sbt check` exits 0 with core 229, hadoop 135 and crossModuleTests 186/186, and the marker is fresh. The sample-run counters did not change.

After the coordinator's resume message I re-read every file I had touched, and all the earlier edits were intact. The real-DBLP facts from dataset-engineer needed no extra action: bare iDs are accepted, the URL forms are still accepted, and ISO-8859-1 and same-line record starts were already handled.

## 2. Artifacts changed (all within modules/hadoop/**)
**Modified:**
- `src/main/scala/scholarchain/hadoop/blocking/BlockingJob.scala`
- `src/main/scala/scholarchain/hadoop/matching/MatchFeatures.scala`
- `src/main/scala/scholarchain/hadoop/matching/MatchCandidateJob.scala`
- `src/main/scala/scholarchain/hadoop/HadoopPipeline.scala`
- `src/main/scala/scholarchain/hadoop/common/{EntityReducer,Counters,JobSupport,InputRoot,TextNorm,RejectRecord}.scala`
- `src/main/scala/scholarchain/hadoop/dblp/{DblpRecordParser,DblpNormalizer,DblpRecordScanner}.scala`
- `src/main/scala/scholarchain/hadoop/teams/PairExpansion.scala`
- `src/test/scala/scholarchain/hadoop/LocalPipelineSpec.scala`: the block-schema literal now uses `BlockingKeys.SchemaVersion`.
- `src/test/scala/scholarchain/hadoop/dblp/DblpParseSpec.scala`
- `src/test/scala/scholarchain/hadoop/common/TextNormSpec.scala` and `src/test/scala/scholarchain/hadoop/dblp/UnterminatedMarkupSpec.scala` (comment markers only)
- `README.md`

**Created:**
- `src/main/scala/scholarchain/hadoop/common/RunInputs.scala`
- `src/test/scala/scholarchain/hadoop/PipelineRerunSpec.scala`
- `src/test/scala/scholarchain/hadoop/blocking/CoauthorContextBoundSpec.scala`
- `src/test/scala/scholarchain/hadoop/common/DerivedEntityStreamingSpec.scala`

All paths are under `C:\Users\konum\Documents\scholarchain\modules\hadoop\`. Nothing outside the module was touched, and `tests/**` was not edited.

## 3. Tests/commands run
- `sbt -batch "hadoop/Test/compile"`: the first run failed because I used `given` as a variable name in `RunInputs.scala`. After renaming it, it ended with `[success]`.
- `sbt -batch "hadoop/scalafmtAll" "hadoop/test"`:
  - First run: one compile error (a missing Validators import in my new spec).
  - Second run: exit 1, with 134 passed and 1 failed. The failure was a test-setup error: `sampleConf` folds reducer counts into the run ID, so that rerun went to a new run directory. The test was fixed; production code was not changed.
- `sbt -batch "hadoop/scalafmtAll" check`: **exit 0**.
  - `Tests: succeeded 229, failed 0` (core)
  - `Tests: succeeded 135, failed 0` (hadoop)
  - `Tests: succeeded 186, failed 0` (crossModuleTests)
  - `markTestRun: all checks passed; wrote ...\.claude\.last-test-run`
- `bash .claude/hooks/verify-tests-ran.sh --check`: `FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.` (exit 0)
- Exact stats line: `LOCAL-RUN-STATS maxTeamSize=3 largestPairExpansion=3 largestBlock=11 (mention-surname-initial: 'tamarind|b') blocks=22 matchCandidates=251 features=coauthor.shared_names,dblp_key.equal,doi.equal,initials.compatible,name.normalized.equal,orcid.equal,source_author_id.equal,title.normalized.equal,venue.id.equal,work.same,year.delta`
- **Sample counters (unchanged from before):**
  - dblp-extract: INPUT 6, ACCEPTED 5, REJECTED 1, MENTIONS_WRITTEN 11
  - source-normalize: ACCEPTED 20, CONFLICT 1, FLAGGED 1
  - identifier-keys: IDENTIFIER_KEYS_EMITTED 30, IDENTIFIER_GROUPS_WRITTEN 6
  - blocking: BLOCK_KEYS_EMITTED 105, BLOCKS_WRITTEN 22, BLOCK_SINGLETONS 6, OVERSIZE_BLOCKS 0
  - match-candidates: 251 generated and written
  - team-pairs: EMITTED_PAIRS 22, TEAMS_WRITTEN 14
  - The new counters COAUTHOR_CONTEXT_OMITTED_* and EMPTY_INPUT_STAGES are not incremented on the sample.
- **ORCID impact on the sample:** none. `datasets/samples/dblp/sample.xml` has no `orcid` attributes; its only ORCID is a `<url>` in the `www` record. So `mention-orcid` stays at 5 keys and 6 candidates, all from source mentions. On real DBLP, where dataset-engineer saw 2051 bare iDs in 1 MiB, DBLP mentions will now enter `mention-orcid` blocks and `orcid.equal` will be present on those candidates.

**One line per finding:**
- **#1 fixed.**
  - Code: the coauthor context is bounded by `pairs.max-team-size` (reused, no new setting). Above it `coauthorNames` is null, the feature is absent, and the mapper builds O(n) members.
  - Locations: `blocking/BlockingJob.scala:154` (carriesCoauthorContext), `:238` (counters COAUTHOR_CONTEXT_OMITTED_WORKS and COAUTHOR_CONTEXT_OMITTED_MENTIONS), and `matching/MatchFeatures.scala` (feature present only when both contexts exist).
  - Block schema bumped to `hadoop-block-v3`.
  - Tests in `CoauthorContextBoundSpec.scala`: line 25 (5000 authors, linear bytes), 41, and 55 (a 1000-author MapReduce run asserts counters 1 and 1000, every block line under 4000 bytes, and no `coauthor.shared_names` on the resulting candidates).
- **#2 fixed.**
  - Code: derived-entity values are streamed through `DistinctCount`, which keeps a sorted distinct set and a count (`common/EntityReducer.scala:137`, `:184`). Work, profile and problem keys are unchanged.
  - Tests in `DerivedEntityStreamingSpec.scala`: line 27 (one million values in one pass, in either order), 43, and 64 (3000 works on one venue key: 1 venue, 2999 merged, 1 conflict flag, byte-identical in forward and reversed input order).
- **#3 fixed.**
  - Code: `MatchCandidateJob.recordNoBlocks` (`matching/MatchCandidateJob.scala:207`) writes `_NO_INPUT_BLOCKS.json` (`hadoop-empty-stage-v1`) and then `_SUCCESS`, with counters required=0 and EMPTY_INPUT_STAGES=1. `HadoopPipeline.scala:90` chooses this path only when blocking has `_SUCCESS` but no `blocks/`. If blocking has not completed, the stage fails with a clear message. team-pairs always runs.
  - Tests: `PipelineRerunSpec.scala:46` and `:76`.
- **#4 fixed.**
  - Code: `common/RunInputs.scala:136`, called at `HadoopPipeline.scala:57` before any job runs or is skipped. It writes `_RUN_INPUTS.json` (`hadoop-run-inputs-v1`) holding input paths relative to the input root (the D12 rule), the snapshot labels, and a digest of the settings that decide logical output. Reducer counts and the codec are excluded. Any difference fails with the differing fields named. A run directory that has job output but no record is also refused. The README documents the no-`snapshot=` deviation explicitly.
  - Tests: `PipelineRerunSpec.scala:91` (same inputs skip; the record is byte-identical across roots and has no absolute paths; a reducer change is accepted), `:137` (changed snapshot), `:145` (changed input path), `:154` (changed setting), `:162` (missing record).
- **#10 fixed:** `TextNorm.scala:17,29,76`, `DblpRecordScanner.scala:40`, `PairExpansion.scala:89`, `RejectRecord.scala:14`, the README, and two test comments. `grep "human decision"` over the module now returns 0 matches.
- **#12 fixed:** `TextNorm.scala:17-23` now says a mark whose base is not a letter, including a digit, is removed.
- **ORCID done:** `dblp/DblpRecordParser.scala:84`. Values are normalized by core `ResearcherId.normalizeOrcid` through WorkBuilder. An empty value is flagged at `DblpNormalizer.scala:150`. Tests: `DblpParseSpec.scala:161`, `:175`.
- **www/homepages venue ID:** `DblpNormalizer.scala:85` (isPersonRecord). Test: `DblpParseSpec.scala:205`.
- **oelig:** no hadoop test or comment calls it realistic, so nothing changed.
- **`<stream>`:** not implemented (deferred, as ordered).

**Tests fail without the fix:**
- #2, #3 and #4 rely on new code. The test for #3 calls the pipeline, which threw before the fix. The tests for #2 and #4 use `DistinctCount` and `_RUN_INPUTS.json`, which did not exist.
- #1 and ORCID: the tests rely on the new API, counters and attribute parsing, so they would fail without the change. I did not run them against the old code.

## 4. Gate status
- At least two real MapReduce jobs: PASS (six jobs; the sample report lists all six).
- Record-boundary handling: PASS (the split tests are unchanged and pass).
- Pair-generation fixtures for teams of 1, 2, 3, 4 and oversize 6: PASS.
- Visible counters and rejects: PASS (new detail counters added).
- Repeat-run equivalence: PASS (byte-identity into a new root, including `_RUN_INPUTS.json`; reruns skip; reducer-count independence holds in crossModuleTests).
- Provenance in samples: PASS.
- `sbt check`: PASS (exit 0).
- Test-engineer adversarial cases and code review: pending.

## 5. BLOCKED-ON
none

## 6. Open issues
- **Job graph, key-value contracts and partitions:** unchanged. match-candidates can now be a driver-recorded zero-result stage.
- **Format changes needing reviewer sign-off:**
  - `hadoop-block-v3` (internal intermediate).
  - Two new hadoop-owned files: `_RUN_INPUTS.json` and `_NO_INPUT_BLOCKS.json`.
  - `MatchFeatures.Version` stays `hadoop-mc-features-v1`. The rule "a feature is present only when both records carry its inputs" already covered absence, so I did not bump it. If the reviewer wants a version bump, every candidate ID changes.
- **Residual risk (#4):** the same relative input layout under a different input root is accepted, because absolute roots are not recorded in order to keep byte-identity. The check runs only through `HadoopPipeline.run`; calling job objects directly bypasses it.
- **Observed sizes on the sample:** maximum team size 3, largest pair expansion 3, largest blocking group 11 (`tamarind|b`), 22 blocks, 251 candidates.
- **Output paths:** see the README.
- **Declined requests:** none.

## 7. Handoff to orchestrator
Route to test-engineer for adversarial cases on these behaviours:
- giant-team blocking context
- hot venue keys
- no-block pipeline runs
- run-inputs mismatches
- DBLP `orcid` forms

Then route to code-reviewer.

Human decision needed: accept the `hadoop-mc-features-v1` choice (no version bump) and the run-inputs residual risk.
````

Orchestrator check after the report: marker FRESH, exit 0 (`commands.md`).

---

## Part 6: test-engineer (#7, #9, #11, and new adversarial coverage)

### Work order (verbatim)

````text
WORK ORDER: Phase 4, repair-05 (test-engineer part). Fresh context.

## Context
- Phase 4: `docs/agent-runs/phase-04/prompt.md`. Your tests live under `tests/**` (sbt project `crossModuleTests`, currently 186 tests).
- code-reviewer returned REQUEST_CHANGES. The human approved repairs. domain-engineer and hadoop-engineer have already done their parts.
- Current state, verified by the orchestrator: `sbt check` exits 0 (core 229, hadoop 135, crossModuleTests 186) and the marker is fresh.

What changed in repair-05:
- **core (#5):** every record class now rejects unknown JSON keys on decode (`@allowUnknownKeys(false)`), including nested records. Map keys stay data.
- **hadoop #1:** blocking's per-mention coauthor context is bounded by `pairs.max-team-size`. Above it, `coauthorNames` is omitted, the feature `coauthor.shared_names` is absent, and the new counters COAUTHOR_CONTEXT_OMITTED_WORKS and COAUTHOR_CONTEXT_OMITTED_MENTIONS count it. The block schema is now `hadoop-block-v3`.
- **hadoop #2:** derived-entity values (venue, institution, topic) are streamed through `DistinctCount` in `common/EntityReducer.scala`.
- **hadoop #3:** if blocking succeeded but wrote no `blocks/`, match-candidates writes `_NO_INPUT_BLOCKS.json` and `_SUCCESS` with EMPTY_INPUT_STAGES=1, and team-pairs still runs.
- **hadoop #4:** `_RUN_INPUTS.json` (`hadoop-run-inputs-v1`) records relative input paths, snapshot labels, and a settings digest that excludes reducer counts and the codec. A rerun with any mismatch fails before any job runs. A run directory that has output but no record is refused.
- **hadoop ORCID:** DBLP `<author orcid="...">` is parsed (`dblp/DblpRecordParser.scala:84`), accepting a bare iD or an orcid.org URL, and normalized by core. An empty or malformed value is flagged, not dropped. `www`/`homepages/` records never produce a venue ID.
- Read `modules/hadoop/README.md` for the details.

## Your reviewer findings to fix (your own tree)
- **#7:** `tests/integration/.../DeterminismSpec.scala:104-124` cannot catch reducers that depend on value order, because LocalJobRunner merges values deterministically. Add reducer-level tests that feed shuffled value iterables directly to the reducers: EntityReducer (work, profile and derived-entity paths), KeyedRecords, and any other reducer that picks a version or sample. Assert byte-identical output across many permutations.
- **#9:** add a test-registration guard for `tests/**`. The Scala 3 trap is `{` on the line after `test("...")`. Use hadoop's `modules/hadoop/src/test/scala/scholarchain/hadoop/TestRegistrationSpec.scala` and core's equivalent as models. Report declared vs registered counts per spec. Account for specs that register tests in loops.
- **#11:** the comment at `tests/adversarial/.../UnicodeNormalizationSpec.scala:60-61` says "й folds to и". That is wrong under the human decision: Cyrillic marks are kept. Correct it, and add the assertion `n("Дмитрий Иванов") == "дмитрий иванов"`.

## New adversarial coverage
1. **Real DBLP layout.** dataset-engineer observed in real DBLP that 19296 of 22224 record start tags follow the previous close tag on the same line (`</incollection><incollection mdate=... key=...>`). The file declares `encoding="ISO-8859-1"` and `<!DOCTYPE dblp SYSTEM "dblp.dtd">`. Every record carries `publtype="encyclopedia"`, and all 2051 orcid values are bare iDs, some ending in `X`. Build a **synthetic** fixture with that layout and no real names, and assert that every split point and the MapReduce job give the same records.
2. **ORCID forms:**
   - bare;
   - lowercase `x`;
   - `https://orcid.org/`, `http://orcid.org/`, and `orcid.org/` without a scheme;
   - surrounding whitespace;
   - a bad checksum;
   - wrong length;
   - empty;
   - on `<editor>`.
   Assert the exact flag reasons and counters, that the mention is never dropped, and that mention-orcid blocking and `orcid.equal` behave as expected.
3. **Coauthor-context bound:**
   - teams at `max-team-size`, and at max+1;
   - multiple giant teams in one split;
   - a giant team where the other side of a candidate has context.
   Assert counters, the absence of the feature, and bounded line sizes.
4. **Hot keys:** a large number of identical venue values mixed with conflicting display names, in many permutations and reducer counts. Assert the same conflict flags and merged counts.
5. **No-blocks run:** every block is a singleton or oversize. Also cover blocking failing midway, which must fail clearly and not be recorded as empty.
6. **Run-inputs:**
   - the same inputs given in a different order;
   - the same layout under another root (a documented residual: it is accepted);
   - a changed snapshot, input set, or setting (each fails);
   - only the reducer count changed (accepted);
   - a corrupted or truncated `_RUN_INPUTS.json`;
   - output present but the record missing.
7. **Strict decode across the boundary:** every hadoop output kind decodes under core's strict decoding. Assert explicitly that hadoop writes no extra keys.

## Rules
- Write only under `tests/**`. Never edit production code or `modules/*/src/test/**`. Never weaken or delete existing tests.
- Write outputs only under `tests/target/` or temp. No AWS, no EMR. Use synthetic fixtures only.
- Failures are findings: give the test name, the input, expected vs actual, and the owner. Do not fix them.

## Finish
Run `sbt check` and report its actual output.
- If it exits 0, return COMPLETE.
- Otherwise return FAILED or BLOCKED-ON <owner> with the evidence.

Do not stage or commit. Use the structured final report format from docs/agents.md, with exact counts.
````

### Owner's final report

Verbatim in `test-report.md` §4. STATUS COMPLETE: `sbt check` exit 0, with core 229,
crossModuleTests 245 and hadoop 135. It found no production defects. Orchestrator check afterwards:
marker FRESH, exit 0 (`commands.md`).

---

## Re-review (code-reviewer, fresh context)

### Work order (verbatim)

````text
WORK ORDER: Phase 4 re-review after repair-05. Code-reviewer, read-only. Return APPROVE or REQUEST_CHANGES.

## Context
In your previous review of the Phase 4 diff (against `dab8147`) you returned REQUEST_CHANGES with 1 major, 6 minor, and 5 nit findings. The human approved this disposition:
- **Fix:** #1, #2, #3, #4, #5.
- **Batch into the same round:** nits #7, #9, #10, #11, #12.
- **Log as known risks:** #6 (each split re-lexes the file from byte 0) and #8 (additive reject codes and the change to `inputFile`, without a version bump). Do not re-raise these unless something got worse.
- **#4 (human decision):** a run-inputs check plus documentation. Cross-source paths without `snapshot=` are documented as a deliberate deviation.

Current state, verified by the orchestrator:
- `sbt check` exits 0: core 229, hadoop 135, crossModuleTests 245.
- `.claude/.last-test-run` is FRESH.
- Nothing is staged.

## What to re-review

### 1. domain-engineer (`modules/core/**`)
- **#5:** every case class in `model/Records.scala` now carries `@upickle.implicits.allowUnknownKeys(false)`. This is uPickle 4.1.0's per-class strictness. It was chosen instead of your writeJs comparison so the `decode[A: Reader]` signature stays unchanged.
  - Tests: `src/test/.../RecordStrictnessSpec.scala` (34 tests, including injecting a key into every JSON object of 25 example records and a source scan for the annotation).
  - Frozen negatives: `src/test/resources/wire/negative/*.json`.
  - `WireCodec.scala` gained documentation only.
  - No schema version bump. The reason given: valid JSON is byte-identical, and the documented contract was already "exactly the record's fields".
  - Verify that the annotation really applies to nested records, that Option(None) still decodes, and that Map keys remain data.
- **#9:** `src/test/.../TestRegistrationSpec.scala` and `CoreSources.scala`.
- **#10:** the `sameSourceAuthor` marker in `Records.scala`, plus the marker audit.

### 2. hadoop-engineer (`modules/hadoop/**`)
Read `README.md`.
- **#1:**
  - `blocking/BlockingJob.scala` (around :154, carriesCoauthorContext; around :238, counters COAUTHOR_CONTEXT_OMITTED_WORKS/_MENTIONS). The context is bounded by the reused `pairs.max-team-size`, and the mapper is O(n) above the cap.
  - `matching/MatchFeatures.scala`: a feature is present only when both sides have context. The version stays `hadoop-mc-features-v1`. The human was told this would be the default unless they objected, and they did not object. Assess whether that choice is sound.
  - Block schema `hadoop-block-v3`.
  - Tests: `src/test/.../blocking/CoauthorContextBoundSpec.scala`.
- **#2:** `common/EntityReducer.scala` (DistinctCount, around :137 and :184). Test: `DerivedEntityStreamingSpec.scala`.
- **#3:** `matching/MatchCandidateJob.scala` (`recordNoBlocks`, around :207), `HadoopPipeline.scala` (around :90), and `_NO_INPUT_BLOCKS.json` (`hadoop-empty-stage-v1`). Test: `PipelineRerunSpec.scala`.
- **#4:**
  - `common/RunInputs.scala` (around :136), called at `HadoopPipeline.scala` around :57.
  - `_RUN_INPUTS.json` (`hadoop-run-inputs-v1`) records relative input paths, snapshots, and a settings digest. It excludes reducer counts and the codec.
  - Residual risks the human accepted by default:
    - the same relative layout under another root is accepted;
    - the check runs only through `HadoopPipeline.run`.
  - test-engineer noted that `_RUN_INPUTS.json` is decoded leniently, so unknown keys are accepted. Assess this.
- **#10 and #12:** markers and the TextNorm doc comment.
- **Human-approved addition, DBLP ORCID:**
  - `dblp/DblpRecordParser.scala` (around :84) and `DblpNormalizer.scala` (around :150), with person and homepages records excluded from venue IDs (around :85).
  - test-engineer observed two behaviours:
    - `orcid.org/<iD>` without a scheme is flagged as malformed;
    - `HTTPS://ORCID.ORG/` is accepted, because core's prefix match ignores case.
  - Assess both for consistency.
  - `<stream>` was deliberately deferred.

### 3. test-engineer (`tests/**`)
- **#7:** `tests/integration/.../support/TaskHarness.scala` and `ReducerValueOrderSpec.scala`. Do these permuted-value reducer tests really exercise value-order dependence, and is the harness faithful to Hadoop's single-pass, reused-`Text` iterable?
- **#9:** `tests/contracts/.../TestRegistrationSpec.scala`.
- **#11:** `UnicodeNormalizationSpec.scala`.
- **New specs:** DblpRealLayoutSpec, DblpOrcidFormsSpec, CoauthorContextBoundAdversarialSpec, HotVenueKeySpec, NoBlocksRunSpec, RunInputsAdversarialSpec, and HadoopOutputStrictDecodeSpec. Check for tests that would pass while behaviour is broken.

### 4. dataset-engineer (`datasets/**`), new in this phase and not yet reviewed
- `datasets/dataset-manifest.yaml` (DBLP entry) and `datasets/schemas/dblp-xml.md` (now note v3). These hold the findings from official dblp sources:
  - `orcid` on author and editor;
  - the key prefix as a venue is a "typical" convention, not a guarantee;
  - `<stream>` since 2023;
  - CC0 1.0 from the DTD header.
- They also hold aggregate counts from one human-approved 1 MiB read of real DBLP (untracked in `datasets/.work/`).
- Verify:
  - no real names or ORCID iDs appear in any tracked file;
  - every claim cites a source or is marked UNVERIFIED;
  - no license, identifier, or source is invented.
- `datasets/scripts/lib/extract_sample.py` was rewritten as a tag scanner (SCRIPT_VERSION 2), and `datasets/scripts/selftest.sh` gained section 3b with 9 synthetic cases.
- Human decisions recorded:
  - no larger DBLP read for now;
  - whether `reference/` records belong in the subset is deferred to the subset-rule definition.
- An untracked `datasets/scripts/lib/__pycache__/` exists. The human will remove it, so ignore it.

## Report
- For each original finding, give a verdict: resolved, partially resolved, or not resolved.
- List any new findings. Verify each against the actual file and line, and give severity (blocker, major, minor, nit), owner, and evidence.
- Return a clear APPROVE or REQUEST_CHANGES.
````

### Reviewer's final report (verbatim)

````text
## 1. Summary

**Verdict: APPROVE.** All of #1, #2, #3, #4 and #5 are resolved, and so are nits #7, #9, #10, #11 and #12. The dataset-engineer work, reviewed here for the first time, cites a source for every claim and invents nothing. I found 1 new minor and 4 new nits, none critical or major.

Scope re-reviewed after repair-05:
- **domain-engineer:** `modules/core/**` (`Records.scala`, `WireCodec.scala`, `RecordStrictnessSpec`, `TestRegistrationSpec`, `CoreSources`).
- **hadoop-engineer:** `modules/hadoop/**` (`BlockingJob`, `MatchFeatures`, `EntityReducer`, `MatchCandidateJob`, `HadoopPipeline`, `RunInputs`, `Settings`, `DblpRecordParser`, `DblpNormalizer`, `TextNorm`, `README.md`, and the module's repair specs).
- **test-engineer:** `tests/**` (`TaskHarness`, `ReducerValueOrderSpec`, `TestRegistrationSpec`, and the 7 new specs).
- **dataset-engineer:** `datasets/dataset-manifest.yaml` (DBLP entry), `datasets/schemas/dblp-xml.md` v3, `datasets/scripts/lib/extract_sample.py` v2, and `datasets/scripts/selftest.sh` section 3b.

The previous review report is not on disk (`docs/agent-runs/phase-04/` holds only `prompt.md`). So I judged each original finding by the description of it in the work order.

## 2. Artifacts changed
None (read-only reviewer).

## 3. Tests/commands run
None (no Bash). I relied on the orchestrator's statement:
- `sbt check` exit 0 (core 229, hadoop 135, crossModuleTests 245);
- the marker is FRESH;
- nothing is staged.

The selftest result for section 3b (51 passed, 0 failed) is quoted from the manifest's `open_questions`. I did not see that output myself.

## 4. Gate status
**APPROVE.** 0 critical, 0 major, 1 minor, 4 nit.

## 5. BLOCKED-ON
None.

## 6. Open issues

### Verdicts on the original findings

| # | Verdict | Evidence |
|---|---|---|
| 1 (major) | **Resolved** | See below. |
| 2 | **Resolved** | See below. |
| 3 | **Resolved** | See below. |
| 4 | **Resolved** (with the residuals the human accepted) | See below. |
| 5 | **Resolved** | See below. |
| 6 | Logged as a known risk; not re-raised | Not reworked; not made worse. |
| 7 | **Resolved** | See below. |
| 8 | Logged as a known risk; not re-raised | The new reject paths only add records, so it is not worse. |
| 9 | **Resolved** | See below. |
| 10 | **Resolved** | The `sameSourceAuthor` documentation at `Records.scala:248-256` is consistent with README :246-249. |
| 11 | **Resolved** | The `UnicodeNormalizationSpec` comments now name the human decisions correctly (D13 at :57, repair-02 at :61). |
| 12 | **Resolved** | The `TextNorm.scala:9-40` doc comment matches the implementation and README :199-211. |

**#1 (coauthor context).**
- The bound is applied at `BlockingJob.scala:154-155` and :204-206.
- Above the bound, a mention member carries `coauthorNames = None` (:180-182), so a big team's map output is linear.
- The counters are at :234-239 and count only when a mention family runs.
- The block schema was bumped to `hadoop-block-v3` (:102).
- `MatchFeatures.scala:74-75` emits the feature only when both sides have context.
- The tests are not vacuous:
  - `CoauthorContextBoundSpec` checks a 5000-author byte bound, the boundary at exactly the cap, and the counters and feature absence in a real MapReduce run.
  - The adversarial spec checks sizes 5, 6, 40 and 41 against max 4, plus the no-mention-family case.

**Keeping `hadoop-mc-features-v1`.** Sound in principle: no v1 output has been accepted or published, because `modules/hadoop/` is still untracked. One residual issue is new minor N1 below.

**#2 (hot derived-entity keys).**
- `EntityReducer.scala:183-184` streams derived-entity values through `DistinctCount` (:137-145), which holds only the distinct values in a TreeSet plus a count.
- The Venue provenance is keyed by stream key and name hash (`DblpNormalizer.scala:166`), so the number of distinct values is the number of name variants, not the number of works.
- `HotVenueKeySpec` and `DerivedEntityStreamingSpec` check order and reducer-count independence. There is a test-strength gap, logged as nit N2.

**#3 (no input blocks).**
- `HadoopPipeline.scala:90-111` treats blocking `_SUCCESS` with no `blocks/` as a zero-result stage. Without `_SUCCESS`, it fails.
- `MatchCandidateJob.scala:207-236` writes the marker first and `_SUCCESS` second, so a crash between them leaves partial output that the guard refuses.
- `NoBlocksRunSpec` checks: the exact counters, the exact marker keys, that team-pairs still runs, that a rerun is skipped, byte identity across output roots, and that a failed or missing blocking run never records the stage as empty.

**#4 (run inputs).**
- `RunInputs.checkOrWrite` runs before any skip or start (`HadoopPipeline.scala:57`).
- `DigestedSettings` (`RunInputs.scala:66-75`) covers every non-execution key in `SettingKeys` (`Settings.scala:14-30`). The excluded keys (run ID, output root, reducers, codec) are execution parameters.
- `fs.create(file, false)` makes two concurrent first writers fail closed.
- A run directory that holds job output but no record is refused.
- `HadoopPipelineTool` is the only `main`, so the scope limit stated in the README holds.
- The deviation (cross-source paths without `snapshot=`) is stated explicitly in README :105-112.

**Lenient decoding of `_RUN_INPUTS.json`.**
- An extra key is ignored, but every compared field must still be present: a missing key fails, which the `settingsDigestX` case tests at `RunInputsAdversarialSpec.scala:179`.
- All fields, including `recordSchemaVersion`, must still match. So a lenient decode cannot let different inputs through.
- Logged as nit N3 for consistency only.

**#5 (strict decoding).**
- All 27 case classes in `Records.scala` carry `@allowUnknownKeys(false)`. Every `derives ReadWriter` in core main is in that file; the enums use a custom `WireEnum` reader.
- Nested records:
  - `RecordStrictnessSpec.injectEverywhere` puts a key into every JSON object of 25 examples.
  - The coverage test checks that `provenance`, `authors`, `window`, `limits`, `inputs`, `graphEvidence` and `claims` are reached.
  - The frozen negatives cover a nested AuthorMention, Provenance and YearWindow.
- `None` encoded as `null` still decodes (:180-184).
- Map keys stay data (:166-178), including a Map key equal to a field name.
- `HadoopOutputStrictDecodeSpec` checks that every core-kind output line from hadoop decodes strictly and equals core's own encoding.
- No version bump is justified: valid JSON is unchanged, and only the reader got stricter.

**#7 (reducer value order).**
- `TaskHarness.reduce` hands out one reused `Text` and the same single-pass iterator from every `getValues` call (:211-235). That matches Hadoop's `ReduceContextImpl`.
- The harness is self-checked:
  - the test at :319-336 confirms a reducer that retains values sees only the last one;
  - the test at :338-354 confirms an order-dependent reducer is detected.
- So the permutation results for EntityReducer, TeamPair, IdentifierKeys, Blocking and MatchCandidate reducers are meaningful.
- Each fixture is also checked to have a key with two or more distinct values, and the expected counters are asserted.

**#9 (test registration).**
- Core's `TestRegistrationSpec` checks detached bodies, missing literal names, and exact counts for suites without loops.
- The `tests/contracts` version adds `ignore(` and checks of interpolated-name prefixes. Its self-test exercises each check.

**DBLP ORCID (human-approved addition).**
- The `orcid` attributes stay aligned with author positions (`DblpRecordParser.scala:83-84`, :29).
- Empty or blank values are flagged once (`DblpNormalizer.scala:148-152`, plus the `WorkBuilder` filter).
- Person records never get a venue (:85-86, :153-155).
- Both behaviours test-engineer observed are consistent and acceptable:
  - Accepting `HTTPS://ORCID.ORG/` follows RFC 3986, where scheme and host are case-insensitive. It also uses the same core function as the other sources.
  - Flagging scheme-less `orcid.org/<iD>` is conservative. The mention is kept and the dropped iD is visible as a flag.
- S7 found only bare iDs (2051 of 2051), so neither case is expected in current data.
- `<stream>` deferral is documented in `DblpNormalizer.scala:31-32` and README :255.

**dataset-engineer.**
- No real names or ORCID iDs appear in tracked files:
  - the samples use synthetic `0000-0000-0000-00xx` iDs;
  - `0000-0002-1825-0097` appears only as ORCID's documented example;
  - "Chen Li 0002" is a quote from Ley 2009;
  - `datasets/.gitignore` excludes `.work/`.
- Every claim cites S1 to S7 or is marked UNVERIFIED. The unread FAQ (S5) is stated as not read.
- The CC0 license is quoted from the DTD header with its sha256, and a second confirmation is listed as pending.
- I found no invented license, identifier or source.
- `extract_sample.py` v2 is a sound fail-closed tag scanner. Section 3b covers the same-line and three-per-line layouts, `person` and `data` records, record-like text in a comment, CDATA or attribute, and four fail-loudly cases. One documentation nit is N4.

### New findings

**N1 (minor). Candidate content now depends on a setting that its ID and version do not record.**
- **Where:** `modules/hadoop/src/main/scala/scholarchain/hadoop/matching/MatchFeatures.scala:53` and :74-75, with `BlockingJob.scala:154-155` and :338.
- **Failure:** whether `coauthor.shared_names` is present now depends on `pairs.max-team-size`. That setting is not part of `featureVersion`, `candidateId` (`MatchCandidateId.of(..., Version)`, :124) or `provenance.policyVersion` (`TextNorm.Version`, :142).
  - Scenario: two runs over the same inputs with max-team-size 50 and 5000 emit MatchCandidates with the same `candidateId` and the same `featureVersion` but different feature maps.
- **Impact:** a consumer that keys on `candidateId` cannot tell the two apart without `runId` or `contentHash`. That breaks the core contract (`Records.scala:288-290`) that the feature set is defined by the producer under `featureVersion`. Data integrity is not at risk: within a run the setting is fixed and digested in `_RUN_INPUTS.json`, and `contentHash` differs.
- **Fix:** do one of these:
  - record the context bound in the candidate's provenance (for example in `policyVersion`); or
  - state in `MatchFeatures` and README that, under `hadoop-mc-features-v1`, presence of `coauthor.shared_names` is a function of `pairs.max-team-size`, and that cross-run consumers must use `runId` or `contentHash` together with `candidateId`.
- **Owner:** hadoop-engineer. If an ID-formula change is chosen, also domain-engineer.

**N2 (nit). No test fails if EntityReducer stops streaming derived entities.**
- **Where:** `modules/hadoop/src/test/scala/scholarchain/hadoop/common/DerivedEntityStreamingSpec.scala:64-87` and `tests/adversarial/.../HotVenueKeySpec.scala`.
- **Failure:** the single-pass `OnePass` guard applies only to the `DistinctCount` unit test. If `EntityReducer.scala:184` reverted to `values.asScala.map(_.toString).toVector`, every test would still pass.
- **Impact:** the #2 memory fix has no regression test that fails when the fix is removed.
- **Fix:** add a reducer-level test that counts how many values are retained, or a source or structural check that the derived-entity path goes through `DistinctCount`.
- **Owner:** hadoop-engineer for the module test. test-engineer may add a cross-module variant.

**N3 (nit). `_RUN_INPUTS.json` is decoded leniently.**
- **Where:** `modules/hadoop/src/main/scala/scholarchain/hadoop/common/RunInputs.scala:38-45` and :146.
- **Failure:** a record with an extra key (`{"...","note":"x"}`) is accepted.
- **Impact:** none on safety, because every compared field must still match. It is only inconsistent with core's new strictness.
- **Fix:** annotate `RunInputsRecord`, `RunInputPaths` and `RunSnapshot` with `@upickle.implicits.allowUnknownKeys(false)`, and add an extra-key case to the corrupt-record test.
- **Owner:** hadoop-engineer.

**N4 (nit). The extractor's documentation claims a check that the code does not make.**
- **Where:** `datasets/scripts/lib/extract_sample.py:16`, compared with :263 and :330-331.
- **Failure:** the docstring says content "after the root that is not a comment or PI" is a hard error. But the scan loop stops as soon as `</dblp>` sets `root_closed`, so trailing junk such as `</dblp><article key="x"/>` is never checked.
- **Impact:** documentation only. A sample extractor that ignores anything after the root loses no record.
- **Fix:** either reword the docstring to say "before the root", or scan the rest of the input for non-whitespace, non-comment and non-PI content after the root closes.
- **Owner:** dataset-engineer.

**N5 (nit). Accepted URL-form ORCIDs are not counted.**
- **Where:** `modules/hadoop/src/main/scala/scholarchain/hadoop/common/WorkBuilder.scala:109-113`.
- **Failure:** URL forms are accepted with no counter. The dataset note (`dblp-xml.md:157-160`) recommends making unexpected forms visible as a count.
- **Impact:** if the URL form ever appears in the full dump, it goes unseen. Accepting it is a human decision, so this is about observability only.
- **Fix:** optionally add a detail counter for ORCID values that were normalized from a non-bare form.
- **Owner:** hadoop-engineer.

### Unverified questions
- The selftest result (51 passed, 0 failed) and the S7 extractor counts (2928 records before the fix, 22223 after) are quoted from the manifest. I did not see that output.
- I could not see the exact text of the original findings #7, #9, #11 and #12, so my verdicts on them rest on the work order's description.

## 7. Handoff to orchestrator
- **hadoop-engineer:** N1 (minor; domain-engineer only if the candidate-ID formula changes), N2, N3, N5 (nits). None blocks.
- **dataset-engineer:** N4 (nit).
- **domain-engineer, test-engineer:** no new findings.
- Known risks #6 and #8 are unchanged and stay logged.
````

Orchestrator note: the reviewer could not see the first review on disk because evidence had not
been assembled yet. It is now in `review-report.md`. The orchestrator's own runs of the selftest
(51 passed, 0 failed) are in `commands.md`.

Human decision on the new findings: **resolve N1 by documentation, with no ID or version change**
(`repair-06.md`). Log N2, N3, N4 and N5 as known risks.

## Outcome

Resolved. code-reviewer returned **APPROVE**. N1 was closed by documentation in repair-06. N2-N5,
#6 and #8 are carried forward as known risks.
