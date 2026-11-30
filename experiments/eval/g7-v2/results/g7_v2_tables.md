# Group 7: reproducibility, Phase 16 v2 additions

Frozen inputs: `experiments/eval/g7-v2/raw` (`SHA256SUMS`). `results/g7_repro` is unchanged.

## Full sbt check runs with failures (from the frozen excerpts)

| log | original sha256 (12) | test blocks | tests run/failed per block, in log order | failed (sum) | failed suites | sbt completed | sbt error |
|---|---|---|---|---|---|---|---|
| sbt-check-p16cs3.log | b5bfaae9cc02 | 8 | 517/0 172/0 225/0 1959/6 172/0 864/0 144/0 1823/0 | 6 | scholarchain.tests.contracts.Phase13LoaderPinsContractSpec, scholarchain.tests.contracts.ServicesRouteBoundaryContractSpec | Nov 27, 2026, 2:20:40 AM | [error] (crossModuleTests / Test / test) sbt.TestsFailedException: Tests unsuccessful |
| sbt-check-p16cs4.log | 430d32a9ae01 | 8 | 517/0 172/0 144/0 229/1 1960/0 868/0 1824/0 172/0 | 1 | scholarchain.services.QuerySpec | Nov 27, 2026, 9:49:07 PM | [error] (services / Test / test) sbt.TestsFailedException: Tests unsuccessful |
| sbt-check-p16cs4-r2.log | 9ecd8b44fbf9 | 8 | 517/0 172/0 144/0 868/0 1824/0 172/0 1960/0 229/1 | 1 | scholarchain.services.QuerySpec | Nov 28, 2026, 4:34:22 AM | [error] (services / Test / test) sbt.TestsFailedException: Tests unsuccessful |

Each block is one 'Total number of tests run' summary in the log. Blocks carry no module name in the log; the module is attributed by the failing suite names and the review reports.

## Incidents, causes and repairs

### G7-1: Full sbt check failed in crossModuleTests (2026-11-27)

- Evidence: .ops/sbt-check-p16cs3.log; cites: docs/agent-runs/phase-16/review-report-10.md (Trigger, Repairs, Reported counts)
- Measured: Phase13LoaderPinsContractSpec 3 failed tests (seven-mains pin, LocalVectorLoadMain direct System.out/exit, vectorBucket in log lines) and ServicesRouteBoundaryContractSpec 3 failed tests (justified-import list, rag.offline internals, executor type names): 6 failed in all.
- Cause: The change set was approved after per-module tests only; crossModuleTests was not in the orchestrator's work orders (factory note N-a).
- Repair: P16-V2-S4, R4, SV3, T1 (S4 routes exits through LoaderOut.terminate and removes the bucket from log lines; R4 adds the public rag.offline.api package; SV3 makes services import only that; T1 updates the pins with justifications and adds a planted control). Reported counts after repair: crossModuleTests 1960/1960, services 227, storage 1824, rag 868.
- Gate: repaired; review-10 APPROVE

### G7-2: QuerySpec '504 TIMEOUT ...' failure in two full sbt checks and an isolated run (FRAGILE, not a regression)

- Evidence: .ops/sbt-check-p16cs4.log and .ops/sbt-check-p16cs4-r2.log; cites: docs/agent-runs/phase-16/review-report-12.md; .ops/sbt-check-p16cs4.log:1553; .ops/sbt-check-p16cs4-r2.log:8252
- Measured: services: 229 run, 228 succeeded, 1 failed in both logs; failure line 'taken.await(10s) was false the server never took a deadline'; the failing test took 10 s (the await guard). In the r2 log every other module passed.
- Cause: Test fragility: the JDK HttpClient can hold back request headers until the first body chunk, and the test's body stream blocked on a latch the server releases after parsing headers (mechanism not confirmed in the JDK source). `git log 0833beb^..HEAD -- modules/services` shows only additive changes; no run-bisect was possible (git worktree refused for agents).
- Repair: P16-V2-SV5: test-only fix in QuerySpec.scala (raw-socket post: headers, await taken, advance the clock 400 ms, then body) plus a counter-test 'no 504 when the request deadline is not used up'. No production code changed; the assertions are unchanged. Verification: QuerySpec 5 x 15/15 (service-engineer) and 10 x 15/15 (test-engineer), services/test 3 x 230/230 each, crossModuleTests 1960/1960. Neither agent reproduced the original failure.
- Gate: repaired; review-12 APPROVE (the verdict FRAGILE is service-engineer's diagnosis)

### G7-3: SSO-classpath incident: vector load attempt 1 exit 5 at the first GetIndex

- Evidence: .ops/vector-load-v2-driver.out (redacted copy frozen); cites: docs/agent-runs/phase-16/review-report-13.md; docs/agent-runs/phase-16/review-report-14.md (decisions 1 to 4, P16-V2-S6/SV6/T3)
- Measured: `SdkClientException`, status none, code 'client-side', at the first S3 Vectors GetIndex on the first index (researcher-profile-v1-dev-bounded). Exit code 5 is recorded in review-report-13.md and the work order, not in the driver file. The failure came before any AWS spend (review-13; the ledger line shows recordedUsd=0.000000 and existing=false).
- Cause: The exported storage Runtime classpath had no awssdk sso or ssooidc jars, so the Java SDK could not resolve the SSO profile.
- Repair: P16-V2-B3 (build-engineer): awsSso and awsSsoOidc at Versions.awsSdk (2.55.8), % Runtime, in storage and services (build.sbt lines in raw/build-sbt-sso-lines.txt); P16-V2-S5 (storage-engineer): QuotaLock OS region lock (a stale titan-quota.lock cannot block the next run) and the client-side cause chain printed with redaction. Gates after repair: storage 1831/0, services 230/0 (first run one async 503 timing flake, rerun 230/230), crossModuleTests 1960/0, verifyServicesAssembly OK.
- Gate: repaired; review-13 APPROVE, review-14 APPROVE conditional on gates; attempt 2 is a live run in progress and is NOT frozen

### G7-4: Raw-evidence byte-exactness (SF: CRLF normalization could change committed evidence bytes)

- Evidence: scripts/verify-raw-evidence.sh, .gitattributes; cites: git commit 0833beb; docs/agent-runs/phase-16/review-report-04.md (verify-raw-evidence.sh verified)
- Measured: `.gitattributes` marks `**/raw/**` as `-text -eol` (last rules, so they override the text/eol rules above); scripts/verify-raw-evidence.sh runs `sha256sum -c` on every tracked SHA256SUMS* file in the file's own directory, optionally on a fresh clone (`--clone`, `--autocrlf-true`). A line-ending change in a committed blob shows up as FAILED.
- Cause: Committed raw evidence could be checked out with different bytes under core.autocrlf (found in change set 2).
- Repair: Commit 0833beb: .gitattributes rules, renormalization, the verify script. The new Phase 16 v2 raw directories are covered by the same rule (their path contains /raw/).
- Gate: repaired; review-04 APPROVE

## Current full sbt check

**PENDING** (placeholder, not edited). Log: `.ops/sbt-check-p16cs6.log` (still being written at freeze). Tests run: n/a. Failed: n/a. A new versioned file records the result after the run ends.
