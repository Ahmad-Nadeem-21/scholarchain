# Phase 4 repair-04: D14 prologue-bound off-by-one, D15 unregistered test (hadoop-engineer)

Assembled by the orchestrator per `docs/agent-runs/README.md`, "Repair records".

## Trigger

test-engineer round 3 (`test-report.md` §3) returned `STATUS: BLOCKED-ON hadoop-engineer`, with
`sbt check` exit 1 and crossModuleTests 185/186. The orchestrator renamed that report's "D1" and "D2"
to D14 and D15, so they would not clash with round 1:

> D14: `EntityPrologueRepair03Spec` "a file exactly dblp.max-prologue-bytes long that ends inside its prologue is rejected" — `IllegalStateException: job dblp-extract failed` (`DblpExtractJob.scala:56`, `:84`: `wholeFile = head.length < maxPrologueBytes`).
> D15: `modules/hadoop/src/test/.../dblp/DblpEntitiesLexerSpec.scala:62` is never registered (`{` on the next line; report XML lists only 5 testcases).

No human decision was needed.

## Blocked agent and owning agent

Blocked: test-engineer. Owner: hadoop-engineer.

## Work order given to the owner (verbatim)

````text
WORK ORDER: Phase 4, repair-04 (hadoop-engineer). Fresh context, small scope.

## Context
- Phase 4 is in `docs/agent-runs/phase-04/prompt.md`. Your module is `modules/hadoop/**`; read its README.
- After repair-03 (D10–D13), test-engineer added 40 tests under `tests/**`. `sbt check` exits 1:
  - core 192/192 and hadoop 112/112 pass.
  - crossModuleTests is at 185/186, with exactly one failure.
- Never edit `tests/**`.

## D14: off-by-one in the D10 prologue bound (production defect)
- Failing test: `tests/adversarial/.../EntityPrologueRepair03Spec.scala:260`, "a file exactly dblp.max-prologue-bytes long that ends inside its prologue is rejected".
- Input: a 78-byte file, `<?xml version="1.0" encoding="UTF-8"?>\n<!-- truncated header that never closes`, with `dblp.max-prologue-bytes=78`.
- Expected (your README D10/D11 semantics): the file does not continue past the bound, so the job succeeds. Counters show INPUT 1, ACCEPTED 0, REJECTED 1, SCHEMA_FAILURE 1, and there is one UNTERMINATED_MARKUP reject at offset 39.
- Actual: `IllegalStateException: job dblp-extract failed`.
- Cause, as test-engineer read it:
  - `dblp/DblpExtractJob.scala:56` calls `readNBytes(maxPrologueBytes)`.
  - `:84` sets `wholeFile = head.length < maxPrologueBytes`, so a file of exactly the bound counts as continuing.
  - `DblpEntities.internalSubset(in, maxBytes)` follows the same pattern.
- Fix: distinguish "the file ends exactly at the bound" from "the file continues", for example by reading max+1 bytes. Apply the fix at every site with this pattern.
- Keep "one byte over the bound fails the job" and "one byte under is rejected", which test-engineer also covers.

## D15: a hadoop test that is never registered (in your own test tree)
- `modules/hadoop/src/test/scala/scholarchain/hadoop/dblp/DblpEntitiesLexerSpec.scala:62`, "the prologue bound: an undecidable head fails; an unterminated whole file declares nothing".
- Its `{` is on the next line, so in Scala 3 the block is not the argument of `test(...)` and the test is never registered.
- Evidence: `modules/hadoop/target/test-reports/TEST-scholarchain.hadoop.dblp.DblpEntitiesLexerSpec.xml` lists only 5 testcases.
- Fix it so the test registers and runs. It may fail once registered; then fix the production code, or report it.
- **Audit every spec in `modules/hadoop/src/test/**` for the same trap.** Compare each spec's declared `test(` calls against the testcases in its report XML, and fix every unregistered test.
- Then prevent recurrence within your module. For example, use shorter test names, or a code shape scalafmt can't break. Report the counts before and after.

## Constraints
- Scope is `modules/hadoop/**` only.
- Every fix gets a hadoop test that fails without it.
- Keep these guarantees: split-boundary, repeat-run byte-identity, and reducer-count independence.
- Format with `hadoop/scalafmtAll` only.
- No AWS, no EMR. Do not stage or commit.

## Finish
- Run `sbt check`. It must exit 0, with crossModuleTests at 186/186. Report its actual output, including the hadoop test count (it should rise because of D15).
- Use the structured final report format from docs/agents.md.
````

## Owner's final report (verbatim)

