# Repair 14: service-engineer, S-7 (D-C5 option A, step 4: services adopt the incarnation query ID)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** COMPLETE for services. No root `sbt check` and no full `crossModuleTests` were run.

## Results

| Run | Result |
|---|---|
| services/test with both scalafmt checks | 152 passed, 0 failed (was 148) |
| `crossModuleTests/Test/compile` | success, with 2 earlier unrelated warnings |
| `crossModuleTests/testOnly ServicesFaultPathsSpec` | 16 passed, 0 failed. **Both D-C5 tests pass, so D-C5 is closed at the API level.** |

0 CR bytes.

**Guard refusal.** A combined `cd && sed -i && cd && sbt` was refused as `unknown-cwd-target`. The agent then ran the `sed` alone with absolute paths, and the sbt run alone with a plain cd first. The orchestrator treats this as the plain form, the same as the S-4 precedent, not as a retry of a floor rule.

## Change

- **Jobs and the board** are keyed by the session ID, which stays the job ID.
- **Every API-visible `queryId`** is the `qi:` ID from the session record or the pipeline result.
- **Explain**, by path ID:
  - a legacy `qs:` ID gives 404, with no store call;
  - an ID that is not a valid `qi:` ID gives 400 VALIDATION_FAILED;
  - otherwise `lookupByQueryId` runs, and only Live with a matching principal succeeds.
- **10 example files are regenerated.** Their `evb:` bundle IDs and the hashes in `explain-completed` change, because those depend on the query ID.
- **New tests:**
  - queryId != jobId in every kind of response;
  - explain by `qi:` works;
  - explain by the session or a legacy ID gives the same 404 body as an unknown ID;
  - a forged `qi:` ID gives 404, and a cut or upper-cased one gives 400;
  - two incarnations explain to their own audits;
  - async and sync give equal answers on a fixed clock.

## Behaviour changes for the human

1. **`queryId` is null before the session begins.** It is null in the 202 for a new async run, the 202 when the sync wait elapses, a pending job view, and a job that failed with no session. The reason: `createdAt` is set in `begin` on a worker. The client gets the ID from the job status. The alternative needs the pipeline to expose `createdAt` before the response.
2. **Explain for an expired incarnation gives 404 instead of 410.** `QueryLookup.Expired` carries no principal, so a 410 would tell other principals the ID exists. This **changes the Phase 10 status mapping** ("410 EXPIRED; owner only") for explain. The jobs route keeps 410 for the owner. The alternative is S-8: storage's Expired carries the principal.
3. **A sync 409 found by `begin` omits `queryId`.** The async 409 includes it. The fix would be a post-hoc `QuerySessions.get`.
4. **Cost note.** Explain reads the audit before the principal check: one extra read for another principal. Nothing leaks.
5. **The jobs route** now gives 400 for a `qi:` ID, because it takes session IDs only.

## Likely `tests/**` breaks (from a grep, not run)

- ServicesLifecycleSpec, ServicesIdempotencySpec, ServicesIsolationSpec, ServicesAuthSpec and ServicesContractSpec: they equate queryId with the session ID, or build explain paths from the job ID.
- ServicesBoundsSpec:313 and ServicesInjectionSpec:238/:248: their legacy `qs:` explain expectations.
- ServicesRetentionDiagnosticSpec: the T-D5 diagnostic, to retire or invert.
