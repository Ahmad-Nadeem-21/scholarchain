# Agent report 18: rag-engineer, repair R-F (numeral display)

Archived by the orchestrator from the agent's final report (2026-11-01). Condensed.

**STATUS:** COMPLETE.

## Rule (strict)
A declared numeral passes only in canonical spelling; any other spelling is VALUE_MISMATCH and the claim is withheld.

Canonical means:
- no leading zeros;
- no "-0";
- no more decimal places than the stored value has once its trailing zeros are dropped.

Cases:
- A whole stored decimal (for example 9.0) accepts only "9" or "9.0".
- **Kept:** half-up rounding to fewer places than stored still matches (3.7 or 3.67 for a stored 3.6666). The agent's argument is that the token can be derived from the stored value.

Where the rule lives: the shared `ValueCompare`, so it covers every numeric slot. Hop count, joint count and rank positions are typed integers, and IDs, windows and metric versions are exact matches, so `ClaimDisplay` needed no change.

## Files (sha256)
- Modified: `modules/rag/src/main/scala/scholarchain/rag/verify/ValueCompare.scala`, dabe66c91d3e392da5e04f0dba5bff4fbd5a667fe2763b133f2445c1141c90b7.
- Created: `modules/rag/src/test/scala/scholarchain/rag/verify/ValueCompareSpec.scala` (5 tests), 8b3d61ed33feec1ca1d5ea9cac4c7a1517170b75781f4a3d3abfb94b5ed811f9.

## Results
- `rag/test`: 538 passed, 0 failed. Both format checks print `[success]`. The exit code was not captured, because the output was piped.
- `crossModuleTests/testOnly` (EndToEndAdversarialSpec, GroundednessSpec, BenchmarkPart2Spec): rc=0, 223 passed, 0 failed. This includes the two T5 "K." numeral tests.

## Risk
A live model that writes "1.50" now gets VALUE_MISMATCH. This may lower the answered rate.
