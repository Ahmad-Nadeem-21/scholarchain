# Phase 7 Step 2, sub-step S1 (ordinary S3): storage-engineer

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. Authority: `prompt.md` Step 2 item 1; `decisions.md` D-05 and D-11.

## Orchestrator verification (2026-10-20)

- **Marker.** `verify-tests-ran.sh --check` reported FRESH (exit 0). The marker is dated `2026-10-20 16:57:32.12 -0500`, which matches the end of the agent's `check-s1.log`: `[success] Total time: 1395 s (0:23:15.0), completed Oct 20, 2026, 4:57:32 PM`.
- **Changed files.** Outside the already-reviewed core, spark and tests changes, `git status` shows only:
  - `?? modules/storage/`: 13 files, new.
  - `.gitignore` and `project/BuildPolicy.scala`: build-engineer's earlier work (2c, D-09 item 7).
- **Exit code not observed.** The Bash tool's 10-minute background limit marked the agent's `sbt check` task as killed. The sbt process kept running to completion, but the shell's exit code was never printed. The same situation arose under D-10, where the human ruled that a run like this does not satisfy the gate. **Human decision needed:** whether S1 needs a foreground rerun.

## Status and owner

- STATUS: COMPLETE, with caveats (see Human decisions requested).
- OWNER: storage-engineer.
- S2 to S5 were not started.

## Files

All 13 files are new and live under `modules/storage/src/`. No other files were touched.

- **Main (`scholarchain.storage`):**
  - `StorageError.scala`
  - `s3/ObjectStore.scala`
  - `s3/InMemoryObjectStore.scala`
  - `s3/KeyLayout.scala`
  - `s3/TargetScope.scala`
  - `s3/S3RunLoader.scala`
  - `manifest/LoadManifest.scala`
- **Tests:**
  - `Fixtures.scala`
  - `ObjectStoreContractSpec.scala` (21 tests)
  - `KeyLayoutSpec.scala` (13 tests)
  - `LoadManifestSpec.scala` (23 tests)
  - `TargetScopeSpec.scala` (8 tests)
  - `S3RunLoaderSpec.scala` (23 tests)

There are no new dependencies: only core, uPickle/ujson (transitively through core), slf4j and ScalaTest.

## Design summary

### Port: `ObjectStore`

| Operation | Behaviour |
|---|---|
| `putIfAbsent` | Returns Created, Unchanged, or ConflictingContent. It is the only write operation. |
| `head`, `get` | `get` returns TooLarge if the object exceeds the limit. It never truncates. |
| `list` | Page size between 1 and 1000. Keys come back in UTF-8 binary order. |

- There is no delete operation, and a reflection test checks this.
- The port computes the content hash itself, so callers cannot supply one.
- `planDeletion` returns a data-only `DeletionPlan` with `requiresHumanApproval = true`. Nothing in storage can execute it.
- `InMemoryObjectStore` is the fake. It is synchronized, so a conditional put has exactly one winner.

### Key layout

Buckets come from core `StorageSettings` (raw, curated, artifact). Nothing is hardcoded, and no clock is used.

