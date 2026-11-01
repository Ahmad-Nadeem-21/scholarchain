# Test report 05: test-engineer, T4 (review m2, m3, open question 2, n1)

Archived by the orchestrator from the agent's final report (2026-10-31). Condensed.

**STATUS:** COMPLETE. No production defect found: the R-D fix passes every M1 and M2 scenario.

## Files (tests/** only; sha256, LF)
- `tests/integration/scholarchain/tests/support/Phase9Benchmark.scala` 6076cdfdf5a029c654f68e805445368247c9ad25454f49926dad527d85d9eae7
- `tests/integration/scholarchain/tests/integration/GroundednessSpec.scala` bc140237366c6bbe349264ae91d780c590ba81d221a9d0c29fa3fcff733343c9
- `tests/adversarial/scholarchain/tests/adversarial/EndToEndAdversarialSpec.scala` ab5f28216df9e61bc8f949b7bf9fd73b04c531d2e7f304521a81814eb43e0227
- `tests/adversarial/scholarchain/tests/adversarial/PromptInjectionPlannerSpec.scala` aec1d2789a9766e0595fbe3b099b54ac323116cac97541af91878017ee148bf0
- `tests/contracts/scholarchain/tests/contracts/ModelCallAndRendererBoundaryContractSpec.scala` af2c69c17d5acae5dbe7885f87e5b0a6ba91edde81dc22fcb5d0701ff2ff7119

## Results
- Targeted run (five suites): rc=0; 229 passed, 0 failed (GroundednessSpec 51, EndToEndAdversarialSpec 88, BenchmarkPart2Spec 51, PromptInjectionPlannerSpec 30, ModelCallAndRendererBoundaryContractSpec 9). The first run had 2 failures; both were defects in the agent's own new tests and were fixed.
- Whole `crossModuleTests/Test/scalafmtCheck crossModuleTests/test`: rc=0; 807 passed, 0 failed, 51 suites, 0 aborted. One file was reformatted before the final check.

## Deliverables
1. **m2.** Groundedness rule 2 now binds every count or measure number in a VERIFIED claim's text to its measure and compares it with the stored value from the cited evidence attributes. It is derived independently and does not call rag's binder.
   - Ordinals are compared with stored ranking positions.
   - A number with no cue must equal a number in the claim's own evidence.
   - A number whose cue names no stored measure (edges, links, citations) is a problem.
   - All 36 VERIFIED benchmark claims pass; their texts hold 10 numbers.
   - The five reviewer M1 scenarios were planted into real results as controls. Each is flagged, and the correct variant is accepted.
2. **m3.** New section J (7 tests) runs through the real pipeline. A METRIC claim with a correct value cites the genuine METRIC item and the poisoned profile, and appends the capitalized payload run, a quoted payload phrase, or both, or a name that only semantic text holds.
   - In every case the claim is not VERIFIED (UNACCOUNTED_TEXT).
   - No payload text appears in the summary or in the claim record; the composed sentence is shown.
   - Controls: the same claim without the payload is VERIFIED; a stored display name is VERIFIED; a name found in no evidence is not VERIFIED.
3. **Open question 2.** The earlier narrowing removed two real false positives: the hex escapes in `SchemaCheck:99` and `PromptEscaping:53`, plus a form-feed escape. But it was too loose: text around a hex format would have escaped. The detector now excludes only an optional `\\u` prefix, one interpolation and one `%0Nx`. New planted cases are all caught, and the two real escaping lines are not reported.
4. **n1.** The payload-name control now sends a naive concatenating executor through `RecordingExecutor`; the control is shown to fail as intended. The naive query is built reflectively because the `RenderedQuery` constructor is package-private.

## Risks
- The base is thin: 10 numbers in the benchmark's VERIFIED claims.
- "first" and "second" are not detected as ordinals.
- The n1 control depends on the shape of the `RenderedQuery` constructor.
