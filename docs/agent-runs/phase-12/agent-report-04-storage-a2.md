# Agent report 04: storage-engineer, A2 (DynamoDB SDK adapter)

Archived by the orchestrator from the agent's final report (2026-11-03). Condensed. No AWS call, credential read or network.

**STATUS:** BLOCKED-ON, for marker freshness only (the phase-end gate).

## Files (`modules/storage/`)
- **New main code** in `dynamodb/`:
  - `DynamoWire.scala`: a 5-method seam over `DynamoDbClient` (put, get, update, query, transactWrite). It has no delete, scan, batch or table-management call, and a test pins that.
  - `DynamoTranslation.scala`: pure request builders, Condition to expression, AttrValue mapping, transaction bounds, and the client-request token.
  - `DynamoErrors.scala`: the exception and cancellation-reason mapping.
  - `SdkDynamoStore.scala`: the adapter, plus `DynamoAdapters.fromConfig`, `retrying` and `check`.
- **Modified main code:**
  - `DynamoModel.scala`: a new optional trait `AtomicPairWrite.putPairIfAbsent`. `RetryingDynamoStore` implements it, returning `Right(false)` with nothing written when the inner store lacks the capability. The `DynamoStore` port itself is unchanged.
  - `EntityLinkCache.scala`: `record` tries the atomic pair first. On `Right(false)`, or when the store has no capability, it falls back to the two existing conditional puts. No message text changed.
- **Tests:**
  - `SdkDynamoStoreSpec` (28, stub wire);
  - `LiveDynamoConfig` and `LiveDynamoConfigSpec` (6);
  - `DynamoStoreLiveSpec` (`RequiresAws`, not run);
  - `EntityLinkCacheSpec` (+6).

## Results
- `sbt -batch storage/test storage/scalafmtCheck storage/Test/scalafmtCheck`: EXIT=0. 1198 succeeded, 0 failed: the baseline 1158 plus 40 additive tests. scalafmt `[success]`.
- `crossModuleTests/testOnly *AwsSdkConfinementContractSpec`: EXIT=0, 5 passed, 0 failed.
- An earlier run had 2 failures, both in the agent's own new tests (a raw U+202E caught by `SourceCodePointGuardSpec`, and a wrong table scope). Both were fixed and re-run green.
- D-10: no existing message, route or wire text changed.

## Design points
- **Expressions:** names (`#c0`) and values (`:c0`) only, so hostile names and values never reach the expression text (tested). `AttributeAtMost` becomes `#c0 <= :c0`. Empty value maps are omitted.
- **ALL_OLD** is requested on every conditional put and update and on the transaction Puts. A failed condition returns the old item as `ConditionFailed`, so lost-ack recognition is tested through `RetryingDynamoStore`.
- **QuerySession replace:** unchanged; it stays a conditional PutItem.
- **TransactWriteItems:**
  - Two Puts, each with `attribute_not_exists(<pk>)` and ALL_OLD.
  - A deterministic `ClientRequestToken` (`sc-` plus 32 hex characters), so a retry is the same transaction.
  - The 100-action and 4 MB bounds are checked.
  - Reasons: ConditionalCheckFailed gives `Right(false)`. TransactionConflict, throttling and InternalServerError are Transient, and a transient reason wins over a failed condition. Validation, unknown and empty reason lists are permanent.
- **RunPointer CAS:** not applicable here. It is a Neptune node write and moves to A4. The DynamoDB vector pointer uses the generic conditional update.
- **Errors:**
  - Messages carry the operation, the table, the exception class, the status and an escaped error code. Nothing else is echoed (tested with secrets in the message and the key).
  - Access denied maps to `InvalidArgument` "(access denied; permanent)", because `StorageError` has no AccessDenied case.
- **Config:** Region from `aws.region`, table names from `LedgerLayout`, and the timeout supplied by the caller. The default credential chain is resolved lazily. There is no endpoint override, because core has no key for one.
- **Retries:** SDK `doNotRetry()` (asserted `maxAttempts == 1`), so there is exactly one wire attempt per port call. `RetryingDynamoStore` (4 attempts) is the only retry layer. A6 must wrap the adapter once and add no further retry.
- **Live spec (not run):**
  - Every case is tagged `RequiresAws`, and it refuses without `SCHOLARCHAIN_LIVE_DYNAMO=1`.
  - The Region and the two table names come from the environment, and the table names must contain "test".
  - Each run uses a unique prefix. It leaves its items in place and deletes nothing.
  - Capabilities: `OversizeUpdateOrder`, plus `Costly` only with `SCHOLARCHAIN_LIVE_DYNAMO_COSTLY=1`.
  - It adds the QueryRef Q3 round trip and a live atomic-pair case.

## Live-check items (unverifiable without AWS)
1. How an oversize merged UpdateItem is reported (the mapping matches the substring "Item size"), and whether the condition is evaluated first (D-22 Q-A).
2. Whether `ConditionalCheckFailedException.item()` is populated by ALL_OLD on put, update and transaction reasons.
3. The literal cancellation-reason code strings.
4. Number round trips (`1.50` to `1.5`, 38 digits) and the Q3 QueryRef equality.
5. Query paging at 1 MB (a Costly case).
6. The TransactionConflict code string for a single item.

## Items for others
- **infra-engineer:**
  - two scratch test tables, both with names containing "test": `orders` (string pk and sk) and `flat` (string id). Not provisioned, so the live run is BLOCKED-ON infra.
  - TTL on them, or a human removal decision (escalation rule 2).
- **documentation-engineer:** contract 7.3 reads "TransactWriteItems only if the adapter adopts it". The permission is `dynamodb:PutItem` on the entity-link-cache table, which the loader role already lists. Not confirmed live.
- **build-engineer:** a live-test profile. The build's `-l` tag exclusion beats `-n`, so a live run today needs an sbt `set` command (documented in the spec's scaladoc).
- **domain-engineer:** core has no DynamoDB call-timeout key and no endpoint key. A6 can pass `services.request_timeout_ms`.
- **Orchestrator or human:** whether to add an `AccessDenied` case to `StorageError`. It would touch exhaustive matches in rag and services.
- **Suggested review focus:**
  - the atomic-pair fallback (`Right(false)`, then the two puts);
  - no-echo in `DynamoErrors`;
  - the one-wire-attempt guarantee;
  - the oversize mapping.
