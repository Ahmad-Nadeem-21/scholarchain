# Phase 16 v2: findings deferred to Phase 17 (assembled by the orchestrator)

The human decided on review-10, decision 3: "All other review-10 minors/nits deferred to Phase 17, routed to owners." This file lists them by owner. None of them blocks `sbt check`. Sources: `review-report-10.md`, and `review-report-09.md` for the nits the human did not route in that round.

## From review-10 (P16-V2-R4)

| # | Owner | Finding |
|---|---|---|
| 2 | service-engineer | `OfflineRetrievalServiceMain.scala:130`: `OfflineRuntime.retry` is never read, and `:521` hardcodes `RetryPolicy.Default`. This leaves a dead seam for retry tests. |
| 3 | test-engineer | The offline main is not covered by `readOnlyViolations` (`ServicesRouteBoundaryContractSpec.scala:629-636`), although it imports `storage.aws.VectorAdapters`. Recorded as a limitation in `docs/limitations.md` (P16-V2-D3). |
| 4 | service-engineer | The "retries included" test (`OfflineRetrievalServiceMainSpec.scala:525`) injects no transient failure. The refusal assertion in `AwsWiringOfflineVectorPortSpec.scala:134-145` is true by construction. No test covers the `guard.failed()` path (`AwsWiring.scala:212-213`). |
| 5a | rag-engineer | `PortsRequest.settings` (`OfflinePorts.scala:96`) and `OfflinePorts.fused` (`:84`) expose internal types through the public aliases. This contradicts `OfflineRetrievalApi.scala:14-15`. |
| 5b | test-engineer | `ServicesRouteBoundaryContractSpec` checks imports only, so a fully qualified `scholarchain.rag.offline.X` in services would pass. |
| 6 | service-engineer | Stale scaladoc reference to `ExecutorVectorQueryPort.open` at `OfflineRetrievalServiceMain.scala:210`. |
| 7 | rag-engineer | `OfflineRetrievalApiSpec.scala:34-37` checks that the accessors exist, not what they return. |
| 8 | storage-engineer | Services imports the `storage.cli` config types (`LocalLoadConfig`, `LocalLoadEvidence`, `LocalLoadSettings`). Review-10 rated this nit "allowed and justified, a long-term design point". |
| U1 | human / service-engineer | Unverified (review-10): whether services stderr logs land in committed evidence. |
| U2 | service-engineer | Unverified (review-10): whether the `OfflineRuntime.retry` dead seam predates P16-V2-SV3. |
| U3 | service-engineer | Unverified (review-11): whether S3 Vectors or SDK exception text, surfaced at `OfflineRetrievalServiceMain.scala:502,532` through `e.message.take(300)`, can contain the bucket name or an ARN at run time. |
| U4 | documentation-engineer | Unverified (review-11): `LoadSpend.loadKey` (`LoadSpend.scala:63`) writes `bucket=<name>` into spend-ledger lines. That is a provenance file, not a log line, and it is not named in the identifiers note. |

## From review-11 (P16-V2-R5)

| # | Owner | Finding |
|---|---|---|
| 1 | service-engineer (+ test-engineer for the storage mirror) | The lexical log-line rule (`LogLineSettingsRuleSpec.scala:29-43`, and `Phase13LoaderPinsContractSpec.scala:192-197`) misses four cases: a local variable holding the value, `+` concatenation, a method call after the field (`.vectorBucket.trim`), and middle lines of multi-line strings. |
| 2 | documentation-engineer | `docs/threat-model.md` section 6 (`:83-90`) duplicates the existing note at `:27` ("Identifiers in repository evidence (Phase 16 note)"). Merge the two, or cross-reference one from the other. |
| 3 | documentation-engineer | `docs/threat-model.md:85,88,89` cite `review-report-10.md` for the human's decisions, but that file holds no human decisions. They also number the all-modules decision as 3 when it was 1. "Two rules enforce this" overstates a lexical heuristic. |
| 4 | service-engineer | The assertion at `LogLineSettingsRuleSpec.scala:54,68` can never fail. Use `Files.isRegularFile` instead. |
| 5 | service-engineer | The `arn:aws:iam` exemption (`LogLineSettingsRuleSpec.scala:42`) is broad. Narrow it to the `CredentialRef.parse` construction. |

## From review-13 (P16-V2-R7)

The human deferred these on review-13 (decision 4). Findings 1 and 3 and the GetIndex resource masking (Q2) were routed to storage-engineer at the same time (P16-V2-S6).

