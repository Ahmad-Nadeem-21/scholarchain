# Test report 05: test-engineer, T-E (tests/** adopt the jobId/queryId split; D-C5 regression)

The orchestrator archived this from the agent's final report (after its resume) on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** COMPLETE. No known defect, and no production defect found.
- **Scope:** only `tests/**` changed. No production file and no `modules/*/src/test/**` file was touched. 0 CR bytes.

## Files

**Modified:**
- ServicesLifecycleSpec, ServicesIdempotencySpec, ServicesIsolationSpec, ServicesAuthSpec, ServicesContractSpec, ServicesBoundsSpec:313 and ServicesInjectionSpec. They now use the jobId/queryId split. Every property kept its intent under the new IDs: another principal's record still gets a byte-identical 404, and so does explain by session ID or by unknown ID.
- **CHANGED expectation, pending the human:** ServicesIsolationSpec now expects explain of an expired incarnation to give 404 for the owner too. The jobs, result and evidence routes keep 410 for the owner. This follows S-7 behaviour change 2.
- `tests/contracts/.../ServicesRouteBoundaryContractSpec`: the ExplainRoute import allowlist now has QueryLookup and QuerySessions, and drops QueryAudits.
- `tests/integration/.../Phase9Benchmark.scala`: the audit check requires a `qi:v1:` query ID that differs from the session ID. This replaces the old equality check, which the R-R3 API change broke in 42 BenchmarkPart2 tests.

**Created:** `ServicesIncarnationSpec.scala`, with 2 tests:
- **D-C5 regression:** after retention, the same key with a different body gives 200 ANSWERED. The evidence IDs are the same, but the queryId and bundleId differ, and there is no ConflictingContent.
- **Two incarnations:** two different `qi:` IDs and two different bundle S3 keys, and both answer. Explain resolves each one to its own bundle while live. The old ID gives 404 after it is replaced, without leaking the new one. The job, keyed by session ID, carries qi2.

**Deleted:** `ServicesRetentionDiagnosticSpec.scala`, the T-D5 diagnostic. It asserted the defective 409, and the new D-C5 regression test covers its scenario.

## Results

| Run | Result |
|---|---|
| Piece 1, `crossModuleTests/testOnly scholarchain.tests.adversarial.*` | 983 run, 983 passed, 0 failed |
| Piece 2, `contracts.*` and `integration.*`, plus scalafmtCheck | 482 run, 482 passed, 0 failed (31 suites) |
| **Total crossModuleTests** | **1465 passed, 0 failed** |

- **Earlier runs:**
  - 157 passed and 13 failed, before the edits; these were the expected breaks;
  - 982 passed and 1 failed, the agent's own ServicesAuthSpec test, since fixed;
  - 439 passed and 43 failed, from the allowlist and the benchmark audit check.
- **Formatting:** scalafmt reformatted 3 test sources (whitespace only) after piece 1 ran.

## Not exercised

- A null queryId in a 202 for a new async run. The idempotency test only tolerates it.
- A sync 409 that carries no queryId.
