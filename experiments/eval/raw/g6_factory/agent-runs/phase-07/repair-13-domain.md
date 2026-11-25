# Phase 7 D-13 item 1, step 1: domain-engineer, core `InputSnapshot` type

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision.

**Status:** BLOCKED-ON orchestrator, by design. The full `sbt check` is deferred under D-12 item 1.

## Files

- New: `modules/core/src/main/scala/scholarchain/core/ids/InputSnapshot.scala`
- New: `modules/core/src/test/scala/scholarchain/core/InputSnapshotSpec.scala` (9 tests)
- Unchanged: RunInput, RunManifest, RunId derivation, wire formats, schema versions

## API (`scholarchain.core.ids`)

**`enum InputKind(val wire)`**

| Case | Wire string |
|---|---|
| `Works` | `works` |
| `Teams` | `teams` |
| `Pairs` | `pairs` |
| `OversizeTeams` | `oversize-teams` |
| `Venues` | `venues` |
| `Institutions` | `institutions` |
| `Topics` | `topics` |
| `ErDecisions` | `er-decisions` |

- The set is exactly Spark's `InputPaths.all` (`SparkJobSettings.scala:56-66`), as read from the code.
- `InputKind.parse` is exact and case-sensitive.
- There is no uPickle ReadWriter, so the type has no wire impact.

**`final case class InputSnapshot private (label, kind)`** with `rendered`.

**`object InputSnapshot`:**

| Member | Behaviour |
|---|---|
| `Separator = '#'` | |
| `render(label, kind)` | Exactly `s"$label#${kind.wire}"`. The label is not validated, so the output stays byte-identical to Spark. |
| `of(label, kind)` | The label must pass `SnapshotLabel.parse`. |
| `isValid(s)` | |
| `parse(s)` | Exactly one `#`. The label must be a plain label, so a set label is refused. The kind must be in the closed set. Errors are escaped, printable ASCII. |

Round-trip laws:
- `parse(render(l, k)) == of(l, k)`
- `parse(s).map(_.rendered) == Right(s)`

## Other `RunInput.snapshot` producers

- **Entity resolution** writes the plain `--snapshot` value, with no `#kind` (`ErCli.scala:61,74-81` → `ErRun.manifest` → `ErIo.scala:89`). It is checked only for presence. `InputSnapshot` does not accept this shape.
- **Hadoop** writes no `RunInput`. It uses its own `RunInputsRecord`.

## Commands

All commands use Temurin 17.0.20.1.

| Command | Exit | Result |
|---|---|---|
| `core/scalafmt core/Test/scalafmt` | 0 | `Reformatted 1 Scala sources` |
| `core/testOnly InputSnapshotSpec CodePointGuardSpec TestRegistrationSpec` + `core/scalafmtCheck core/Test/scalafmtCheck` | 0 | 14 run, 14 succeeded, 0 failed. Both scalafmtCheck tasks `[success]`. |

The 9 InputSnapshotSpec tests cover:
- the frozen kind set;
- byte equality of `render` with the interpolation, for every kind and 9 labels;
- both round-trip laws;
- exact case-sensitive kinds;
- rejection of malformed `#`, empty parts, unknown kinds (`profiles`, `candidates`), wrong-case kinds and set labels;
- rejection of non-ASCII, control and format characters in either part, built with `Character.toChars`;
- escaped, ASCII-only error messages.

## Orchestrator note

Storage's `S3RunLoader` loads only Spark-stage manifests, so the plain entity-resolution shape does not reach `InputSnapshot.parse` today.
- Moving entity resolution to `<label>#<kind>` would change entity-resolution run IDs.
- D-13 does not ask for that. It is left as a possible human decision, not in scope.
