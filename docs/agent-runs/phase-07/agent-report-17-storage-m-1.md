# Phase 7 S3: storage-engineer review-report-12 follow-ups m-1, n-1, n-2

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator. The gate is deferred.

**Classifier note.** The harness reported that the server-side safety classifier was unavailable while this subagent ran. The orchestrator therefore verified the agent's actions itself (below).

## Orchestrator verification (2026-10-27)

**Scope, repository-wide.** I ran `find .` for files newer than `review-report-12-m1-m1.md`, pruning `.git`, `target`, `artifacts`, `node_modules`, `.bsp` and `.metals`, and excluding the orchestrator's own `decisions.md`. It lists exactly 4 files, all under `modules/storage/`:
- `README.md`
- `neptune/NeptuneRunLoader.scala`
- `dynamodb/GraphLastAttempt.scala`
- `NeptuneLoadLedgerSpec.scala`

No constitutional, build, `.claude` or other-owner file changed.

**Checksums.** The prefixes match the agent's final values:

| File | sha256 prefix |
|---|---|
| `README.md` | `8138cfeab065` |
| `NeptuneRunLoader.scala` | `867ab2fbc15a` |
| `GraphLastAttempt.scala` | `d7996c24f745` |
| `NeptuneLoadLedgerSpec.scala` | `fef9ce9fefb9` |

**Code read** (`NeptuneRunLoader.scala:412-425`):
- `if error.transient && appliedAsOwnWrite(t, next) then Right(PointerStep.AlreadyCurrent) else Left(error)`
- `appliedAsOwnWrite` is `t.currentPointer.exists(_.contains(next))` inside `try`. `NonFatal` gives `false`.
- `RunPointer` equality includes generation and `loadToken`, so only this load's own write matches.

**JVMs.** No `java.exe` is running.

## Change

**m-1.**
- After a *transient* advance failure, the loader reads the pointer back once. If it equals this load's `next`, the load returns `Right(AlreadyCurrent)`, and the ledger records LOADED with the pointer before and after.
- Otherwise the original error stands. The failure is recorded, and the pointer is recorded as Unknown if the read fails.

Deviations, both justified by the agent:
1. `next` stays a local variable in `advance` rather than a `LoadProgress` field.
2. The read-back runs only for transient errors. `StaleState` is a definite refusal. Reading back after every error added a third read and broke the M1 read-order test.

**Tests** (`NeptuneLoadLedgerSpec`):
- "m-1: an advance that applied but lost every acknowledgement is a success, LOADED"
- "m-1: an advance that was lost and not applied is still a recorded failure"
- "m-1: a failed read-back keeps the failure, with the pointer after it Unknown"

**n-1.** The `pointerStep` doc now covers the lost-ack case, the in-load retry, and the m-1 read-back.

**n-2.** The Q-b wording now says to compare `at` with the per-run items' timestamps.

## Gate (targeted)

The final run, `storage/clean storage/test storage/scalafmtCheck storage/Test/scalafmtCheck crossModuleTests/Test/compile`, gave EXIT=0 with 691 succeeded and 0 failed.

## Probe gap

The m-1 probe neutralised the read-back. Under it, 1 test failed (the "acks lost but applied" test), and the file was restored by sha256 (`95f29b9d…`).

That probe ran against the **pre-final** code, before the transient-only change and the scalafmt pass. The agent did not rerun it on the final code.

Per the D-17 probe protocol, the orchestrator dispatches a probe-only rerun on the final code before n-3.

## Probe-only rerun: not run, because the permission classifier is down (2026-10-27)

**What happened.** The probe-only storage-engineer run verified that `NeptuneRunLoader.scala` was at the final sha256 `867ab2fbc15a…`. All three `java -version` attempts were then rejected with "server-side auto mode classifier gave no verdict (error)". As the work order requires, the agent stopped before making any edit and did not work around the refusal. It reported that no file was changed.

**Orchestrator check.** The orchestrator's own `sha256sum` re-check hit the same classifier error, so it could not run. The agent's claim that nothing changed is therefore based on its tool log only: it made no Edit or Write call.

**Still outstanding:**
- **The m-1 probe on the final code.** The mutation is the one-line edit at line 412, changing it to `if false && error.transient && appliedAsOwnWrite(t, next)`. The expected result is that only "m-1: an advance that applied but lost every acknowledgement..." fails. Restore to `867ab2fb…` afterwards.
- **n-3 (test-engineer).**

## Probe-only rerun on the final code: done (D-36, 2026-10-27, auto mode off)

| State | sha256 of `NeptuneRunLoader.scala` | Result |
|---|---|---|
| before | `867ab2fbc15a537ee1c8b8069ef427353edcd16b475eb94169cfbdec98888dd2` | not run |
| mutated (line 412: `if false && error.transient && ...`) | `5f0d4a9917355f481ae5822c4f6cd02cbe37429f57f1cd8f205fed9fceb8ac16` | `NeptuneLoadLedgerSpec`: EXIT=1, 32 run, 31 passed, 1 failed |
| after restore | `867ab2fbc15a…88dd2` | `NeptuneLoadLedgerSpec` and `NeptuneRunPointerLoadSpec`: 64/64 passed, `[success]` |

**Mutated run.** The only failing test was "m-1: an advance that applied but lost every acknowledgement is a success, LOADED". The other two m-1 tests passed.

**Restored run.** The agent piped this run through `tail`, so the exit code it shows is `tail`'s. The run printed `[success]` and reported 0 failed.

**Orchestrator verification.**
- `sha256sum` after the run gives `867ab2fb…`, which matches.
- `find` lists only `NeptuneRunLoader.scala` as newer than D-36. Its timestamp changed during the mutate and restore; its content is unchanged.
- No `java.exe` remains, per the agent's final `tasklist`.

**Status.** The m-1 probe on the final code is closed.