| # | Owner | Finding |
|---|---|---|
| 2 | storage-engineer | `CauseChain.scala:57-58,67-68` misses some secrets. It does not redact JSON-quoted keys, `Authorization: Bearer …`, values under 40 characters, or the home directory in a different case or with escapes. |
| 4 | build-engineer | `BuildPolicy.scala:305-334` (`servicesJarProblems`) does not assert the SSO factory classes in the services jar. No build test checks that sso/ssooidc are on the Runtime classpath. |
| 5 | service-engineer | Resolved for the vector port by P16-V2-SV6: `failureText` now prints the head line and up to 5 cause lines (`OfflineRetrievalServiceMain.scala:~550`). The spend-ledger and pointer errors (`:441-442`, `:457`) still truncate, but they carry no cause chain. |
| 6 | storage-engineer | `AwsFailures.scala:115-116` classes an SSO-OIDC refresh that fails on an IOException as Transient (exit 6) and shows no cause. |
| 7 | storage-engineer | `QuotaLockSpec.scala:34-55`: the child helper writes no holder note, so reading the note across processes is untested. |
| 8 | storage-engineer | No loader-level test proves that `LocalVectorLoadMain` registers the bucket for redaction. |
| Q3 | storage-engineer | Unverified: parallel suites in one forked JVM may clear each other's `FailureRedaction` registrations. |

## From review-14 (P16-V2-R8)

Added 2026-11-30 after review-17 found these items missing. Commit a4d8d71 calls finding 1 "deferred to Phase 17".

| # | Sev | Owner | Finding |
|---|---|---|---|
| 1 | minor (identifier exposure) | storage-engineer | A GetIndex NotFound becomes `IndexMissing(ref.show)`: `vector index "scholarchain-dev-vectors-<12 digits>/<index>" does not exist` (`SdkVectorStore.scala:251`, `VectorIndexAdmin.scala:193`, `StorageError.scala:115-118`; same shape at `SdkVectorStore.scala:56,230`). The laptop loader reaches it through `LocalVectorLoadMain.scala:732`. The bucket name and account ID are not masked. |
| 2 | minor | service-engineer | `OfflineRetrievalServiceMainSpec.scala:196-201`: `Env.runtime` uses the real `enableForLaptopMain`, so the process-wide opt-in stays on for the rest of the services test JVM. Test results depend on suite order. |
| 3 | minor | storage-engineer | The same opt-in leak exists in the storage test JVM. Tests that run `LocalVectorLoadMain.execute` enable it, and only `CauseChainSpec` resets it (`CauseChain.scala:28-41`). |
| 4 | nit | storage-engineer | The no-echo test calls `AwsFailures.text` directly instead of going through a real non-laptop adapter (`CauseChainSpec.scala:46-62`). |
| 5 | nit | storage-engineer | `SdkObjectStore.scala:53` still prints `no such bucket "<real bucket>"`. |
| 6 | nit | storage-engineer | The comment at `LoaderCommon.scala:283-284` still says "5 levels of 300 characters" (the limit is now 1000). |
| 7 | nit | service-engineer (or test-engineer pin) | The `" || cause: "` separator is duplicated at `OfflineRetrievalServiceMain.scala:489`. |
| Q-a | unverified | storage-engineer | Whether the real-provider test isolates the SSO token cache. The SDK may resolve the home directory from `HOME` or `USERPROFILE` before `user.home`. |

## From review-16 (P16-V2-R10)

| # | Sev | Owner | Finding |
|---|---|---|---|
| 1 | minor | rag-engineer | The bridge can hang or fall out of step (`offline_retriever_bridge.py:111-126`): a stray print with no newline gets skipped together with the response, and `readline()` has no timeout. Fix: treat `{"ok"` found mid-line as a desync error, and add a per-response deadline. |
| 2 | minor | rag-engineer | `offline_retriever_bridge.py:80-81,121` never checks at run time that the logback XML exists. If it is missing, DEBUG output returns to stdout and is echoed to stderr unredacted. |
| 3 | minor (pre-existing; possible critical, see Q4) | service-engineer (+ build-engineer) | The services runtime ships no `logback.xml` (`build.sbt:288`, `docker/services/Dockerfile:34`). Logback's default sends DEBUG to stdout, which on ECS becomes CloudWatch: unbounded cost and request metadata. Fix before any redeploy: a services `src/main/resources/logback.xml` at INFO or WARN, plus a jar assertion in `verifyServicesAssembly`. Review-17 finding 10 confirms this. |
| Q4 | unverified, possible critical | service-engineer / build-engineer | Whether a commons-logging to SLF4J bridge on the services Runtime classpath routes the Apache HttpClient header DEBUG lines (`Authorization`, `X-Amz-Security-Token`) to logback. |
| n1 | nit | experiment-engineer | The exit-code docstring does not cover the change from 1 to 2 (`run_retrieval.py:37,181`). |
| n2 | nit | rag-engineer | The non-object branch can never be reached, and its test exercises the malformed-JSON path instead. |
| n3 | nit | rag-engineer | `test_the_old_failure_text_is_gone` duplicates `:138`. |
| n4 | nit | experiment-engineer | The whole-file `json.loads` error snippet shows the file head, not a window around `e.pos` (`run_retrieval.py:106`). |

