# Phase 4 repair-03: D10-D13 (hadoop-engineer), final-sigma literals (test-engineer)

Assembled by the orchestrator per `docs/agent-runs/README.md`, "Repair records".

## Trigger

test-engineer round 2 (`test-report.md` §2) returned `STATUS: BLOCKED-ON hadoop-engineer`. Its
`sbt check` exited 1: crossModuleTests 138/146, with 8 failures. They trace to these defects:

> D10 entity declarations found by text search, not by the lexer (`dblp/DblpEntities.scala`); D11 an unterminated top-level comment silently drops records (`dblp/DblpRecordScanner.scala`); D12 identical rejects deduplicated after they are counted, `inputFile` holds only the base name (`common/EntityReducer.scala`); D13 Greek final sigma depends on spacing (`common/TextNorm.scala`).

Human decisions (from the human's answers to the orchestrator):
- **D11:** reject and count. The unterminated construct and everything it swallowed go to
  `rejects/` with a reason code, and the rest of the file is processed.
- **D13:** fold ς to σ and keep the version `hadoop-normalize-v2`, because v2 has not been published.

## Blocked agent and owning agents

Blocked: test-engineer. Owner: hadoop-engineer (D10-D13). The D13 decision then turned out to conflict
with test-engineer's expected literals. After a second human decision, those literals went to
test-engineer (Part 2).

---

## Part 1: hadoop-engineer (D10-D13)

### Work order (verbatim)

````text
WORK ORDER: Phase 4, repair-03 (hadoop-engineer). Fresh context.

## Context
- Phase 4: `docs/agent-runs/phase-04/prompt.md`. Your module is `modules/hadoop/**`; read its README.
- After repair-02 (byte-level DBLP lexer, strict encodings, `hadoop-normalize-v2` with Latin and Greek folding), test-engineer added 59 adversarial tests under `tests/**`.
- `sbt check` now exits 1:
  - core 192/192 and hadoop 100/100 pass.
  - crossModuleTests 138/146 pass, with 8 failures from 4 defects in `modules/hadoop/src/main/**`.
- You may read `tests/**` to understand each test. **Never edit `tests/**`.** If you think a test is wrong, report it with evidence and leave it failing.

## Defects
Production paths are under `modules/hadoop/src/main/scala/scholarchain/hadoop/`.

**D10. Entity declarations are found by text search, not by the lexer** (`dblp/DblpEntities.scala`).
- `internalSubset` finds the first `<!DOCTYPE`, `[` and `]>` with `indexOf`, and `parseDeclarations` runs a regex over raw text.
- Comments, quoted literals and parameter-entity literals are ignored, unlike in `DblpRecordScanner`.
- Effects:
  - a DOCTYPE inside a leading comment supplies the entities, so `<!-- <!DOCTYPE dblp [ <!ENTITY uuml "EVIL"> ]> -->` accepts "JEVILrgen MEVILller";
  - a commented-out declaration, or one inside a PE literal, overrides the real one;
  - `]>` inside a quoted entity value cuts the subset short, and a valid record is rejected as MALFORMED_SYNTAX.
- Fix: find the prolog's real DOCTYPE and parse the internal subset with a lexer that honours comments, PIs, quoted literals and PE literals.
  - Only real top-level declarations count.
  - The first real declaration wins, as in XML.
  - The decision must stay the same for every split.
- Failing tests (all in `tests/adversarial/.../DblpEntitiesAdversarialSpec.scala`):
  - "a general-entity declaration inside a parameter entity's literal is not a declaration" (:80)
  - "a commented-out entity declaration does not override the real one" (:85)
  - "a DOCTYPE inside a leading comment does not supply the file's entities" (:125)
  - "']>' inside a quoted entity value does not end the internal subset" (:132)
  - "a commented-out declaration in the internal subset does not override the real entity" (:141)

**D11. An unterminated top-level comment, CDATA section or PI silently drops records** (`dblp/DblpRecordScanner.scala` findStart/skipComment, and the equivalents).
- An unterminated `<!--` swallows the rest of the file. The job succeeds with no reject.
- **Human decision: reject and count.**
  - The unterminated construct, including everything after it that it swallowed, goes to `rejects/` with a new reason code (for example UNTERMINATED_MARKUP, added to hadoop-reject-v1), and the counters reflect it.
  - The rest of the file is processed normally.
  - The result must be identical at every split point. Exactly one split owns the reject.
  - Apply the same rule to unterminated CDATA and PI.
- Failing test: `tests/adversarial/.../DblpLexerSplitSpec.scala:256`, "records swallowed by an unterminated top-level comment are not dropped without a trace". Read its exact assertion on what counts as "visible".

**D12. Identical rejects are deduplicated after they are counted** (`common/EntityReducer.scala`: `Emit.problem` and the `ProblemWriter`).
- Category counters count at map time, then the reducer's `distinct.foreach(ProblemWriter.write)` merges rejects with identical keys.
- `inputFile` records only the base name. So `in/2024-01/dblp.xml` and `in/2024-02/dblp.xml` with the same content give 2 schema failures but only 1 reject line.
- Fix: rejects must identify their input uniquely and deterministically. For example, use the path relative to the job's input root, not the base name and not an absolute machine path, so repeat runs into new roots stay byte-identical. Counters must reconcile with reject lines.
- Check the same issue in every job that writes rejects or flags.
- Failing test: `tests/integration/.../CounterReconciliationSpec.scala:188`, "two input files with the same base name in different directories: no reject disappears".

**D13. Greek final sigma depends on spacing** (`common/TextNorm.scala`).
- Java `toLowerCase` applies Final_Sigma by word boundary: `n("Γ.Σ. Παπαδόπουλος")` gives `"γ ς παπαδοπουλος"`, but `n("Γ. Σ. Παπαδόπουλος")` gives `"γ σ παπαδοπουλος"`.
- **Human decision: fold ς to σ in the letter-fold step, and keep the version `hadoop-normalize-v2`.** v2 is still unpublished.
- Update the TextNorm doc comment and the README to say this.
- Failing test: `tests/adversarial/.../TextNormV2AdversarialSpec.scala:45`, "final sigma: Greek initials normalize the same with or without a space after the dot".

## Constraints
- Every fix needs a hadoop unit or feature test in `modules/hadoop/src/test/**` that fails without the fix.
- Keep these working:
  - existing split-boundary guarantees;
  - repeat-run byte-identity;
  - output identical across reducer counts;
  - no hardcoded thresholds.
- Scope is `modules/hadoop/**` only. Format with `hadoop/scalafmtAll` only. No AWS or EMR. Do not stage or commit.
- If you need a core change, return BLOCKED-ON domain-engineer with the exact spec.

## Finish
- Run `sbt check`. It must exit 0 with crossModuleTests at 146/146. Report its actual output.
- Report the LOCAL-RUN-STATS line and any pipeline counter changes, plus one line per defect: fixed, test name, file:line.
- Use the structured final report format from docs/agents.md.
````

### Owner's final report (verbatim)

````text
STATUS: BLOCKED-ON

OWNER: hadoop-engineer
WORK ORDER: Phase 4, repair-03 (D10–D13)

## 1. Summary
D10, D11 and D12 are fixed and tested. D13 is implemented as the human decided (fold ς to σ), but that decision contradicts the test-engineer tests: they expect a word-final `ς` in their output strings. `sbt check` therefore exits 1, with crossModuleTests at 141/146. All 5 failures are those `ς` literals, and one of them is the D13 target test itself (:46). A human has to resolve it before this can be COMPLETE.

## 2. Artifacts changed (all under `modules/hadoop/**`)

**Modified, main code** (`modules/hadoop/src/main/scala/scholarchain/hadoop/`):
- `dblp/DblpEntities.scala`: rewritten around a real prolog lexer and DTD lexer.
- `dblp/DblpRecordScanner.scala`
- `dblp/DblpXmlInputFormat.scala`
- `dblp/DblpExtractJob.scala`
- `common/RejectRecord.scala`: new reason `UNTERMINATED_MARKUP`; the `inputFile` doc is updated.
- `common/EntityReducer.scala`: `ProblemWriter.writeAll`.
- `common/JobSupport.scala`: `addInputs`.
- `common/TextNorm.scala`
- `sources/SourceNormalizeJob.scala`, `teams/TeamPairJob.scala`, `matching/MatchCandidateJob.scala`, `blocking/BlockingJob.scala`, `ids/IdentifierKeysJob.scala`

**Created, main code:** `common/InputRoot.scala`

**Modified, tests:** `LocalPipelineSpec.scala` (the match-candidates reject locator is now `blocks/part-r-00000`) and `common/TextNormSpec.scala` (σ in the expected strings, plus a new D13 test).

**Created, tests:** `dblp/DblpEntitiesLexerSpec.scala`, `dblp/UnterminatedMarkupSpec.scala`, `common/InputRootSpec.scala`

**Modified:** `modules/hadoop/README.md`

`tests/**` was not touched.

## 3. Defects

- **D10: fixed.**
  - `DblpEntities.scala:114` `lexDtd` and `:199` `doctype` skip comments, PIs, quoted literals and PE literals. Only the first real DOCTYPE before the root element counts.
  - The first real declaration of a name wins, even when it is unsafe or external (`:140`). Single-quoted values are read too.
  - Prologue bound: if the head ends inside the prologue and the file goes on, the result is `Left` and the job fails. If the file itself ends there, the result is `Right("")`.
  - Tests in `DblpEntitiesLexerSpec.scala`: :29, :37, :44, :52, :62, and an MR test at :77 that checks 13-byte splits.
  - All 5 adversarial D10 tests now pass.
- **D11: fixed.**
  - When input ends inside top-level markup, the scanner reports it through `unterminatedMarkup` (`DblpRecordScanner.scala:88`, `:381`). It is owned by the split that contains its `<`.
  - `DblpRecordReader` emits it after the split's last record (`DblpXmlInputFormat.scala:89`). The mapper rejects it as `UNTERMINATED_MARKUP` (`DblpExtractJob.scala:138`), counted in INPUT, REJECTED and SCHEMA_FAILURE. `raw` is the construct plus what it swallowed, capped at max-record-bytes.
  - I kept it out of `next()` because the adversarial tests `DblpLexerSplitSpec:148-157` require `next()` to return records only.
  - Comment, CDATA and PI are all covered. Tests in `UnterminatedMarkupSpec.scala`: :49 (every split point), :71, and :79 (MR, whole file vs 7-byte splits, identical rejects).
  - `DblpLexerSplitSpec:256` passes.
- **D12: fixed.**
  - `inputFile` is now the path relative to the job's input root (`InputRoot.scala:75`): the deepest directory that contains every configured input. The driver sets it in all 6 jobs. With inputs on different file systems the locator falls back to the full URI.
  - All 5 reducers write every reject and flag line, sorted and no longer merged (`EntityReducer.scala:79`).
  - Tests in `InputRootSpec.scala`: :20 (unit), :70 (two `dblp.xml` files; also byte-identical rejects when rerun in a new root), :86 (the same file read twice gives 2 lines).
  - `CounterReconciliationSpec:188` passes.
- **D13: implemented as decided, but blocked.** `TextNorm.scala:54` adds `'ς' -> "σ"`. The doc comment and README are updated, and the version stays `hadoop-normalize-v2`. My test is `TextNormSpec.scala:145`.

## 4. Tests/commands run
- `sbt -batch "hadoop/scalafmtAll"`: exit 0.
- `sbt -batch "hadoop/testOnly scholarchain.hadoop.common.InputRootSpec"`: 3/3 passed.
- `sbt -batch check`: **exit 1**.
  - core: `Tests: succeeded 192, failed 0`
  - crossModuleTests: `Tests: succeeded 141, failed 5`
  - hadoop: `Tests: succeeded 112, failed 0`
- The 5 failures, each only the literal final `ς`:
  - `UnicodeNormalizationSpec.scala:57`: "γιωργο[σ παπαδοπουλοσ]" did not equal "γιωργο[ς παπαδοπουλος]"
  - `TextNormV2AdversarialSpec.scala:21`: "αριστοτελη[σ]" did not equal "αριστοτελη[ς]"
  - `TextNormV2AdversarialSpec.scala:36`: "παπαδοπουλο[σ]" did not equal "παπαδοπουλο[ς]"
  - `TextNormV2AdversarialSpec.scala:46`: "γ σ παπαδοπουλο[σ]" did not equal "γ σ παπαδοπουλο[ς]". This is the D13 target; its spacing assertion at :45 now passes.
  - `TextNormV2AdversarialSpec.scala:58`: "jurgen αλεξη[σ]" did not equal "jurgen αλεξη[ς]"
- LOCAL-RUN-STATS: `maxTeamSize=3 largestPairExpansion=3 largestBlock=11 (mention-surname-initial: 'tamarind|b') blocks=22 matchCandidates=251`
- Pipeline counters are unchanged:

| Job | INPUT | ACCEPTED | REJECTED | Other |
|---|---|---|---|---|
| dblp-extract | 6 | 5 | 1 | UNSUPPORTED 1 |
| source-normalize | 20 | 20 | 0 | CONFLICT 1, FLAGGED 1 |
| identifier-keys | 14 | 0 | 0 | |
| blocking | 14 | 0 | 0 | |
| match-candidates | 22 | 251 | 0 | |
| team-pairs | 14 | 22 | 0 | EMITTED_PAIRS 22 |

  The samples contain no `ς`, so normalized outputs do not change.

## 5. Gate status
- At least two real MapReduce jobs: **PASS** (6 jobs).
- Record-boundary handling: **PASS** (every split point, including unterminated markup).
- Pair-generation fixtures: **PASS**.
- Visible counters and rejects: **PASS** (D11 and D12 reconcile).
- Repeat-run equivalence: **PASS** (the LocalPipelineSpec new-root byte-identity test, and the InputRootSpec rerun).
- Provenance in samples: **PASS**.
- `sbt check`: **FAIL** (5 tests, D13 conflict). The marker `.claude/.last-test-run` was last written at 00:13 and is stale.
- test-engineer rerun and code review: pending.

## 6. BLOCKED-ON
**BLOCKED-ON OWNER:** human

**BLOCKED-ON EVIDENCE:** The decision "fold ς to σ" makes every normalized Greek word end in `σ`. The test-engineer tests listed above assert a word-final `ς`, including the D13 target at `TextNormV2AdversarialSpec.scala:46` (`"γ σ παπαδοπουλος"`, final byte pair `cf 82`). No implementation can satisfy both. The human has two options:
- **(a) Keep the decision** (the current code). Route test-engineer to change the expected literals at those 5 lines to `σ`. No hadoop change is needed.
- **(b) Revise the decision to a token-based final sigma:** lower-case every Σ and ς to σ, then rewrite σ as ς at the end of a word of two or more letters. That also removes the spacing dependence and passes all 5 tests unchanged. hadoop-engineer would make that change and its test in a new work order.

## 7. Open issues
- **Reject format:** `hadoop-reject-v1` gains `UNTERMINATED_MARKUP`, and `inputFile` now carries a relative path where it used to carry a base name. Both changes are additive or semantic, and the version stays v1 (unpublished). Code review should confirm that is acceptable.
- **Prologue bound:** a file whose prologue (leading comments or PIs) is longer than `dblp.max-prologue-bytes` now fails the job instead of silently ignoring entities. That is fail-closed and documented.
- **Markup left open inside a record:** it is still rejected as MALFORMED_SYNTAX or RECORD_TOO_LARGE. Records it swallows are visible only through that one reject.
- **Conditional sections in a DTD file:** `<![...]]>` is skipped and declares nothing.
- **Unchanged:** job graph, key-value contracts and partitioning. Maximum team size 3, largest pair expansion 3, largest block 11 (`tamarind|b`).
- **Unrelated warning:** an unused import at `tests/adversarial/.../OversizeSampleDeterminismSpec.scala:10`, owned by test-engineer.

## 8. Handoff to orchestrator
Bring the D13 choice, (a) or (b), to the human.
- If (a): route test-engineer to change the 5 literals, then rerun `sbt check`.
- If (b): route hadoop-engineer with the revised decision.

After that, code review of this diff, then the test-engineer rerun.

FILES CREATED: `modules/hadoop/src/main/scala/scholarchain/hadoop/common/InputRoot.scala`, `modules/hadoop/src/test/scala/scholarchain/hadoop/dblp/DblpEntitiesLexerSpec.scala`, `modules/hadoop/src/test/scala/scholarchain/hadoop/dblp/UnterminatedMarkupSpec.scala`, `modules/hadoop/src/test/scala/scholarchain/hadoop/common/InputRootSpec.scala`
FILES MODIFIED: as in section 2.
MANUAL ACTION REQUIRED: the human decision in section 6.
NEXT GATE: `sbt check` passing with crossModuleTests at 146/146, then code review.
````

Orchestrator disclosure: when the orchestrator first put D13 to the human, its recommendation
("fold ς to σ") did not check that test-engineer's existing tests asserted a word-final `ς`. It
told the human this when it raised the conflict.

Human decision (the human's answer to the orchestrator): **(a) always σ.** Normalized names are
matching keys, not display text, so `ς` folds to `σ`, as in Unicode case folding. test-engineer
updates the expected values to the ratified rule.

---

## Part 2: test-engineer (literals per the decision, plus repair-03 attack)

### Work order (verbatim)

````text
WORK ORDER: Phase 4, test-engineer after repair-03. Fresh context.

## Context
- Phase 4: `docs/agent-runs/phase-04/prompt.md`. Your tests are under `tests/**` (sbt project `crossModuleTests`) and currently number 146.
- hadoop-engineer's repair-03 in `modules/hadoop/**` (read its README) fixed:
  - **D10**: DOCTYPE and internal-subset entities are now parsed by a real prolog/DTD lexer in `dblp/DblpEntities.scala`, which honours comments, PIs, quoted literals and PE literals. The first real declaration wins. A prologue longer than `dblp.max-prologue-bytes` fails the job when the file continues.
  - **D11**: unterminated top-level comment, CDATA or PI is rejected as `UNTERMINATED_MARKUP`, owned by the split that contains its `<`. `raw` is capped at max-record-bytes, and the rest of the file is still processed.
  - **D12**: reject and flag `inputFile` is now the path relative to the job's input root (`common/InputRoot.scala`; the full URI when inputs are on different file systems). All reducers write every reject and flag line, sorted, with no dedup.
  - **D13**: in `hadoop-normalize-v2`, `ς` folds to `σ`.
- `sbt check` exits 1:
  - core 192/192 and hadoop 112/112 pass.
  - crossModuleTests is at 141/146. All 5 failures are expected-string literals that assume a word-final `ς`.

## Human decision (binding)
Normalized output always uses `σ`. Final sigma is folded, as in Unicode case folding, because normalized names are matching keys and not display text. The decision was made knowing your tests asserted `ς`. Updating those expected values to the ratified rule is required, and it does not weaken the tests: the spacing-independence assertion stays.

## Task
1. Update the expected literals to `σ` at exactly these lines. Change nothing else in them.
   - `tests/adversarial/.../UnicodeNormalizationSpec.scala:57` ("γιωργοσ παπαδοπουλοσ")
   - `tests/adversarial/.../TextNormV2AdversarialSpec.scala:21`, `:36`, `:46`, and `:58`

   Add a comment that cites the human decision (Phase 4 repair-03, D13).
2. Remove the unused import at `tests/adversarial/.../OversizeSampleDeterminismSpec.scala:10`.
3. Add adversarial tests against the repair-03 surfaces. At minimum:
   - **D10**:
     - DOCTYPE after a leading PI or comment;
     - a single-quoted entity value containing `"` and `]>`;
     - a PE reference inside the subset;
     - a duplicate declaration where the first one is unsafe or external;
     - a conditional section;
     - a prologue exactly at, and one byte over, `max-prologue-bytes`;
     - a root element before any DOCTYPE;
     - every split point over these.
   - **D11**:
     - unterminated markup at EOF in the first, middle and last split;
     - unterminated markup immediately after a record;
     - several files in one job;
     - `raw` exactly at the cap;
     - exact counters.
   - **D12**:
     - nested input roots;
     - an input given as a single file versus a directory;
     - Unicode and space characters in paths;
     - two inputs where one is a prefix of the other;
     - repeat runs into new roots must stay byte-identical;
     - counters must reconcile with reject lines in every job.
   - **D13**: Greek with ς, σ and Σ in every position, idempotence, and mixed-script names.

## Rules
- Write only under `tests/**`. Never edit production code or `modules/*/src/test/**`. Never weaken or delete any other test.
- Outputs go only under `tests/target/` or temp. No AWS, no EMR.
- New failures are findings. For each, report the test name, the input, expected vs actual, and the owner. Do not fix them.

## Report
Run `sbt check` at the end and report its actual output:
- COMPLETE only if it exits 0;
- otherwise FAILED or BLOCKED-ON <owner>, with evidence.

Do not stage or commit. Use the structured final report format from docs/agents.md, with exact counts.
````

### Owner's final report

The report is verbatim in `test-report.md` §3. In summary: all five sigma tests pass. test-engineer
also changed lines 22, 23 and 37 in the same three tests, which expected `ς` too and were hidden only
by fail-fast. That was disclosed, and no assertion was removed or loosened (the reviewer later
confirmed this, `review-report.md`). 40 new tests were added. One production defect (D14) and one
unregistered hadoop test (D15) were found, which led to `repair-04.md`.

## Outcome

Resolved: D10-D13 are fixed, and the sigma literals now follow the ratified rule. New findings D14
and D15 were routed to repair-04.