````text
STATUS: COMPLETE
OWNER: hadoop-engineer
WORK ORDER: Phase 4, repair-04 (D14 prologue-bound off-by-one; D15 unregistered hadoop test, plus an audit and a guard against it happening again)

## 1. Summary
Both defects are fixed. `sbt check` exits 0. core is 192/192, crossModuleTests is 186/186 (the D14 adversarial test now passes), and hadoop went from 112/112 to 119/119. The marker check reports FRESH.

## 2. Artifacts changed (all within modules/hadoop/**)
- modified: `C:\Users\konum\Documents\scholarchain\modules\hadoop\src\main\scala\scholarchain\hadoop\dblp\DblpEntities.scala`
  - Added `final case class Head(bytes, wholeFile)` and `def readHead(in, maxBytes): Head`.
  - `readHead` reads `maxBytes + 1` bytes, capped at `Int.MaxValue`. A file of exactly `maxBytes` bytes counts as whole. Only a file that goes past the bound counts as continuing.
  - `internalSubset(in: InputStream, maxBytes)` now uses `readHead`. Before, it used `head.length < maxBytes`.
- modified: `C:\Users\konum\Documents\scholarchain\modules\hadoop\src\main\scala\scholarchain\hadoop\dblp\DblpExtractJob.scala`
  - The mapper `setup` head read (was line 56) now uses `DblpEntities.readHead`.
  - `entities(...)` takes a `Head` and passes `head.wholeFile`. This replaces `head.length < reader.maxPrologueBytes` (was line 84).
  - The DTD size check (was lines 89-90, already using max+1) now uses `readHead` too, so every site follows one pattern.
- modified: `C:\Users\konum\Documents\scholarchain\modules\hadoop\src\test\scala\scholarchain\hadoop\dblp\DblpEntitiesLexerSpec.scala`
  - D15: I shortened the test name to "prologue bound: undecidable head fails; unterminated whole file declares nothing" so `{` fits on the `test(` line. It registers and passes now.
  - D14: added three tests:
    - "readHead: a file of exactly the bound is whole; one byte more is not"
    - "internalSubset(stream): a file of exactly the bound that ends in its prologue"
    - "through dblp-extract: a file of exactly the prologue bound is rejected, not failed". For bounds len and len+1 it checks all 10 required counters and one UNTERMINATED_MARKUP reject at offset 39. For bound len-1 it checks that the job fails.
- created: `C:\Users\konum\Documents\scholarchain\modules\hadoop\src\test\scala\scholarchain\hadoop\TestRegistrationSpec.scala`. This is the recurrence guard, with three tests:
  1. A self-test showing the checker flags a detached body and accepts an attached one.
  2. A source scan of every `test(` call under `modules/hadoop/src/test/scala`. It fails if the matching `)` is not followed by `{` on the same line, and the paren matching skips string literals.
  3. A reflective check that instantiates every `AnyFunSuite` spec and asserts `testNames.size` equals the number of `test(` calls in its source.

## 3. Tests/commands run
- `sbt -batch "hadoop/scalafmtAll" "hadoop/test"` exit 0: "Total number of tests run: 119 / Suites: completed 15, aborted 0 / Tests: succeeded 119, failed 0, canceled 0, ignored 0, pending 0 / All tests passed."
- `sbt -batch check` exit 0. Excerpts:
  - core: "Total number of tests run: 192 / Suites: completed 5 / Tests: succeeded 192, failed 0"
  - crossModuleTests: "Total number of tests run: 186 / Suites: completed 19, aborted 0 / Tests: succeeded 186, failed 0, canceled 0, ignored 0, pending 0 / All tests passed." This includes "EntityPrologueRepair03Spec: ... - a file exactly dblp.max-prologue-bytes long that ends inside its prologue is rejected (1 second, 47 milliseconds)".
  - hadoop: "Total number of tests run: 119 / Suites: completed 15, aborted 0 / Tests: succeeded 119, failed 0".
  - "[info] markTestRun: all checks passed; wrote C:\Users\konum\Documents\scholarchain\.claude\.last-test-run" / "[success] Total time: 208 s".
- `bash .claude/hooks/verify-tests-ran.sh --check` exit 0: "FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source."
- Counters from the new D14 job test at bound = 78 and 79 (asserted by the passing test): INPUT 1, ACCEPTED 0, REJECTED 1, DUPLICATE 0, CONFLICT 0, OVERSIZE_BLOCKS 0, OVERSIZE_AUTHOR_TEAMS 0, EMITTED_PAIRS 0, MISSING_KEY 0, SCHEMA_FAILURE 1. Reject: UNTERMINATED_MARKUP at offset 39. At bound 77 the job fails.
- One blocked command: I chained a second `cd` inside one Bash call, and the guard refused it with rule unknown-cwd-target. That was my own command shape, not an over-block. I reran the same read-only steps as separate commands using absolute paths or one plain `cd`.

