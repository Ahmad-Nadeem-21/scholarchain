# Phase 7 D-13 item 2: build-engineer wires the AWS SDK into `storage`

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is deferred under D-12 item 1.

## Change

Only `build.sbt` changed. No version literals were added; every SDK artifact uses `Versions.awsSdk`.

- **New named dependencies:** `awsS3`, `awsDynamoDb`, `awsS3Vectors`, `awsNeptuneData`, `awsApacheClient`.
- **`storage` dependencies** are now `slf4jApi`, `awsS3`, `awsDynamoDb`, `awsS3Vectors`, `awsNeptuneData`, and `awsApacheClient % Runtime`.
- **No other project** received an explicit SDK dependency.

## Gate (Temurin 17.0.20.1, targeted)

| Task | Result |
|---|---|
| `verifyBuildPins` | **16** dependencies pinned from the ledger (was 11). This confirms `awsSdk` was unused before wiring. |
| `verifySourceCoverage` | All 199 sources checked. |
| `scalafmtSbtCheck`, `storage/compile`, `storage/Test/compile`, `crossModuleTests/Test/compile` | success |
| `storage/testOnly scholarchain.storage.*` | 109 run, 109 passed, 0 failed, 6 suites |

## Classpath findings

**Evictions.**
- `storage/evicted` reports one conflict: slf4j-api 2.0.17 is selected over 1.7.36. The 1.7.36 request comes from the SDK and from httpclient5. This is low risk.
- The scala3-library eviction already existed before this change.

**Netty duplication (risk).** The `crossModuleTests` test classpath carries netty at two versions:
- the SDK's split netty modules at **4.1.138.Final**;
- Spark's `netty-all` at **4.1.118.Final**, plus split modules at 4.1.118.

This could cause `NoSuchMethodError` or `LinkageError` if one JVM runs both Spark (Netty RPC) and the SDK's Netty async client. No current test does that: storage tests use in-memory fakes, and storage's own classpath has no Spark. No override was added. Forcing one netty version is not clearly safe for Spark 4.x.

**No conflict:**
- Jackson: Spark 2.18.2, and the SDK uses its own shaded `third-party-jackson-core`.
- httpclient 4.x and httpclient5: different packages.
- reactive-streams: 1.0.4 only.

**Transitive SDK exposure (CLAUDE.md rule 4).**
- `rag` and `services` depend on `storage` at compile scope, so the SDK jars are on their compile classpath. The build does not stop them importing `software.amazon.awssdk`.
- Options proposed by the agent, none made:
  - **Source-scan contract test (recommended):** fail on `import software.amazon.awssdk` outside `modules/storage`.
  - **(a) Ports/adapters split:** `storagePorts` with no SDK, and `storageAdapters` with the SDK. This is a module restructure and needs human approval.
  - **(b) `provided` plus a Runtime copy in services:** not recommended.

**Not checked.** `services/assembly` and `packageJobs` META-INF merge with the SDK bundled were not run.

## Assumption

Because `apache-client` is at Runtime scope, storage code cannot name `ApacheHttpClient` at compile time. Adapters must use SDK default client discovery, or `apache-client` must move to Compile scope.
