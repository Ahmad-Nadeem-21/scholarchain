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
