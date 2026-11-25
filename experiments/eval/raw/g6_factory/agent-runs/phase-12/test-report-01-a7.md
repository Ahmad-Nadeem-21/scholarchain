# Test report 01: test-engineer, A7 (cross-module adapter guards)

Archived by the orchestrator from the agent's final report (2026-11-04). Condensed. No AWS call.

**STATUS:** BLOCKED-ON, for marker freshness only. No production defect was found.

## Files (`tests/**` only)
- **Created:**
  - `tests/integration/.../support/SourceScan.scala`: a lexer that blanks comments and strings, plus a file walker.
  - `tests/contracts/.../StorageAwsAdapterGuardContractSpec.scala`: items 2 to 4.
  - `tests/contracts/.../RequiresAwsOptInContractSpec.scala`: item 5.
- **Modified:** `tests/contracts/.../AwsSdkConfinementContractSpec.scala`, from 5 tests to 8 (item 1).

## What is pinned
1. **SDK confinement.** `.services.sqs` and `.services.secretsmanager` appear only in `modules/storage`. `build.sbt` wires `awsSqs` and `awsSecretsManager` into the storage project block only.
2. **In-memory fakes.** Storage main declares exactly 9 fakes (a new one fails the pin), and services main references none of them.
3. **One attempt per call.** All 5 client builders that exist today (S3, DynamoDb, Neptunedata, S3Vectors, BedrockRuntime) end in `AwsRetryStrategy.doNotRetry()`. These are forbidden: `XClient.create()`, any other `retryStrategy(...)`, the standard, legacy and adaptive strategies, and `RetryMode`. The allowed client types are pinned to those 5 plus `SqsClient` and `SecretsManagerClient`.
4. **No destructive calls.** 11 wire seams are scanned, and none has a delete, remove, purge, drop, terminate, create, reset, cancel or batchDelete method. The wire method set is pinned to its 19 current names plus `close`.
5. **Live-spec opt-in.**
   - The build excludes the tag with `-l` in `commonSettings`.
   - 6 live spec files use the tag, and each calls its own gate with `.contains("1")`.
   - The opt-in variable set is pinned exactly: `SCHOLARCHAIN_LIVE_DYNAMO`, `_S3`, `_VECTORS`, `_NEPTUNE`, `SCHOLARCHAIN_BEDROCK_SPIKE` and `SCHOLARCHAIN_FAULT_LIVE`. The last one already gates `FaultInjectionLiveSpec`.

## Results
- First targeted run: 25 run, 22 passed, 3 failed. All 3 were defects in the agent's own new test (a regex that matched itself, and an assumed file count). They were fixed without weakening any assertion.
- Final: `crossModuleTests/scalafmtCheck`, `Test/scalafmtCheck` and `crossModuleTests/testOnly scholarchain.tests.contracts.*` gave exit 0. 207 run, 207 passed, 0 failed, in 19 suites (7 min 23 s). The new suites: StorageAwsAdapterGuard 10/10, RequiresAwsOptIn 7/7, AwsSdkConfinement 8/8.

## Notes
- The scans are lexical. Interpolated strings with nested quotes are not modelled.
- **The pins are intentionally tight.** A5's new wire methods, and the SQS and Secrets Manager client builders, must be added to the pinned lists on purpose. A5 and A6 re-run these three suites (D-10).