D15 audit, before and after (declared `test(` calls vs registered testcases):
- Before, from the existing report XMLs:
  - DblpEntitiesLexerSpec: 6 declared, 5 registered. This was the only mismatch.
  - Every other spec matched: BoundedGroupSpec 4/4, InputRootSpec 3/3, TextNormSpec 13/13, DblpEncodingSpec 3/3, DblpEntitiesSpec 3/3, DblpExtractEncodingSpec 4/4, DblpParseSpec 12/12, DblpRecordScannerSpec 13/13, UnterminatedMarkupSpec 3/3, LocalPipelineSpec 17/17, MatchFeaturesSpec 8/8, SourceNormalizersSpec 12/12, PairExpansionSpec 12/12.
  - Totals: 113 declared, 112 registered.
- A grep for a line holding only `{` found only the one at DblpEntitiesLexerSpec:63.
- After: DblpEntitiesLexerSpec is 9/9 (its report XML has 9 testcases), and TestRegistrationSpec adds 3. The hadoop total is 119 = 112 + 1 (D15) + 3 (D14) + 3 (guard), with every suite's declared count equal to its registered count.

Fails without the fix:
- D14: before the fix, the through-job test at bound = file length hits the same `IllegalStateException: job dblp-extract failed` that test-engineer saw, and `readHead` did not exist.
- D15: the guard's source scan and reflective count both fail on the old line 62/63 shape. The self-test reproduces that exact shape.

## 4. Gate status
- At least two real MapReduce jobs: PASS (unchanged; LocalPipelineSpec 17/17).
- Record-boundary handling and split-boundary: PASS (DblpRecordScannerSpec, UnterminatedMarkupSpec, and the lexer spec "any split" test all pass).
- Pair-generation fixtures: PASS (PairExpansionSpec 12/12).
- Visible counters and rejects: PASS (new D14 test asserts all 10 counters).
- Repeat-run byte-identity and reducer-count independence: PASS (existing LocalPipelineSpec cases pass).
- Provenance in samples: PASS (unchanged).
- `sbt check`: PASS (exit 0).
- Test-engineer adversarial rerun and code review: pending.

## 5. BLOCKED-ON
none

## 6. Open issues
- No changes to the job graph, key-value contracts, partition counts, output paths, or the maximum team, pair-expansion, and blocking-group figures. This repair only touches prologue reading and the test tree.
- Prologue bound semantics are now:
  - The job fails only if the head ends inside the prologue and the file has at least one byte past `dblp.max-prologue-bytes`.
  - A file of exactly the bound, or shorter, that ends inside its prologue declares no entities, and its unterminated construct is rejected with UNTERMINATED_MARKUP.
- The guard's declared count is lexical (`test(` at the start of a line). A future spec that registers tests in a loop would need its count handled explicitly. No current spec does this.
- Declined requests: none.

## 7. Handoff to orchestrator
- Route to test-engineer to rerun the adversarial suite (expected 186/186, as already seen inside `sbt check`), then to code-reviewer for the diff in the four files above.
- No human decision is required.

FILES CREATED: modules/hadoop/src/test/scala/scholarchain/hadoop/TestRegistrationSpec.scala
FILES MODIFIED: modules/hadoop/src/main/scala/scholarchain/hadoop/dblp/DblpEntities.scala; modules/hadoop/src/main/scala/scholarchain/hadoop/dblp/DblpExtractJob.scala; modules/hadoop/src/test/scala/scholarchain/hadoop/dblp/DblpEntitiesLexerSpec.scala
COMMANDS RUN / TEST RESULTS / VALIDATION RESULTS: see section 3
ASSUMPTIONS: forked tests run with a working directory inside the repository; PipelineFixture.repoRoot already relies on this.
RISKS: the lexical test-count rule is described in section 6.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: test-engineer rerun, then code-reviewer, then phase acceptance
````

## Gate rerun evidence

After the report, the orchestrator ran `bash .claude/hooks/verify-tests-ran.sh --check`: FRESH, exit 0.
`git status` showed changes only within their owners' paths. Both are in `commands.md`.

## Blocked-agent rerun

The orchestrator did not run a separate test-engineer round for repair-04. The change was small,
and test-engineer's 186 tests, including the failing D14 test, already passed inside hadoop-engineer's
`sbt check`. The orchestrator moved on to the review gate. test-engineer later ran in a fresh
context as part of repair-05 (`test-report.md` §4).

## Outcome

Resolved.