## From review-17 (P16-V2-R11, the final pass): CODE findings

| # | Sev | Owner | Finding |
|---|---|---|---|
| 9 (code part) | minor | experiment-engineer | `run_retrieval.py:71-75` records only `git rev-parse HEAD`. It records no dirty flag and no per-file hashes. Fix: record `git status --porcelain` and hashes of the harness and bridge files. |
| 18 | nit | experiment-engineer | `freeze_p16v2_x8.py:25,43,182` hardcodes the local OS username and the bucket naming scheme, and the bucket name embeds the account ID. Read them at run time. |
| Q2 | open | human / deploy-engineer | The 9,862 vectors stay in S3 Vectors, which means idle storage cost (about USD 0.003 per month by the ledger estimate). Add this to the cleanup inventory. |

## Cleanup gaps found while adding the S3 Vectors to the inventory (P16-V2-I2, `scripts/cleanup-inventory.md` P-1)

| # | Owner | Finding |
|---|---|---|
| C1 | infra-engineer | `cleanup.sh inventory` and `report` have no S3 Vectors section: they neither list indexes nor count vectors. So a report cannot show that the 9,862 vectors were removed. The read policy already allows `s3vectors:ListIndexes` and `s3vectors:ListVectors` (`infra/terraform/bootstrap/main.tf:446-451`). |
| C2 | infra-engineer / human | There is no approved way to delete only the vectors and keep the indexes. The only route is the full destroy: `plan --mode full`, then `apply` (human-only). `empty-buckets` covers data-lake S3 buckets only (`scripts/cleanup.sh:19,363-380,655`). Not yet confirmed: whether the pinned provider (6.71.0) deletes a non-empty index on destroy. |
| C3 | orchestrator | Entry P-1 dates the human's keep-until-grading decision 2026-11-30, the UTC date the orchestrator passed. The human's local date, and the date of the ratification, is 2026-11-29. |

## Review-15 nits 8 and 10

Review-15 nit 8 (the `component-conflict` definition at `eval_g1_v2.py:166-167` is incomplete) and nit 10 (`gold-set-v2/manifest.yaml:623` names label locations other than `labels/`) were neither fixed in X6 nor recorded. They are deferred here, owner experiment-engineer. X6 fixed review-15 #5, #6, #7 and nit 9.

## From review-09 (P16-V2-R3), unverified observation

- `run_retrieval.py:156`: an error line records `aws_calls` as 0, even after an embedding call succeeded. The spend ledger is the authoritative count (experiment-engineer).

## Still open from review-09 (P16-V2-R3), not routed in that round

| # | Owner | Finding |
|---|---|---|
| 1 | documentation-engineer | `docs/limitations.md:273,284` cite stale line numbers (the current lines are `OfflineRetrievalServiceMain.scala:114` and `LocalGraphIndex.scala:163-164`). Re-check after the Phase 16 v2 edits. |
| 2 | rag-engineer | `offline-retrieval-v1.json:12`, `maxQueryVectorsCallsPerSession: 900`, and `OfflineModesAndSpendSpec.scala:193-196` are sized for three vector modes, but the plan is now 586. |
| 3 | rag-engineer | `OfflineModesAndSpendSpec.scala:147` and `LocalGraphIndex.scala:28` claim more than the scan checks. |
| 4 | storage-engineer, rag-engineer | The `LocalVectorLoadMain.scala:233-235` scaladoc says "should be least-privilege". The bridge docstring does not mention `-Dscholarchain.offline.newSpendLedger=true`. |

## Also open (human or factory)

- The factory-metrics note: the human recorded that the Phase 16 v2 change set was approved after per-module tests only, and that crossModuleTests was not run before review. The orchestrator's work orders asked only for per-module gates. That was corrected from P16-V2-S4 onward.
- The unit prices are unverified (`LoadPricing.RecordedUnverified.verifiedOn = None`). It is still unknown whether GetIndex calls are billed.
- The runtime `fused` mode is NOT EVALUATED in Experiment E (human decision on review-08).