| Kind | Key |
|---|---|
| Raw | `raw/<datasetId>/snapshot_date=<date>/<rel>` |
| Run-scoped | `<zone>/env=<env>/scope=<scope>/run=<runId _>/<rel>` (matches Spark's `runDirName`) |
| Stable | `<zone>/env=<env>/<kind>/<name>` |
| Summary text | `semantic-context/env=<env>/summaries/<summaryId _>.txt` |
| Scope marker | `scholarchain-target/env=<env>/scope.json` |

`runScope` appears only in run-scoped keys and in the scope marker. `snapshotId` appears in no key.

### How an S3 target records its scope

- One marker object per bucket and environment, `{markerVersion: s3-target-scope-v1, environment, runScope}`. It has no timestamp.
- The marker is claimed with a conditional put and is never replaced.
- A scope or environment mismatch is a `ScopeMismatch`.
- Running bounded and full in the same environment requires separate buckets.

### Loader: `S3RunLoader`

The loader reads `load-manifests/s3.json` strictly:
- unknown fields are rejected;
- the manifest version must be v2 and the target must be `s3`;
- `runScope` must be exactly `bounded` or `full`;
- the D-05 sentence must appear verbatim in `runScopeRule`;
- the completion marker cannot be waived.

It then checks, in order:
1. The output root is consistent with the manifest.
2. The run status is COMPLETE, the run is loadable, the scope matches, and `_RUN_SUCCESS` is present.
3. The run manifest is valid per the core codec and validator, and `RunId.of(manifest) == runId`.
4. The metrics are consistent with the manifest.
5. The target scope is verified, or claimed if no marker exists yet.

Finally it makes conditional puts of the run files and of `index/s3-run-record.json`.

- The `s3-run-record-v1` record has no timestamps. It carries core `Provenance`, content hashes and table pointers. Parquet files are never copied.
- **Idempotency.** Every write is a conditional put. A reload performs zero writes. Different content under an existing key is refused, and the old object stays. Nothing is ever deleted or overwritten.
- **Retries.** Transient errors surface as `Transient`. The retry policy is deferred to the adapters (S5).

## Commands

- **JDK.** All sbt commands used `JAVA_HOME=…/jdk-17.0.20.101-hotspot`, verified first with `java -version` (17.0.20.1).
- **Compile.** `storage/compile`: `[success]`.
- **Storage tests.** `storage/scalafmtAll storage/test`:
  - First run: 87 passed, 1 failed. The failure was the agent's own reflection test.
  - After the fix: 88 passed, 0 failed.
- **Full check.** `sbt -batch check` was logged to the scratchpad file `check-s1.log`. The agent confirmed beforehand that no other build was running.
  - Per-block results: 88/0, 304/0, 145/0 with 1 canceled (the known A7 test), 354/0, 79/0, 135/0.
  - 0 failed and exactly 1 canceled in total. The log ends with `markTestRun` and `[success]`, but the exit code was not observed.
- **Marker.** `--check` reported FRESH.

## Human decisions requested

1. **Deliberate-failure probe.** The agent applied seven temporary production mutations, then tried to run `sbt storage/test` on them. The auto-mode permission classifier denied that run ("Security Weaken"), and the agent did not work around the denial.
   - The mutations were:
     1. the scope gate always passes;
     2. the fake reports different content as Unchanged;
     3. the marker check is skipped;
     4. the stable key includes the scope;
     5. the run prefix drops the scope;
     6. the run-ID integrity check is removed;
     7. the target-marker scope comparison is disabled.
   - All files were restored byte for byte (checked with `cmp`), and the suite was green again.
   - So the claim that each test fails without its behaviour rests on test design only. No probe has been observed.
   - The human may approve a probe run or run it in the human's own shell. The orchestrator will not run it on the agent's behalf.
2. **Foreground `sbt check` rerun**, to get an observed exit code (see Orchestrator verification).
3. **Dependency proposal.** All versions were checked on Maven Central metadata on 2026-10-20.

   **AWS SDK for Java v2** (Apache-2.0), all pinned to one ledger value `awsSdk = "2.57.1"`. The SDK was released the same day.

   | Artifact | Scope | Use |
   |---|---|---|
   | `software.amazon.awssdk:s3` | Compile | S3 adapter |
   | `software.amazon.awssdk:dynamodb` | Compile | DynamoDB adapter |
   | `software.amazon.awssdk:s3vectors` | Compile | S3 Vectors adapter |
   | `software.amazon.awssdk:neptunedata` | Compile | Neptune `StartLoaderJob` and parameterized `ExecuteOpenCypherQuery` |
   | `software.amazon.awssdk:apache-client` | Runtime | HTTP client. Alternative: `url-connection-client`. |

   **Test scope:**

   | Artifact | Version | Licence | Notes |
   |---|---|---|---|
   | `org.testcontainers:testcontainers` | 2.0.5 | MIT | |
   | `org.testcontainers:testcontainers-localstack` | 2.0.5 | MIT | Whether LocalStack supports `If-None-Match` is **unverified**. |
   | `com.amazonaws:DynamoDBLocal` | 2.6.1 | DynamoDB Local License Agreement | **Custom, not OSI. Needs human review of the licence.** |

   - There is no verified local emulator for S3 Vectors or Neptune. Those adapters get fake-based contract tests plus the bounded AWS suite.
   - Not recommended: the neo4j Bolt driver. Its licence was not verified.
   - Integration tests carry the `scholarchain.RequiresAws` tag and run under an explicit profile (S5).
4. **Code constants instead of config.** The 64 MiB inline-body bound and the 4 MiB manifest cap are code constants. Optional config keys: `storage.max_object_bytes` and `storage.list_page_size`.

## Captured S3 service limits (aws-docs MCP, accessed 2026-10-20)

- **Keys:** UTF-8, at most 1,024 bytes. https://docs.aws.amazon.com/AmazonS3/latest/userguide/object-keys.html
- **ListObjectsV2:** at most 1,000 keys per page, returned in lexicographic UTF-8 order. https://docs.aws.amazon.com/AmazonS3/latest/API/API_ListObjectsV2.html
- **User metadata:** 2 KB in total, within an 8 KB PUT header. Keys are lowercase, and values should be US-ASCII. https://docs.aws.amazon.com/AmazonS3/latest/userguide/UsingMetadata.html
- **Single PUT:** up to 5 GB. https://docs.aws.amazon.com/AmazonS3/latest/userguide/upload-objects.html
- **Multipart:** up to 10,000 parts of 5 MiB to 5 GiB each. Multipart is advised from about 100 MB. The documented maximum object size is inconsistent across AWS pages (48.8 TiB vs 50 TB), so the port does not rely on it. https://docs.aws.amazon.com/AmazonS3/latest/userguide/qfacts.html
- **Conditional writes:** `If-None-Match: *` returns 412 if the object exists. With concurrent writers, the first to finish wins. A 409 is retryable. SigV4 is required. https://docs.aws.amazon.com/AmazonS3/latest/userguide/conditional-writes.html
  - Adapter mapping: on 412, call head and compare hashes; retry on 409; treat 503 as `Transient`.
- **Request rate:** at least 3,500 writes and 5,500 reads per second per prefix. Expect 503 Slow Down while S3 scales. https://docs.aws.amazon.com/AmazonS3/latest/userguide/optimizing-performance.html

## Observation for factory-engineer and the human

The auto-mode permission classifier denied a deliberate-failure probe run (`sbt storage/test` on temporarily mutated production code), with reason "Security Weaken". This is logged in the backlog.
