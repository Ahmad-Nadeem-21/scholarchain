# Phase 7 D-13 item 3 (with Q-c): entity-resolution-engineer

Assembled by the orchestrator from the subagent's final report (model output, not a human decision).

**Status:** BLOCKED-ON orchestrator by design. The full `sbt check` gate is deferred (D-12 item 1).

## Changes

### `--snapshot` validation

- **`ErCli.scala`.** A new `snapshotOf` uses `SnapshotLabel.parse`. `load` calls it, and `Loaded.snapshot` carries the validated label.
  - All three CLIs (ResolveCli, QueueCli, GoldEvalCli) share this path.
  - An invalid label exits 1, the existing usage-error code, before any output is written. The message is escaped and printable ASCII.
  - `RunInput.snapshot` is unchanged (plain label), so ER run IDs do not change.
- **`QueueCli.scala`.** The manifest's snapshot now comes from the validated `l.snapshot`.
- **`Resolver.snapshotLabel` is not switched to `combine`.** It reads record provenance snapshots, which may hold non-plain labels that are accepted today. Switching would either add a failure path or change output. It can be revisited if core Provenance validation is tightened. This matches the call hadoop-engineer made for MatchFeatures.

### Q-c: literal invisible characters

- **`ErNormalizeSpec.scala`.** The literal at line 25 is now built from code points: `"Ze" + Zwsp + "ro" + Shy + "Width"`. A new assertion checks the exact code points, U+005A U+0065 U+200B U+0072 U+006F U+00AD U+0057 U+0069 U+0064 U+0074 U+0068. These match the pre-edit bytes (`git diff | cat -A`: E2 80 8B and C2 AD).
- **New `ErCodePointGuardSpec.scala`.** It rejects the same classes as core's guard, plus non-UTF-8 files, and reports each hit as `path:line:U+XXXX`.
  - It runs a classifier self-check.
  - It is non-vacuous: the walk must see 4 named files.
  - The pre-edit scan found only the two characters at line 25.
- **Guard probe.** A literal U+200B was planted at `ErNormalizeSpec.scala:121`. The guard then failed with `…ErNormalizeSpec.scala:121:U+200B` (1 passed, 1 failed). After restoring, the sha256 matches (`5845975672d6…e03c`) and `grep` finds no probe.

### New tests

- **New `SnapshotLabelCliSpec.scala` (6 tests).** It checks that valid labels are accepted, that 24 invalid forms are rejected, and that nothing is written before validation.
- **Existing data.** Every label in current ER fixtures, committed queue manifests and READMEs is `synthetic-sample`, which is valid.
- Nothing was written under `gold/labels/**`, `gold/queue/**` or `eval-results/**`.

## Commands

All runs used Temurin 17.0.20.1.

- **Final gate:** `entityResolution/testOnly ErCodePointGuardSpec SnapshotLabelCliSpec ErNormalizeSpec CliSpec NoLabelLeakageSpec Phase4SampleSpec`, plus `entityResolution/scalafmtCheck` and `entityResolution/Test/scalafmtCheck`.
  - sbt exited 0.
  - 43 run: 43 passed, 0 failed, 1 canceled. The cancel is the pre-existing A7 symlink case.
  - Both format checks passed.
- **Formatting fix along the way.** One `Test/scalafmtCheck` failure, on `SnapshotLabelCliSpec.scala`, was fixed with `scalafmtOnly`. The only change was a rewrapped doc comment.

## Policy

No policy change: `er-policy-v2`, with features, thresholds, prompt and model unchanged. The pinned sample tables still pass.
