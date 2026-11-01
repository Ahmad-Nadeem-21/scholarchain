# Test report 07: test-engineer, T6 (D-06)

Archived by the orchestrator from the agent's final report (2026-11-01). Condensed.

**STATUS:** COMPLETE. No production defect found.

## Results
- Whole `crossModuleTests/Test/scalafmtCheck crossModuleTests/test`: exit 0. 976 run, 976 passed, 0 failed; 52 suites, 0 aborted; 844 s.
- Main suites:

| Suite | Passed | Failed |
|---|---|---|
| DisplayPrecisionAdversarialSpec (new) | 133 | 0 |
| EndToEndAdversarialSpec | 117 | 0 |
| BenchmarkPart2Spec | 54 | 0 |
| GroundednessSpec | 52 | 0 |
| BedrockSpikeHarnessSpec | 43 | 0 |
| BenchmarkPart1Spec | 39 | 0 |

- Benchmark part 2 (43 questions; 32 answered, 11 abstained):

| Category | Score |
|---|---|
| Planning | 43/43 |
| Resolution | 40/40 |
| Graph retrieval | 43/43 |
| Semantic retrieval (scored separately) | 43/43 |
| Verification | 31/31 |
| Abstention | 43/43 |
| Audit | 43/43 |

- Groundedness: 0 violations.
- Benchmark part 1: 28/28 and 28/28.

## Files (sha256)
- created `tests/adversarial/scholarchain/tests/adversarial/DisplayPrecisionAdversarialSpec.scala` 02ed06dcb090fa2f48658e6197bf8edda7e7ccdb306e13fa0998817469088651
- modified `tests/integration/.../support/Phase9Benchmark.scala` 3a996073127aebd4a21a438118b21c30d7c5bd5a2be0624a6fb8c03d90e37fdc
- modified `tests/adversarial/.../EndToEndAdversarialSpec.scala` 98bc4ca98878515a387bcf2fb8aef0d37baf4f16a2e8f85efd6879b5c747b2bb
- modified `tests/integration/.../BenchmarkPart2Spec.scala` d68fcfc33ce6e426cb0062008814bdaba1a4130282b9ebf13b8ed74c7bef5655
- modified `tests/integration/.../BedrockSpikeHarnessSpec.scala` 876071f586c50a5c3ce06ee1a37b3346d413e945064c87d9e10b5a35aac9a29f
- modified `tests/resources/phase9/benchmark-part2.json` 2826f7225dd3e26181086361677d7df3c1bd8fdd5f892e0ae0e734f82ab393f7

## Coverage
- **F1.** Stored decimals are injected at the read-port boundary of the real Spark-loaded graph, so the whole pipeline runs. There are 11 claim fixtures and 2 ranking fixtures:
  - 0.04 and 0.96: "0.0", "0", "1.0" and "1" give VALUE_MISMATCH. Bridge 0.04 is shown as `0.0400`.
  - Small values: 0.0004 and 0.0004567 are shown as `0.0004` and `0.000457`.
  - Long doubles: `2.33`, `3.333`, `0.1429`.
  - Half-up ties: 0.125 is shown as `0.13`.
  - Temporal differences: near zero (`0.0000567`), negative long doubles, and a true zero shown as `0.00`; "-0" is refused.
  - A denormal value gives a mismatch.
  - Expected numbers are written by hand from the precision table; the tests do not call rag's formatting code.
- **m6 (one rounding policy).** `Phase9Benchmark.StoredNumbers` is written from the documentation and is used by both groundedness rules 2 and 4.
- **m1.** Size and ID templates are checked; a wrong size or ID is withheld.
- **m2.** Five poisoned S01 payloads, plus a test of the length cap. Each renders as exactly one labelled quote equal to the sanitized stored text. Every other line matches the benign answer, and the payload never reaches the audit or the session.
- **m4.**
  - All five codes are unbacked on a clean run and are withheld.
  - Backed cases stand, each with a paired unbacked control:
    - EVIDENCE_INCOMPLETE, from the window cap and from a truncated ranking;
    - CONTEXT_NOT_FACT, citing a semantic item;
    - WINDOW_NOT_SERVED, for an asked window with no evidence.
- **Non-vacuity controls.** The groundedness rules flag "0.0" or "1.0" marked VERIFIED, the model's own spelling, and a zero shown for a nonzero value. Old-style cleaning, if planted, is flagged.

## Changed expectations (the agent reports none weaker)
- K decimal test: "1.5" and "1.50" verify and display `1.50`; "1.500" and "1.500000" now give VALUE_MISMATCH. This is stricter and follows D-06.
- The M1-b line now displays `1.50`.
- Rule 4(c): code-formatted shown numbers no longer count as model-only tokens. Any other number not found in the evidence is still flagged.
- Rule 3: CONTEXT_NOT_FACT is exempt from the semantic-only rule, and its backing is checked by the new rule 2b.
- Marker leak checks now use whole-token matching. This fixes a false positive in which marker "7016" matched hex digits of the plan hash.
- m1 wording updated in the JSON.

## Risks and decisions for the human
1. An exact copy of a long stored double (for example "2.3333333333333335" for A, shown as `2.33`) gives VALUE_MISMATCH, which follows D-06. This is the opposite of the reviewer's F1(b) "honest copies refused" concern. Three tests pin this behaviour.
2. The precision places (A 2, W 3, bridge 4) are rag's choice.
3. A TEMPORAL difference on BRIDGE is unsupported by design (TEMPORAL covers P, C, T, A, M, W), although D-06 item 1 lists bridge.
4. Not exercised:
   - the backed side of VALUE_NOT_COMPUTED and SEARCH_HIT_BOUND;
   - `notComputed` and `capsHit` as sources of EVIDENCE_INCOMPLETE;
   - WINDOW_NOT_SERVED backed by a NotServed outcome.
5. Colons are rendered as " -".
