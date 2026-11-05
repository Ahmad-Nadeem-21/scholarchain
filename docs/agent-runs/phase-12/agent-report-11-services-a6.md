# Agent report 11: service-engineer, A6 (services Main wired to the real adapters)

Archived by the orchestrator from the agent's final report (2026-11-05). Condensed. No AWS call, credential read or network.

**STATUS:** BLOCKED-ON test-engineer. Three route-boundary pins fail on the new composition-root file, by design.

## Files (`modules/services/`)
- **Created:**
  - `wiring/AwsWiring.scala`: `AdapterFactories` seam, `AwsAdapterFactories`, `AwsWiring.build`, `Wired`, `VectorReaders`.
  - `auth/CachedApiKeyStore.scala`.
  - `test/WiringSpec.scala` (28 tests).
- **Modified:**
  - `Main.scala`: no longer refuses to start.
  - `resilience/Resilience.scala`: `RetryOwner { Services, Ports }`, default `Services`.
  - `ServiceComposition.scala`: a `retryOwner` parameter.
  - `test/UnitSpec.scala`: one test renamed; its assertions are unchanged.

## Design
- **Ports:**
  - DynamoDB and S3: built from config and wrapped once with `retrying`.
  - Vectors: `readSide` only.
  - Graph: `NeptuneAdapters.reader` with a `ReadOnlyGraphConnection`. The loader factory is never referenced.
  - Secrets: wrapped once.
  - Models: `BedrockLlmPort` (planner and synthesis share `models.synthesis_model_id`) and `TitanTextEmbedder`.
- **Graph reopen (D-33 item 4):** `ExecutorGraphReadPort.open` plus `GraphSession.fromPort`, refreshed by the existing `PortRefresher` (tested). `openReadPort` returns the base type, so it could not be used.
- **Retries:**
  - Production composes with `RetryOwner.Ports`: one `RetryPolicy` per port from `services.retry_*`. Services adds only the timeout, the breaker and the request deadline.
  - The vector pointer reader uses the raw DynamoDB adapter, because the vector port already retries it.
  - The per-attempt SDK timeout is the call timeout divided by the attempts, with a 100 ms minimum.
  - Models make one attempt.
  - Pinned worst cases: DynamoDB get 3, S3 get 3, graph read 3, vector open 3; with 5 configured attempts, 5. Stacking a services retry on the graph gives 9, which proves the pin has teeth.
  - **Behaviour change:** DynamoDB and S3 writes are now retried by storage (3 attempts, with lost-ack recognition). Services used to retry reads only.
- **API key store:**
  - The secret is JSON: `{"keys":[{"keyId","sha256","permissions":[...]}]}`, at most 64 keys.
  - The cache TTL is `services.port_refresh_interval_ms`, and a failed read is held for `services.retry_backoff_max_ms`.
  - A read failure drops the cached keys (fail closed).
  - Error texts are fixed, and the read buffer is zeroed after parsing.
- **Startup:**
  - Exit 2 for config, snapshot or composition errors; exit 3 when the adapters cannot be built; exit 4 when the listener fails.
  - stderr carries key names and fixed texts only.
  - Startup opens are read-only. A failure keeps the process alive with `/readyz` not ready.

## Results
- `sbt -batch services/test services/scalafmtCheck services/Test/scalafmtCheck`: exit 0. 182 passed, 0 failed (baseline 154, +28). scalafmt `[success]`.
- `crossModuleTests/testOnly scholarchain.tests.contracts.* scholarchain.tests.adversarial.Services*`: 384 run, 381 passed, 3 failed. All 3 are in `ServicesRouteBoundaryContractSpec` (the same three as test-report-02). Everything else passes, including `ServicesFakeReferenceContractSpec`, confinement, the Services adversarial specs and `ServicesConfigOmissionSpec`.
- `sbt -batch services/assembly`: exit 0. `verifyServicesAssembly` and `dockerLocal` were not run.
- No CR bytes. One guard refusal (`opaque-write-argument` on `sed -i $f`); the agent used the Write tool instead.

## Gaps and decisions raised
1. **Snapshot label:** core has no key. As an interim, `Main` reads **`SCHOLARCHAIN_SNAPSHOT_LABEL`** directly (name chosen by the agent, validated with `SnapshotLabel.parseSet`). This is outside the core config loader and not in the contract. Suggested: a `services.snapshot` core key.
2. **API key cache:** no keys for the cache TTL or the failure hold. They are derived from existing keys.
3. **Vector reader credential:** reuses `stores.neptune_reader_role_arn`. The adapter only records it.
4. **Planner model:** no separate planner model key.
5. **DynamoDB:** no call-timeout key (already known).
6. **Readiness:** `/readyz` does not check that the key secret is readable. An unreadable secret gives 503 on authenticated routes while readiness stays 200.
7. **Secret JSON format:** belongs in contract section 8 (needs the human's approval).
8. **Stale text:** `tests/adversarial/.../FaultInjectionLiveSpec.scala:38,70` still says "Main exits 3: no production adapters".

## Live-check list
1. The real Neptune reader opens and the reopen after a real load.
2. Vector open (the `ListTagsForResource` gap, `GetIndex`, the pointer read).
3. DynamoDB and S3 gets through the retry wrappers, one wire attempt per try.
4. `GetSecretValue` and parsing the secret.
5. Nova Converse with no `thinking` field, and Titan at 1024 dimensions.
6. The task-role permissions for every startup read.
7. `/readyz` transitions.
8. The fat jar starts in the container.
