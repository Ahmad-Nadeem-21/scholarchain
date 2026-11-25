# Test report 02: test-engineer, A7b (guard pin updates for A5)

Archived by the orchestrator from the agent's final report (2026-11-04). Condensed.

**STATUS:** BLOCKED-ON service-engineer (A6 is in progress) and an orchestrator decision. The A7b pins are done and pass.

## Changes (`tests/**` only)
- **`StorageAwsAdapterGuardContractSpec`:**
  - Exactly one exemption: the `client.deleteMessage(` call inside `SdkSqsWire` (the SQS ack). It is not allowed as a declared method or in any other wire.
  - A new test checks that the exemption exists exactly once.
  - A planted-needle test: `purgeQueue`, `deleteQueue` and `createQueue` still fail even inside `SdkSqsWire`, and `deleteMessage` fails elsewhere or when declared.
  - The wire surface gains the 7 A5 methods. The seam list gains the 3 new seam pairs. `BuiltNow` gains `SqsClient` and `SecretsManagerClient`.
- **`RequiresAwsOptInContractSpec`:** the `sqs(`, `titan(` and `secrets(` gates, the 3 live spec files, and the 3 new opt-in variables.
- No assertion was weakened. Every name was checked against the storage source.

## Results
- `sbt -batch crossModuleTests/scalafmtCheck crossModuleTests/Test/scalafmtCheck "crossModuleTests/testOnly scholarchain.tests.contracts.*"`: exit 1. 209 run, 206 passed, 3 failed (19 suites, 7 min 42 s). scalafmt passes.
- Guard suites: StorageAwsAdapterGuard 12/12, RequiresAwsOptIn 7/7, AwsSdkConfinement 8/8. 9 live-tagged specs were found.
- **The 3 failures are all in `ServicesRouteBoundaryContractSpec`.** They come from A6's in-progress file `modules/services/src/main/scala/scholarchain/services/wiring/AwsWiring.scala`, which imports rag and storage internals:
  1. :291, no justified-list entry for `wiring/AwsWiring.scala`;
  2. :312, it imports `scholarchain.rag.runtime.VectorSession`;
  3. :321, it names `GraphQueryExecutor`, `ExecutorGraphReadPort`, `ReadOnlyGraphConnection`, `ExecutorVectorQueryPort` and `VectorQueryExecutor`.
- These pins were not loosened. Whether the composition root gets a justified entry, or is reworked to use ports only, is for service-engineer, the orchestrator and code-reviewer to decide.
