# Incident 14-INC-01: S9 fixture load failed at the run loader (snappy native library)

| Field | Value |
|---|---|
| Incident ID | 14-INC-01 (Phase 14 decision D-15, `docs/agent-runs/phase-14/decisions.md:418`) |
| Environment | `dev` (Phase 14 smoke deploy) |
| Status | **RESOLVED** (2026-11-11). The fix shipped in commit `5e7f433` and the S9 rerun passed. See "Resolution and verification". Follow-ups F3 to F9 stay open. |
| Start time | 2026-11-10. The human gave no exact time. The first evidence is the run-loader task's log stream (see trace IDs). |
| End time | 2026-11-11, when the S9 rerun passed (prepared dir `fixture-load-dev-5e7f433d5682-20261111T042308Z`). The human gave no exact time of day. |
| Detection source | Operator. `scripts/run-bounded-pipeline.sh load-fixture-start` (S9) reported a non-zero loader exit. |
| User-visible impact | None for end users. This is a dev smoke deploy with no external consumers. The S9 fixture load (run loader, then the graph and vector loaders) cannot complete, so the Phase 14 smoke deploy is blocked. |
| Trace and run IDs | ECS one-off task `4ca659df…` (run loader; the full ID is in the human's evidence). Log group `/scholarchain/dev/bounded/loader`, stream prefix `run-loader`. |
| Diagnosed by | incident-responder (from the human's log evidence plus repository reads. No AWS calls were made.) |

## Timeline (2026-11-10)

1. `scripts/package.sh` pushed the services image tagged `5744d3b16d18…` (HEAD, a docs-only commit after the plan commit).
2. The task definitions reference tag `62623449db02…` (the plan commit). As a manual action outside the scripts, the human added that tag to the same image with ECR `put-image`. The new manifest digest is `f399…` (the manifest whitespace differs, the layers are the same). See side notes.
3. The fixture was uploaded (100 files).
4. S9 `load-fixture-start`. The run-loader task `4ca659df…` started with `--with-summary-texts`, read the run's `semantic/summaries` Parquet table, and failed at the first SNAPPY page:
   - `java.io.FileNotFoundException: /tmp/snappy-1.1.10-…-libsnappyjava.so (Permission denied)`
   - `Exception in thread "main" java.lang.UnsatisfiedLinkError: no snappyjava in java.library.path: /usr/java/packages/lib:/usr/lib64:/lib64:/lib:/usr/lib`
   - The container exit code was 1. The runbook expects 9 (`Unexpected`) for this class.
5. The incident was opened and diagnosed (this report).

Call path: `RunLoaderMain` -> `S3RunLoader.planTexts` -> `S3VectorsSummaryTexts.read` -> `ParquetGraphRowSource` -> `ParquetRowDecoder` -> parquet-mr record reader (`SnappyDecompressor` -> `org.xerial.snappy.Snappy` -> `SnappyLoader`).

## Evidence (repository, file:line)

- **`/tmp` is mounted in every task definition.** It is a task-storage bind volume with no host, EFS, or docker configuration:
  - api: `volume { name = "tmp" }` at `infra/terraform/modules/ecs/main.tf:114-116`, mount `/tmp` with `readOnly = false` at `main.tf:132-137`, `readonlyRootFilesystem = true` at `main.tf:124`.
  - embedding worker: `main.tf:244-246`, `main.tf:256-262`, `main.tf:254`.
  - loaders (graph, run, vector; `for_each`): `main.tf:365-367`, `main.tf:377-383`, `main.tf:375`. The entry point is `concat(["java"], var.loader_jvm_flags, ["-cp", "/app/app.jar", <main>])` at `main.tf:394`. The defaults are `variables.tf:214-218`, and they set no tmpdir or snappy property.
- **The image declares no volume and no writable directory.** `docker/services/Dockerfile`:
  - It creates uid/gid 10001 at lines 14-16, sets `WORKDIR /app` at line 18, and installs a root-owned 0444 jar at line 20.
  - It sets `USER 10001:10001` at line 22.
  - It has no `VOLUME`, no `mkdir`, no `chmod` or `chown` of `/tmp`, and no app-owned scratch directory.
  - The base image is `eclipse-temurin:17.0.16_8-jre-noble` (`project/Versions.scala:46`). Its `/tmp` is normally 1777, but that does not matter once a bind volume covers it (see the root cause).
- **snappy-java extracts to `java.io.tmpdir` and the code sets no property.** This is stated at `modules/storage/src/main/scala/scholarchain/storage/tables/ParquetRowDecoder.scala:51-53` and `modules/storage/src/main/scala/scholarchain/storage/cli/AwsLoaderAdapters.scala:35-36`. Spark writes SNAPPY, and the decoder accepts only SNAPPY and UNCOMPRESSED (`ParquetRowDecoder.scala:60-61`).
- **Versions.** snappy-java is 1.1.10.12, aircompressor 2.0.3, and parquet 1.15.2 (`project/Versions.scala:39-43`). The AWS SDK HTTP client is apache-client (`Versions.scala:34`), which is pure Java with no native extraction.

## Root cause

**High confidence.** The cause is the mechanism. The exact Fargate permission semantics are recalled, not verified in this session.

1. The containers run with `readonlyRootFilesystem = true` as uid 10001. `/tmp` is the only writable path, and it is provided by a Fargate bind-mount task volume (`volume { name = "tmp" }`).
2. **Fargate bind-mount behavior (recalled from the AWS ECS developer guide, "Bind mounts", Fargate examples; unverified here, since incident-responder has no aws-docs grant):** a Fargate bind-mount volume is created owned by `root` with mode `0755`. To give it other ownership or permissions, the image must create the directory with those permissions **and declare it with a Dockerfile `VOLUME` instruction**. Fargate then copies the image path's contents and permissions into the volume. An existing image directory without `VOLUME` is not copied: the mount simply hides it.
3. The Dockerfile has no `VOLUME`, so `/tmp` in the running task is root-owned 0755.
   - uid 10001 cannot create files there. snappy-java's `SnappyLoader` fails to write `/tmp/snappy-1.1.10-…-libsnappyjava.so`, which is the `FileNotFoundException (Permission denied)`.
   - It then falls back to `System.loadLibrary("snappyjava")` on the default `java.library.path`. That fails with `UnsatisfiedLinkError`.
   - The empirical fact is that uid 10001 cannot write the mounted `/tmp`. That fact is consistent with point 2 and does not depend on it.
4. The fault is latent in the api and embedding-worker task definitions too, because they mount `/tmp` the same way. Only Parquet readers trigger it today (see "Other write paths").

Contributing factor: the docs at `ParquetRowDecoder.scala:51-53` and `AwsLoaderAdapters.scala:35-36` assume "on ECS the writable `/tmp`", but no test or control checks that assumption against the deployed image and task definition.

## Who reads Parquet / snappy at runtime

- **Run loader**, only with `--with-summary-texts`: `RunLoaderMain.scala:73-74,86`.
- **Graph loader**, always: `GraphLoaderMain.scala:98`.
- **Vector loader**, always: `VectorLoaderMain.scala:108`.
- All three go through `AwsLoaderAdapters.tableReader` -> `DeferredRowSource` -> `ParquetGraphRowSource` (`AwsLoaderAdapters.scala:86-116`).
- **api and embedding worker:** there are none. A grep of `modules/services/**/src/main/**` and `modules/rag/**/src/main/**` for `parquet`, `GraphRowSource`, `tableReader`, and `storage.tables` returns no matches. The api does not read Parquet. It still runs with the same root-owned `/tmp`, so any future tmpdir user there would fail the same way.

## Fix options evaluated

| Option | Works with a read-only root? | Covers all users? | Owners | Verdict |
|---|---|---|---|---|
| **(a1) Image declares `/tmp` as a volume with 1777:** `RUN chmod 1777 /tmp` before `USER`, plus `VOLUME ["/tmp"]` | Yes, if the Fargate copy-on-`VOLUME` semantics hold (point 2) | Yes. All four task definitions already mount `tmp` at `/tmp`, and the default `java.io.tmpdir` is `/tmp`. | build-engineer only (`docker/**`) | **Recommended** (smallest change, one owner, no Terraform) |
| (a2) App-owned scratch directory: `RUN mkdir -p /app/tmp && chown 10001:10001 /app/tmp && chmod 0700 /app/tmp` plus `VOLUME ["/app/tmp"]`, task-definition mounts moved to `/app/tmp`, and `-Djava.io.tmpdir=/app/tmp -Dorg.xerial.snappy.tempdir=/app/tmp` in `loader_jvm_flags` and in api/worker `JAVA_TOOL_OPTIONS` | Yes (same semantics) | Yes | build-engineer plus infra-engineer (`main.tf` mounts at 132-137, 256-262, 377-383; `variables.tf:214-218`; api/worker env) | Tighter privilege, but two owners and a Terraform plan and apply. Use it if security review rejects a 1777 directory. |
| (b) The `/tmp` mount itself | It is already present (above). Removing it breaks every write. Adding host or EFS configuration does not fix ownership on Fargate. | n/a | infra-engineer | Not a fix. The mount is correct. Its permissions are the defect. |
| (c1) snappy-java pure-Java mode (`org.xerial.snappy.purejava=true`) | Would need no tmp | Yes | storage-engineer or infra-engineer (property) | **Not recommended / unverified.** To my knowledge the pure-Java fallback was removed from snappy-java in the 1.1.9.x line, so 1.1.10.12 would ignore the property. A read-only listing of the jar was attempted to confirm this. `unzip -l` was refused by `guard-dangerous.sh` (rule `constitutional-file-write`, an over-block on a list-only command), and a Grep over the binary jar was inconclusive. Treat this as unverified. |
| (c2) parquet-mr with an aircompressor pure-Java Snappy | No native library | Yes | storage-engineer (code: a custom `CompressionCodecFactory` through `ParquetReadOptions.builder(...).withCodecFactory(...)` in `ParquetRowDecoder.scala:100`), possibly build-engineer and dependency-updater | Possible (aircompressor 2.0.3 is already on the classpath, `Versions.scala:42-43`). parquet-mr has no configuration switch for SNAPPY to aircompressor as far as known (unverified), so this means new code, tests, and review. Keep it as a follow-up hardening item, not the incident fix. |

### Recommendation

**Primary: build-engineer applies (a1)** in `docker/services/Dockerfile`, before line 22 (`USER 10001:10001`):

```dockerfile
RUN mkdir -p /tmp && chmod 1777 /tmp
VOLUME ["/tmp"]
```

- **Optional belt and braces:** infra-engineer adds `-Djava.io.tmpdir=/tmp` and `-Dorg.xerial.snappy.tempdir=/tmp` to `loader_jvm_flags` (`variables.tf:214-218`). This is not required, because both already default to `/tmp`.
- **Fallback if (a1) is rejected on security review or the Fargate copy semantics prove wrong:** (a2), with build-engineer and infra-engineer.

**Verification steps:**

1. build-engineer: `sbt check` and `sbt dockerLocal`. Locally, `docker run --rm --read-only --user 10001:10001 -v /tmp <image>` with a command that writes to `/tmp` (for example the run loader against a local fixture, or `java -XshowSettings:properties` plus a write probe). This exercises Docker's `VOLUME` copy, which is analogous to Fargate's but not identical.
2. The human: run `scripts/package.sh` at the fix commit, then plan and apply through `scripts/plan.sh` and `scripts/deploy.sh apply` (human-only). The task definitions must reference the **same** tag that was pushed (see the side notes).
3. deploy-engineer: rerun S9 `load-fixture-start`. The run loader must exit 0 with `summaryTexts=total:…`. Then the graph and vector loaders must exit 0, and `scripts/smoke-test.sh` must pass.
4. Optional evidence: the run-loader log contains no `snappy` or `UnsatisfiedLinkError` line.

## Exit-code gap (1 instead of 9)

- `LoaderRunner.guarded` catches only `NonFatal(e)` (`modules/storage/src/main/scala/scholarchain/storage/cli/LoaderCommon.scala:295-300`). `ParquetRowDecoder.decode` likewise catches `NonFatal` (`ParquetRowDecoder.scala:89-93`).
- `scala.util.control.NonFatal` treats `VirtualMachineError`, `ThreadDeath`, `InterruptedException`, `LinkageError`, and `ControlThrowable` as fatal. `UnsatisfiedLinkError` extends `LinkageError`, so it passes through both catches and out of `RunLoaderMain.main` (`RunLoaderMain.scala:34-37`).
- The JVM prints `Exception in thread "main"` and exits with status 1.
- Exit 1 is not in `LoaderExit.All` (`LoaderCommon.scala:53-77`), so `fx_exit_meaning` reports "unknown exit code" (`scripts/lib/fixture-load-lib.sh:46`).

**Proposed minimal fix (storage-engineer, `modules/storage/**`):**

- In `LoaderRunner.guarded`, add `case e: LinkageError =>` alongside `NonFatal`. It prints `unexpected failure (<SimpleClassName>)` only, never the message (the message carries paths), and returns `LoaderExit.Unexpected` (9).
- Do not catch `VirtualMachineError`. `-XX:+ExitOnOutOfMemoryError` must keep its behavior.
- Optionally, map `LinkageError` inside `ParquetRowDecoder.decode` to a distinct fixed refusal (for example "the SNAPPY codec could not be loaded"). If that becomes `StorageError.Invalid`, it would exit 5 (`Refused`), which is wrong for an environment fault. Keeping it at 9 is preferred.
- Add a feature test that injects a body throwing `UnsatisfiedLinkError` and expects exit 9 with the class name only.

**Scripts:** no change to the exit table is required (9 already exists, `fixture-load-lib.sh:44`). Optionally, infra-engineer could make `fx_exit_meaning 1` say "JVM uncaught error (not a loader exit code)" so that a future gap is self-describing. This is low priority.

## Other runtime write paths under the read-only root

| Writer | Path | Status after the fix |
|---|---|---|
| snappy-java native extraction | `java.io.tmpdir` (`/tmp`) or `org.xerial.snappy.tempdir` | The incident. Fixed by (a1) or (a2). |
| JVM `hsperfdata` | `/tmp/hsperfdata_<user>` | It fails silently today (the JVM only warns). Fixed by (a1). Harmless otherwise. `-XX:-UsePerfData` would remove it. |
| JVM fatal-error log and heap dump | Working directory `/app` (read-only) | `hs_err_pid*.log` cannot be written on a crash. No heap dump is configured. Consider `-XX:ErrorFile=/tmp/hs_err_%p.log` (infra-engineer, low priority). |
| parquet-mr | None. It uses an in-memory `BytesInputFile` and `PlainParquetConfiguration` (`ParquetRowDecoder.scala:33-35,100-101`), with no Hadoop FS and no local temp files. | OK |
| Hadoop `Configuration` | Not built on the loader path (`PlainParquetConfiguration`). Hadoop classes may still be on the classpath through parquet-hadoop. If any `Configuration` is later built, `hadoop.tmp.dir` defaults to `/tmp/hadoop-${user.name}`. | OK today. It would need `/tmp` writable, which (a1) gives. |
| AWS SDK v2 (apache-client) | No native extraction. Credential and profile files are read only. | OK |
| api and embedding worker | No Parquet. No `createTempFile` or `java.io.tmpdir` use in `modules/**/src/main/**` (grep). Unverified: what the HTTP server library does with large or multipart request bodies. | Latent: same root-owned `/tmp`. (a1) covers it. |

## Data-integrity assessment

- **No data damage.** The run loader failed during `planTexts`, while reading the Parquet table. That is before its first S3 conditional put of the summary texts, and before the DynamoDB step (`RunLoaderMain.scala:94-106`; S3 runs first and stops at the first refusal).
- The S3 manifest and metric writes in the same `S3RunLoader.load` call come before or after `planTexts`. This depends on `S3RunLoader`, which was not re-read here. In either case every write is an idempotent conditional put (`RunLoaderMain.scala:26-29`), so a rerun completes or skips them.
- The DynamoDB RunLedger was not written. The graph and vector loaders did not start, so no pointer moved.
- The uploaded fixture (100 files) is unaffected and can be reused.
- No destructive repair is needed. No escalation for data, security, or destructive action was required.

## Side notes (recorded, not fixed here)

1. **Image tag mismatch.**
   - The task definitions pin tag `62623449db026c677d76a29b49979a4d1f295da7` (the plan commit, `6262344`).
   - `scripts/package.sh` pushed `5744d3b16d18c467eb0fb0b86d47e3bb4e318a8a` (HEAD, `5744d3b`, a docs-only commit after the plan).
   - The human retagged through ECR `put-image`. That is a **manual action outside the approved scripts**, which must be disclosed in `docs/agent-runs/phase-14/human-gate.md` (escalation rule 8). It produced a new manifest digest `f399…` with identical layers.
   - Follow-up (infra-engineer): `package.sh` and the plan should agree on one SHA (for example, package at the plan commit, or plan after packaging), so that no manual retag is needed. The release record (deploy-engineer) should state both digests.
2. **Fixture already uploaded** (100 files). It can be reused for the rerun, so no re-upload is needed.
3. **Docker on Windows ECR login.** The `wincred` credential helper failed for the ECR login, and the human worked around it with `DOCKER_CONFIG=~/.docker-ecr`. Follow-up: infra-engineer documents or handles this in `scripts/package.sh`, and documentation-engineer adds it to the runbook. Credential material must stay out of the repository.
4. **Guard over-block observed during diagnosis.** `unzip -l <jar>` (a list-only command) was refused with rule `constitutional-file-write`, as "unzip extraction". Reported to factory-engineer. Not worked around.

## Follow-ups

| # | Item | Owner |
|---|---|---|
| F1 | Dockerfile: `chmod 1777 /tmp` plus `VOLUME ["/tmp"]` (a1). Fallback (a2) together with infra-engineer. | build-engineer |
| F2 | `LoaderRunner.guarded`: map `LinkageError` to exit 9 (class name only), with a feature test | storage-engineer |
| F3 | Optional: explicit `-Djava.io.tmpdir` and `-Dorg.xerial.snappy.tempdir` in `loader_jvm_flags`; `-XX:ErrorFile=/tmp/...`; align the package and plan SHAs; handle the ECR login on Windows | infra-engineer |
| F4 | **Preventive control:** a post-deploy smoke step that runs one loader against a tiny SNAPPY Parquet fixture (or a container write probe of `java.io.tmpdir` as uid 10001) in `scripts/smoke-test.sh` | infra-engineer (script), test-engineer (fixture or contract test) |
| F5 | **Preventive test:** a local image test that runs the image with `--read-only --user 10001:10001` and decodes a SNAPPY Parquet file | build-engineer (`docker/**` harness) or test-engineer (`tests/integration/**`) |
| F6 | Optional hardening: a pure-Java SNAPPY codec (aircompressor) through `withCodecFactory`, which removes the native dependency | storage-engineer (needs human approval if new dependencies are involved) |
| F7 | Runbook: the snappy and `/tmp` failure signature, exit 1 versus 9, and the ECR login workaround | documentation-engineer |
| F8 | Guard over-block on `unzip -l` | factory-engineer |
| F9 | Disclose the manual ECR `put-image` retag in the phase human gate | human |

## Recovery action

None taken. No rollback was requested or authorized. The fix is forward: a rebuilt image and a rerun of S9.

## Resolution and verification (2026-11-11)

Sources: facts the human reported on 2026-11-11, plus repository reads. No AWS calls were made in this close-out.

**Fix (commit `5e7f433d56822685fbf3f39ca40b0f7a2e4e34d7`, "Phase 14: 14-INC-01 snappy native lib writable tmpdir for loaders/api (D-15, D-16 gate green)"):**

- **F1 (build-engineer, 14-F1; `docs/agent-runs/phase-14/agent-report-26-build-f1.md`).** `docker/services/Dockerfile:27-28` adds `RUN mkdir -p /tmp && chown 10001:10001 /tmp && chmod 0700 /tmp` and `VOLUME ["/tmp"]` before `USER 10001:10001` (line 30). This differs from the recommended (a1): `/tmp` is owned by the runtime user with mode 0700, not 1777. That gives tighter privilege with the same single owner and no Terraform change.
- **F2 (storage-engineer, 14-F2; `docs/agent-runs/phase-14/agent-report-27-storage-f2.md`).** The loaders map `LinkageError` to exit 9 (`Unexpected`), which closes the exit-code gap (1 instead of 9).
- **Review:** 14-R7 APPROVE (`docs/agent-runs/phase-14/review-report-07-r7.md`).

**Gate:**

- `sbt -batch check` is green. A first `clean check` failed on the known QuerySpec 504 timing flake (decision D-16). That flake is not related to this incident.
- The test marker is FRESH.

**Deployment:**

- Image tag `5e7f433…`, digest `ba811864…`.
- Task definitions are at revision `:5`.

**S9 rerun: PASS**

- Prepared dir `fixture-load-dev-5e7f433d5682-20261111T042308Z`, bundle `b6917da3…`.
- Run loader exit 0 (64 s), graph loader exit 0 (125 s), vector loader exit 0 (64 s). Total 7 m 06 s.
- Upload skipped (100 identical objects). The fixture from the failed run was reused, which is consistent with the data-integrity assessment above.
- This confirms on Fargate what point 2 of the root cause only recalled: when the image declares the path with `VOLUME`, the image path's ownership and mode are copied into the bind volume. **Root-cause confidence is now confirmed.**

**Data integrity after the rerun:** all three loaders completed with exit 0 on the reused fixture. No destructive repair was performed or needed, and no escalation for data, security, or destructive action was required.

**Follow-ups still open** (see the Follow-ups table above; F1 and F2 are closed by `5e7f433`):

| # | Item | Owner |
|---|---|---|
| F3 | `-XX:ErrorFile=/tmp/hs_err_%p.log` (and the optional explicit tmpdir and snappy tempdir flags) | infra-engineer |
| F3 | Package-then-plan same-commit check, so that no manual retag is needed | infra-engineer |
| F4 | Smoke probe: one loader against a tiny SNAPPY Parquet fixture, or a tmpdir write probe as uid 10001 | infra-engineer (script), test-engineer (fixture) |
| F5 | Image test that decodes SNAPPY under `--read-only --user 10001:10001` | build-engineer or test-engineer |
| F6 | Optional pure-Java SNAPPY codec | storage-engineer |
| F7 | Runbook entry for the failure signature and the ECR login workaround | documentation-engineer |
| F8 | Guard over-block on `unzip -l` | factory-engineer |
| F9 | Disclose the manual ECR `put-image` retag in `docs/agent-runs/phase-14/human-gate.md` | human |
