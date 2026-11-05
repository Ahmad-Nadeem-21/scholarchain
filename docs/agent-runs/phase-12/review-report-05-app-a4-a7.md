# Review report 05: code-reviewer, app track A4 to A7, A6 and D-K (read-only)

Archived by the orchestrator from the reviewer's final report (2026-11-05). Condensed.

**Verdict: REQUEST_CHANGES.** 0 critical, 1 major, 5 minor, 3 nit.

## M1 (major): the snapshot label is read outside the config contract
- **Where:** `modules/services/src/main/scala/scholarchain/services/Main.scala:36` (`SCHOLARCHAIN_SNAPSHOT_LABEL`), :46 and :55-59. When the variable is missing, `launch` returns `Left(ExitConfig)` (:81-84).
- **Evidence:** a repository-wide grep finds the name only in `Main.scala` and phase-12 evidence. It is not in `reference-v1.yaml`, `docs/integration-contract.md` or any Terraform task environment.
- **Scenario:** the Terraform-defined services task starts, the variable is absent, and the process exits with code 2. ECS restarts it in a loop, so the Nov 12-14 smoke deploy fails.
- **Rule:** CLAUDE.md boundary rule 1 (core holds the configuration contracts and loader) and the determinism rule. A new deploy-time variable is also a cross-track contract change (D-01).
- **Fix, as separate work orders:**
  - domain-engineer adds a core key (for example `services.snapshot_label`), validated with `SnapshotLabel.parseSet`, no-echo, required by the services profile;
  - documentation-engineer adds it to contract section 5 (human approval);
  - infra-engineer sets it in the ECS task definition;
  - service-engineer reads it from `ServicesConfig` and removes the `sys.env` read.

## Minor (backlog under D-01)
- **m1:** a failed status read after a successful `StartLoaderJob` can start a second job (`SdkGraphTarget.scala:509-513`).
  - Three consecutive transient status failures, or one failure at `n == maxPolls`, return Transient. `RetryingGraphTarget` then reruns `upsert`, which calls `StartLoaderJob` again.
  - This contradicts the invariant at :68-70. It is mitigated by `queueRequest = false` (`BulkLoadPlan.scala:146`), not verified live.
  - Fix: once a loadId exists, report a status-read failure as `IntegrityFailure` naming that loadId. Add a test.
- **m2:** the graph executor overrides both `apiCallTimeout` and `apiCallAttemptTimeout` with the query timeout (`SdkGraphQueryExecutor.scala:38`, `NeptuneTranslation.scala:115-120`). One attempt can use the whole call budget, so the "per-attempt = call / attempts" claim (`AwsWiring.scala:196-199`) is false for the graph port. It is still bounded.
- **m3 (latent):** `EmbeddingWorker` assumes things standard SQS does not provide:
  - an exact in-flight count (`:145-151`);
  - oldest-first dead letters (`:175-178`, versus `SqsEmbeddingWorkQueue.scala:308-311`);
  - a dead letter overriding an embedded answer (`S3VectorsRunLoader.scala:1010-1012`).
  - None of this is reachable today: the loader uses only the in-process queue. Fix before SQS is wired: add `OrderedDeadLetters` and exact-depth capabilities, or attribute dead letters by runId.
- **m4:** a mixed sender-fault and service-fault `SendMessageBatch` is retried in full as Transient (`SqsEmbeddingWorkQueue.scala:219-233`).
- **m5:** the key-store refresh holds the monitor across a retried `GetSecretValue` that the request deadline does not bound (`CachedApiKeyStore.scala:60-69`). When Secrets Manager is degraded, every authenticated request blocks and then gets 503.
  - It fails closed: verified at :65-68 and :86-88.
  - The `/readyz` gap is acceptable (all tasks share one secret) but should be visible. Fix: refresh ahead of the TTL off the request path, plus a metric or health detail.

## Nit
- **n1:** an Anthropic application-inference-profile ARN is not recognised by the thinking switch (`BedrockLlmPort.scala:149-154`). Nova can never receive the field.
- **n2:** the Titan response bound applies after the SDK buffers the body (`TitanTextEmbedder.scala:38-39, 172-173`).
- **n3:** the vector reader credential reuses `stores.neptune_reader_role_arn` (`AwsWiring.scala:294`). It is recorded only, not enforced.

## Verified (no finding)
- **Neptune:**
  - statement closure holds: `runQuery` is private and its call sites pass constants only (`SdkGraphTarget.scala:99-112`; `GraphQuery.scala:82-93`);
  - the read-only guard holds (`SdkGraphQueryExecutor.scala:45-56`);
  - the compare-and-set is one statement (`NeptuneTranslation.scala:57-60`), and a lost acknowledgement is recognised (`SdkGraphTarget.scala:216-229`);
  - `ClaimScope` uses MERGE ON CREATE and compares the result (:135-153);
  - a job still running at the poll bound is `IntegrityFailure` (:518-524).
- **SQS:**
  - the capability gating is not a hidden weakening for any current caller (the loader uses the in-process queue; `S3VectorsRunLoader.scala:997-1005`);
  - duplicates are tolerated (text-hash check, answers keyed by summaryId);
  - the `deleteMessage` exemption is exactly the ack (`SqsWire.scala:43`; `StorageAwsAdapterGuardContractSpec.scala:311-347`), and the DLQ is never acked.
- **Secrets:** no echo (`AwsFailures.scala:111-117`); a redacted `toString`; buffers zeroed (`SecretsSource.scala:94-98`, `CachedApiKeyStore.scala:79`); a 64 KiB bound.
- **Retries:**
  - `RetryOwner.Ports` in production (`Main.scala:106`, `Resilience.scala:246`);
  - the raw DynamoDB pointer reader sits under the vector port's retry (`AwsWiring.scala:310`, `VectorQueryPort.scala:544`);
  - retried writes are safe: `QuerySession.scala:988-990`, `QueryAuditStore.scala:315`, `EvidenceIndex.scala:345`, `QueryRef.scala:221`, `RetryingDynamoStore`, and S3 `Unchanged`.
- **Composition root:**
  - AwsWiring has no loader, writer, write side or fake (`ServicesRouteBoundaryContractSpec.scala:523`);
  - the exact-path exemption is acceptable as designed (:37-50, :440-466);
  - the thinking check is correct for Nova and for Anthropic IDs;
  - the D-K key is refused by the services profile (`ServicesConfig.scala:366-371`) and never echoed (`Config.scala:851-854`).

## Not verifiable
- Neptune's response to a concurrent `StartLoaderJob` with `queueRequest = false`.
- ujson integer rendering in `PointerAdvance`.
- Whether A7c is complete.
- All live behaviour.
- Marker freshness after D-K and A6.
