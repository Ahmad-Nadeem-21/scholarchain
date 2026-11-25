# Agent report 20: service-engineer, 14-S3 and 14-S3-V (ShellSpec log-hygiene race, review m1)

The orchestrator archived this from two agent reports on 2026-11-09. It is condensed.

**STATUS:** COMPLETE (14-S3-V). 14-S3 wrote the fix but could not run sbt, so it reported `BLOCKED-ON`:
- every sbt launch failed with `ServerAlreadyBootingException ... \\.\pipe\sbt-load-620054672136029237_lock, error 5`, across about 12 attempts;
- `java.exe` PIDs 29968 (started 00:49:58) and 31724 (started 00:57:15) were holding the sbt boot lock;
- both had exited by 01:37, and the sbt lock was free.

A fresh service-engineer session (14-S3-V) then verified the fix.

## Change (test only; no production change)
- **`TestKit.scala`:** `RecordingLog.entriesSnapshot` copies the entries under the same lock `access` takes. `awaitEntries(ready, timeoutMillis = 5000)` polls that locked snapshot.
- **`ShellSpec.scala`:**
  - the "logs hold IDs and numbers, and no secret, header, question or key" test waits for the alice/200 and 401/UNAUTHORIZED entries, asserts on the snapshot, and runs the hygiene checks on `rig.log.text` after the wait;
  - the "metrics are Prometheus text" test re-scrapes `/metrics` for up to 5 s until `status="401"} 1` appears, then runs the original assertions unchanged.
- No assertion was weakened. The production ordering (`ApiServer.scala:152-155`: respond, then log) is unchanged. Changing it remains a recommendation only.

## Verification (14-S3-V; the fix compiled unchanged)
- `services/testOnly scholarchain.services.ShellSpec`, three runs: **21/21, 21/21, 21/21**.
- `services/test`: 183 passed, 0 failed. `services/Test/scalafmtCheck` passes.
- Contracts (D-10): 226 passed, 0 failed.
- **Risk:** a 5 s wait can still time out on a heavily loaded machine. The test then fails on its assertion instead of hanging.
