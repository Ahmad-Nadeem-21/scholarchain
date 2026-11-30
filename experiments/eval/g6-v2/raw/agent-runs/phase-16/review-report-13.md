# Phase 16 v2: code-reviewer pass on the SSO runtime dependencies and the loader's lock and error cause (P16-V2-R7), assembled by the orchestrator

## Trigger

Vector load attempt 1 failed before any AWS spend. `LocalVectorLoadMain` exited 5 at the first GetIndex with `SdkClientException`, "client-side" (`.ops/vector-load-v2-driver.out`). The exported storage Runtime classpath had no awssdk `sso` or `ssooidc` jars, so the Java SDK could not resolve the SSO profile `scholarchain`.

The human ordered:

- build-engineer adds the two jars in Runtime scope through the ledger.
- storage-engineer confirms that a stale `titan-quota.lock` cannot block the next run.
- storage-engineer makes the loader print the credential-provider cause.

## Changes

**build-engineer, P16-V2-B3.**

- `build.sbt:151-152` adds `awsSso` and `awsSsoOidc` at `Versions.awsSdk` (2.55.8), `% Runtime`, in storage (`:246-247`) and services (`:285-286`).
- Both exported classpaths contain `sso-2.55.8.jar` and `ssooidc-2.55.8.jar`. All 40 awssdk jars are 2.55.8, and there are no awssdk evictions.

| Gate | Result |
|---|---|
| storage | 1831/0 |
| services | 230/0 |
| crossModuleTests | 1960/0 |
| verifyServicesAssembly | OK |

**storage-engineer, P16-V2-S5.**

- `QuotaLock` uses an OS region lock on byte 0, which the OS releases on process exit. A stale lock file never blocks a later run. New child-JVM `halt` test.
- The Busy message is clarified.
- New `CauseChain`/`FailureRedaction`: a client-side `SdkClientException` now prints its cause chain, up to 5 levels of at most 300 characters each, with redaction.

| Gate | Result |
|---|---|
| storage | 1831/0 |
| services | 230/230 on rerun; the first run had one async 503 timing flake |
| crossModuleTests | 1960/0 |

## Verdict

**APPROVE** (critical 0, major 0, minor 4, nit 4).

Confirmed:

- Runtime scope only, with no Compile leak and no hardcoded version.
- QuotaLock is correct on process exit, including Windows: the note is read positionally from byte 1, and NIO opens files with share-read/write.
- The `Phase13LoaderPinsContractSpec` log-line rule is respected.
- `FailureRedaction` is thread-safe.

## Findings

| # | Sev | Owner | Finding |
|---|---|---|---|
| 1 | minor | storage-engineer | `CauseChain.scala:97` keeps the first 300 characters. The real credentials-chain message starts with a long provider-list `toString`, and the per-provider reason usually comes after it. The cut may hide the actual reason. The tests use short synthetic messages (`CauseChainSpec.scala:20-31`). Needs a head+tail cut and an offline test with a real `ProfileCredentialsProvider` over a temp SSO profile. |
| 2 | minor | storage-engineer | Redaction gaps (`CauseChain.scala:57-58,67-68`): JSON-quoted keys (`"accessToken":"…"`), `Authorization: Bearer …`, values under 40 characters, and case or escape variants of the home directory. |
| 3 | minor | storage-engineer (or human scope decision) | `AwsFailures.scala:115-118,129`: the cause chain is now attached for every adapter that uses `AwsFailures` (S3, S3 Vectors, SQS, Neptune, Secrets). That includes the services runtime on ECS, where nothing registers values and only the patterns protect. This weakens the store-error no-echo rule system-wide, beyond the human's loader-only order. The scaladoc at `:52-56` is now false. Suggested fix: an explicit opt-in that only laptop mains enable. |
| 4 | minor | build-engineer | `BuildPolicy.scala:305-334` (`servicesJarProblems`) does not assert the SSO factory classes in the services jar. No build test asserts that sso/ssooidc are on the Runtime classpath, so a later removal would pass every gate. |
| 5 | nit | service-engineer | `OfflineRetrievalServiceMain.scala:436-437,532` prints `e.message.take(300)`, so the chain appears inline and truncated. |
| 6 | nit | storage-engineer | `AwsFailures.scala:115-116`: an SSO-OIDC refresh that fails on an IOException is classed as Transient (exit 6, "rerun is safe") and shows no cause. That is misleading for an expired SSO session. |
| 7 | nit | storage-engineer | `QuotaLockSpec.scala:34-55`: the child helper writes no holder note, so reading the note across processes is not tested. |
| 8 | nit | storage-engineer | No loader-level test checks that `LocalVectorLoadMain.scala:393` registers the bucket for redaction. Deleting that line would pass every test. |

## Unverified and human questions

- **Q1 (live run).** Does the SDK resolve the `scholarchain` SSO profile (sso-session, token cache, OIDC refresh) with only these two jars added? If it still fails, do the cause lines show the provider's real reason (finding 1)?
- **Q2 (human decision).** The GetIndex head line prints the resource in clear (`AwsFailures.scala:124`), including `scholarchain-dev-vectors-<account id>`, while the cause lines redact it.
- **Q3.** Do parallel suites in one forked JVM clear each other's `FailureRedaction` registrations?
