# Agent report 02: storage-engineer, A1 (reusable contract suites)

Archived by the orchestrator from the agent's final report (2026-11-03). Condensed.

**STATUS:** BLOCKED-ON, for marker freshness only (the phase-end gate). A1 is green.

- **Scope:** a test-structure refactor in `modules/storage/src/test/**` only. No production code. The orchestrator confirmed with `git status` that no `modules/**` path outside `src/test/` changed.
- **New package `contract/`:** `ContractSuite` (the `RequiresAws` tag, a `Capability` enum, `contractTest`/`whenCapable`), `DynamoHarness`, and the abstract suites `DynamoStoreContract`, `ObjectStoreContract`, `GraphTargetContract`, `GraphReadPortContract`, `VectorWritePortContract`, `VectorQueryPortContract` and `EmbeddingWorkQueueContract`. The in-memory fakes run each of them as a concrete spec. `DynamoStoreContractSpec` and `ObjectStoreContractSpec` keep their class names as thin subclasses.
- **Moved tests** keep their names and assertions. Fake-specific cases that could not be generalised stay in their original specs (listed in the agent report: GraphReadPortSpec, VectorQuerySpec, S3VectorsRunLoaderSpec, DynamoUpdateIdempotencySpec). `candidatesByNormalizedName`, `rankByMetric` and `coauthorsPage` are left for A4.
- **Results:** `sbt -batch storage/test storage/scalafmtCheck storage/Test/scalafmtCheck`, exit 0: 1158 succeeded, 0 failed, 0 canceled, 0 ignored (baseline 1143; +15 new cases, all additive). Both scalafmt checks `[success]`. No CR bytes. D-10: no message or wire text touched.
- **Live reuse:** a live spec subclasses a suite, supplies a real harness factory, sets `contractTags = Seq(RequiresAws)` and declares its capabilities. A case lacking a capability is registered as IGNORED with the capability named; nothing is skipped silently. Capabilities: `Counters`, `FaultInjection`, `ControllableClock`, `Costly`, `PureRules`, `OversizeUpdateOrder` (D-22 Q-A), `TinyLimits`, `Inspection`. `SeededFixture` is declared but unused (backlog).
- **Live caveats:** the Neptune and SQS cases assume a fresh, empty target or queue per case (the ports have no purge), so live runs need pre-provisioned fresh resources or a serial subset. Live Dynamo, S3 and vector cases leave items under unique prefixes; TTL or lifecycle on test prefixes is an infra-engineer note. The `ScopeClaim` node shape belongs in A4's live spec.
- **Tooling notes:** Metals `compile-file` was stale ("Not found: software"), so sbt was used. A PostToolUse formatter reformats Write-tool files but not files created by a Bash heredoc. Two guard refusals (a second `cd`; a command over 8192 characters), both command-form.
- **Suggested review focus:** harness isolation (key prefixes), capability gating, no moved test lost an assertion.
