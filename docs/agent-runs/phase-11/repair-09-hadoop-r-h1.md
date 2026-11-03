# Repair 09: hadoop-engineer, R-H1 (no settings error echoes a rejected value)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** COMPLETE for the hadoop gate. `sbt check` was not run.
- **Cause:** the orchestrator's probe found that `SettingsHygieneSpec:117` still pinned the old core echo that R-D2 removed.

## Files modified

- **`modules/hadoop/.../common/Settings.scala`:** Hadoop's own code also echoed values, in three places:
  - `posInt` ("got <escaped value>");
  - `posLong` (the same);
  - `runId` ("malformed run ID <escaped value>").

  The messages now give the key and the reason only. The scaladoc for `cleaned` is updated.
- **`modules/hadoop/.../common/SettingsHygieneSpec.scala`:**
  - The old test is replaced by "error messages name the key and the reason and never echo the rejected value".
  - A new feature test covers `posInt`, `posLong` and `runId`. It fails on the old code.

## Results

- `hadoop/test`: 150 passed, 0 failed, 20 suites. Before the repair: 148 passed, 1 failed.
- scalafmtCheck: success.
- Both touched files have 0 CR bytes.

## Notes

- **Other Hadoop "got" messages:** `TeamPairJob:206` and `BlockingJob:344` print numbers that were already parsed and validated. They are not raw settings values.
- **For domain-engineer:** the snapshot label error comes from core's `SnapshotLabel.parse`, which was not checked for an echo. This goes on the three-way review's focus list.
