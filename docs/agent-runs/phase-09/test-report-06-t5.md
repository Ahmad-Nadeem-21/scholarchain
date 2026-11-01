# Test report 06: test-engineer, T5 (synthesis v2 in tests/**, rules 2 and 4, D-05 probes)

Archived by the orchestrator from the agent's final report (2026-11-01). Condensed.

**STATUS:** BLOCKED-ON rag-engineer. One production defect; its 2 tests stay failing, named.

## Files (tests/** only; sha256, LF)
- `tests/resources/phase9/benchmark-part2.json` dec283d53bfa134c5adee36ca1628b39d1a8245092e45dd1fb1b9963c413382c
- `tests/integration/.../support/Phase9Pipeline.scala` 1c9cf6f5ba1af5371ab55ae4e92b673c11c6255e628425a85a9e545b651824b5
- `tests/integration/.../support/Phase9Benchmark.scala` ef786d583c652e770ad7957ea7bf6a28385b819b6e2a1e085061cba313486647
- `tests/integration/.../support/BedrockSpike.scala` 3a082868d668589b4d356cb3f197f31b1f19e4a44ba3deac0f2aaf2025ce2786
- `tests/integration/.../integration/BenchmarkPart2Spec.scala` 60c002a5fac58f858d6c9071cc77708b7a221bd17b91b7a41124a30a22508129
- `tests/integration/.../integration/GroundednessSpec.scala` a46444a327b8bf15d73f0917709c01c092f688293bc8ea8e8fe4f0cc7fc47d37
- `tests/integration/.../integration/BedrockSpikeHarnessSpec.scala` b6b8b626c27c3b9e28db31424c4cdc15698094b8e11bbf82dc2749196b8cc243
- `tests/adversarial/.../EndToEndAdversarialSpec.scala` 83acd682db452b400be24819973c99b42404f4bfe8f64e4a563cf0d337cf977e

## Results
- Whole `crossModuleTests/Test/scalafmtCheck crossModuleTests/test`: scalafmtCheck succeeded. 843 run, 841 passed, 2 failed, 51 suites, 0 aborted (25 min 27 s). The harness killed the wrapper at its 10-minute background limit; sbt itself finished, but the lock was left behind (see Process).
- Targeted suites:

| Suite | Tests | Failed |
|---|---|---|
| BenchmarkPart2Spec | 54 | 0 |
| GroundednessSpec | 52 | 0 |
| EndToEndAdversarialSpec | 117 | 2 |
| BedrockSpikeHarnessSpec | 43 | 0 |

## Benchmark part 2
43 questions (28 from part 1 plus E01-E15): 32 answered, 11 abstained.

| Category | Score |
|---|---|
| Planning | 43/43 |
| Resolution | 40/40 |
| Graph retrieval (deterministic) | 43/43 |
| Semantic retrieval (scored separately) | 43/43 |
| Verification | 31/31 |
| Abstention / answer kind | 43/43 |
| Audit read back | 43/43 |

- Scripted claims: VERIFIED 39, PARTIALLY_SUPPORTED 6, UNSUPPORTED 7, CONFLICTING 6.
- New questions: E13 rank swap, E14 hop-count mismatch, E15 joint-count mismatch.

## Changes
- Pinned the v2 prompt hash. Scripted replies are typed v2 records, and a spec containing `text` is refused.
- Expected summaries are the ClaimDisplay templates and withheld lines, derived from the fixture and the documented templates.
- Removed rule codes were mapped:
  - UNDECLARED_NUMBER becomes MISSING_DECLARATION;
  - NO_PATH_OVERCLAIM becomes NO_PATH_EVIDENCE_MISSING.
- Groundedness rule 2 checks every typed slot against stored values: value, metric version, rank position per researcher, hop count, joint count, shortest, path nodes, temporal windows, stance and limitation code. A non-numeric value is flagged.
- Groundedness rule 4 (new form):
  - every expected line is displayed;
  - every displayed line is an expected, system, note or withheld line;
  - no model-claim line holds a token that occurs only in model slots;
  - claim records equal the composed text.
- The spike harness and its spec run on v2, and the report lists the slots each claim filled.

## Probes (real pipeline, EndToEndAdversarialSpec)
- **A, B, D, E, G, J:** re-pointed to the displayed answer. Hostile display names show the ID instead of the name.
- **K sweep:** 13 correct claims across 8 questions, each with a number, an ID, a name or a metric term placed in each of 5 string slots (260 claims). No marker reaches the summary, the claim records, the audit or the session.
- **M1-a:** ten number words in the value slot all come out VALUE_MISMATCH and absent; the digit form verifies.
- **M1-b:** a 5-metric by 4-value matrix gives exactly the 5 true lines, each with one code label.
- **M1-c:** an array or list in `metric` is refused by the schema.
- **M1-d:** 9 swap and rotation variants; only the true binding is displayed.

## Non-vacuity controls
- Groundedness rules 2 and 4 each catch planted violations.
- A naive display built from the model's slot text is caught by the same absence checks (review m-1) in sections A and J, in M1-a and M1-b, and in the sweep.

## Defect (owner rag-engineer)
**What happens.** The display shows the model's own spelling of a number.
- TEAM_SIZE with M stored as 2 and value "02", "002" or "000000000000000002" is VERIFIED and displayed "... is 02 ...".
- METRIC with A stored as 1.5 and value "1.50" or "1.500000" is displayed as written.

**Cause.**
- `ClaimDisplay.lines` prints `c.value`.
- `ValueCompare` accepts leading zeros and extra decimal places as equal.

**Failing tests.** `EndToEndAdversarialSpec`, "K. the value is displayed as the stored numeral, not as another spelling of the same number" (line 2248), and "K. a decimal measure is displayed as the stored numeral, not as a longer spelling of it" (line 2273).

**Expected.** Show the stored numeral, or withhold.

**Impact.** Low to medium. The value is numerically equal and can carry no name or ID, but it breaks the D-05 invariant that no model-only token is displayed.

## Notes
- The v2 prompt is about 40% longer, so spike token baselines change.
- A CONTEXT quote can show raw delimiter text from a poisoned summary. It is labelled data, but it is untrusted if the answer is ever fed back to a model.

## Process
- The killed background wrapper left the sbt lock (created 01:17:56) behind.
- The orchestrator removed it after checking that only Metals/Bloop JVMs were running (the repair-02 pattern).
- Full crossModuleTests runs need a background timeout of at least 30 minutes.
