# Agent report 20: rag-engineer, round R-H (D-07 Q1, exact stored copy)

Archived by the orchestrator from the agent's final report (2026-11-01). Condensed.

**STATUS:** COMPLETE for rag. As expected, the T6 cross-module tests are red (14 failures in DisplayPrecisionAdversarialSpec, which pinned the old rule).

## Rule (ValueCompare scaladoc)
A declared decimal matches if EITHER of these holds:
1. **Precision form (unchanged):** a canonical numeral, numerically equal to the shown value, with no more decimal places than the shown text.
2. **Exact form (new):** a canonical numeral, numerically equal to the stored value, with no more places than the stored value has once trailing zeros are dropped.
   - "Canonical" means no leading zeros, no exponent, no `-0`, and at most 18 places.
   - The stored value is the graph attribute text (`Double.toString`), parsed as a BigDecimal.
   - For TEMPORAL, the exact value is the BigDecimal difference of the two stored texts.

Examples:
- `2.3333333333333335` matches.
- `2.333333333333333` is a different value, so it is a mismatch.
- `2.33333333333333350` is numerically identical but padded beyond the stored places, so it is rejected (the agent's choice, flagged for the human).
- 0.04 declared `0.0` and `-0` are still mismatches.

The display is unchanged: it is code-formatted at the documented precision. The prompt is unchanged and stays v3; line 17 is still true.

## Files (sha256)
- modified `modules/rag/src/main/scala/scholarchain/rag/verify/ValueCompare.scala` eb48f97133c71ccc18c7cbd4dc222ca22d039eb51dd915417d2ebffd019c1f78
- modified tests:
  - `verify/ValueCompareSpec.scala` 4d0dd7692a107177b2196f3f7ff7d680c60a63f6bcd7713af64944332de48a65
  - `answer/DecimalDisplaySpec.scala` f3a9c46e5c3f97c4e2f2ce048b6a7f7957b03a38aeb37572746d0a66175fdcf1
  - `pipeline/QueryPipelineSpec.scala` c075e792bae57f714883c01c9bbd59426fe7f9a39db1cd9e28198123fe31b80f

## Results
- `rag/test`: 575 passed, 0 failed. Both scalafmt checks pass. The exit code was masked by the pipe to tail; sbt printed `[success]`.
- **Probe through `QueryPipeline`:** an exact `2.3333333333333335` for A is VERIFIED, and the summary shows `is 2.33 in window 2015-2019` and never `2.3333`.
- **Targeted cross-module run:** exit 1; 342 passed, 14 failed. All 14 are in DisplayPrecisionAdversarialSpec. EndToEndAdversarialSpec, BenchmarkPart2Spec and GroundednessSpec have no failures.

## tests/** to update (for test-engineer)
Most failures assert at DisplayPrecisionAdversarialSpec.scala:425; rank-W #1 asserts at line 640.

| Fixture | Stored | Declared |
|---|---|---|
| `F1 s1-W #5` | 4.567E-4 | 0.0004567 |
| `F1 s2-A #1` | 2.3333333333333335 | exact copy |
| `F1 s2-A #7` | 0.125 | 0.125 |
| `F1 s2-W #1` | 3.3333333333333335 | exact copy |
| `F1 s2-W #6` | 0.30000000000000004 | exact copy |
| `F1 s2-B #6` | 5.0E-5 | 0.00005 |
| `F1 s2-temporal #3` | difference | -2.2083333333333335 (now verifies, with DERIVED_DIFFERENCE) |
| `F1 rank-W #1` | ranking first value | exact copy |

- Six per-fixture aggregate groundedness tests fail because of the cases above.
- The `Phase9Benchmark.StoredNumbers` oracle must accept the exact form too. It must use a BigDecimal difference for TEMPORAL, not a double difference.
- These must stay mismatches: 2.333333333333333, 2.33333333333333350, a leading zero, `-0`, and 0.04 declared `0.0`.
