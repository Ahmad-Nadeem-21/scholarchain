# Test report 08: test-engineer, T7 (D-07 exact-copy rule in tests/**)

Archived by the orchestrator from the agent's final report (2026-11-01). Condensed.

**STATUS:** COMPLETE. No production defect.

## Files (sha256, LF)
- `tests/adversarial/scholarchain/tests/adversarial/DisplayPrecisionAdversarialSpec.scala` 98b7b4cc1cc46106cdbb25f58c443b55d184b4efcc12e27e6dd923babec1976a
- `tests/integration/scholarchain/tests/support/Phase9Benchmark.scala` ec2b4ecd6df9e6320be269b8721d34273227c4c3e52d0bdceffd5ef562d7c86c

## Results
- **Targeted run (4 suites):** exit 0; 366 passed, 0 failed.
  - DisplayPrecisionAdversarialSpec: 143
  - EndToEndAdversarialSpec: 117
  - BenchmarkPart2Spec: 54
  - GroundednessSpec: 52
- **Whole run** (`crossModuleTests/Test/scalafmtCheck` plus `crossModuleTests/test`): exit 0; 986 passed, 0 failed, 52 suites; scalafmtCheck passed.
- **Earlier failures in this work order:** the first two attempts failed (a compile error, then 10 bugs in the agent's own new assertions). All were fixed before the final runs.

## Changed expectations (D-07 item 2; each fixture carries a D-07 comment)
These eight fixtures moved from VALUE_MISMATCH to VERIFIED. In every case the display stays code-formatted:

| Fixture | Value written | Displayed |
|---|---|---|
| s1-W #5 | 0.0004567 | 0.000457 |
| s2-A #1 | 2.3333333333333335 | 2.33 |
| s2-A #7 | 0.125 | 0.13 |
| s2-W #1 | 3.3333333333333335 | 3.333 |
| s2-W #6 | 0.30000000000000004 | 0.300 |
| s2-B #6 | 0.00005 | 0.0001 |
| s2-temporal #3 | -2.2083333333333335 | -2.21 (also carries DERIVED_DIFFERENCE) |
| rank-W #1 | 2.3333333333333335 | 2.333 |

## Assertions added
- When the value written is longer than the displayed text, the displayed line must not contain the written text.
- Every TEMPORAL case must carry DERIVED_DIFFERENCE.

## Values that still fail with VALUE_MISMATCH
- A different number: 2.333333333333333.
- Padding beyond the stored places: 2.33333333333333350, 0.300000000000000040, -2.20833333333333350.
- A leading zero: 02.33, 02.3333333333333335.
- One digit off: -2.208333333333333.
- Unchanged from before: `-0`, `-0.0`, 0.04 written as `0.0`, 0.96 written as `1.0`.

## Oracle
- `StoredNumbers.agrees` accepts a value at the documented precision, or the exact stored value: the same BigDecimal, no more places than stored, at most 18 places, canonical. It does not use rag code.
- The TEMPORAL exact value is the BigDecimal subtraction of the two stored values.
- The "ORACLE: agreement rule" test is updated by hand.
- The non-vacuity controls (0.04 as "0.0", 0.96 as "1.0", a model spelling in the display) pass unchanged.

## End to end
- An exact long-double copy is VERIFIED, and the answer line reads "... is 2.33 ...". The text "2.3333" never appears.
- A value one digit off is CONFLICTING.
- Groundedness reports no problems.

## Risk
Padded copies are rejected, which is rag's flagged choice, and tests pin this behaviour. If the human reverses that choice, four cases flip.
