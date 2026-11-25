# Phase 7 S1 repair round, step 1 (D-12 Q2): domain-engineer, shared snapshot-label rule

Assembled by the orchestrator from the subagent's final report (model output, not a human decision).

**Status.** BLOCKED-ON orchestrator, as designed. The full `sbt check` is deferred to the human's foreground gate (D-12 item 1).

## Files

- New: `modules/core/src/main/scala/scholarchain/core/ids/SnapshotLabel.scala`
- New: `modules/core/src/test/scala/scholarchain/core/SnapshotLabelSpec.scala`
- No other files were modified.

## API: `scholarchain.core.ids.SnapshotLabel`

- **Constants:**
  - `Pattern = "[A-Za-z0-9][A-Za-z0-9._-]{0,63}"`: full match, ASCII only. This is identical to Hadoop's current `IdSyntax.isVersionToken`, and a test proves the two agree.
  - `MaxLength = 64`
  - `SetSeparator = '+'`
  - `MaxSetMembers = 8`
- **Single labels:**
  - `isValid(s)` (false for null)
  - `parse(s): Either[String, String]`, which returns `Right(s)` unchanged on success. Error text is escaped with `ConfigText.escape`.
- **Label sets** (1 to 8 plain labels, strictly ascending, distinct, joined with `+`):
  - `isValidSet(s)` and `parseSet(s)`
  - `combine(labels)`, which sorts, deduplicates and joins with `+`. For two labels it equals the producers' existing `Vector(a, b).distinct.sorted.mkString("+")`.

## Producers checked

| Producer | Shape | Status |
|---|---|---|
| Hadoop `Settings.snapshot` | plain label | already passes the rule |
| Hadoop `MatchFeatures.snapshotLabel` | `a` or `a+b` | set label |
| Entity resolution `Resolver.snapshotLabel` | `a` or `a+b` | set label |
| Spark `SparkJobSettings.snapshot` | plain label | currently checked only for non-blank |
| Spark `InputDigests` RunInput | `label#kind` | not Provenance; out of scope |
| Entity resolution `ErCli` / `QueueCli` `--snapshot` | plain label | unchecked |
| Dataset manifest | `2026-09-01`, `dblp.xml.2026-09-01` | valid |
| Every fixture label found | various | valid |

## Provenance validation not tightened

`Validation.provenance` still requires only a non-blank snapshot. There are three reasons:

1. Set labels (`a+b`) are legitimate values.
2. Spark and the entity-resolution CLI currently accept any non-blank label, so existing records may hold labels the new rule rejects.
3. Narrowing the rule would need a schema-version bump.

The planned order is: producers adopt `parse` first, then Provenance is tightened to `isValidSet` as a separate, reviewed contract change (a later human decision).

## Adoption needed (each owner)

| Owner | Change | Status |
|---|---|---|
| hadoop-engineer | `Settings.scala:72-75` uses `SnapshotLabel.parse`. Acceptance is identical; only the error message changes (it becomes escaped). Optional: `MatchFeatures.snapshotLabel` uses `combine`. | |
| spark-engineer | `SparkJobSettings.scala:159` uses `SnapshotLabel.parse`. | |
| storage-engineer | Validate before writing S3 metadata: `parse` for the run label, `parseSet` for derived provenance labels. Never use a set label as a path segment. | |
| entity-resolution-engineer | `ErCli.scala:61` and `QueueCli` `--snapshot` use `parse`. Optional: `Resolver.snapshotLabel` uses `combine`. | Not named in D-12; human decision. |

## Commands

- JDK check: Temurin 17.0.20.1.
- Formatting: several scalafmt attempts failed (a formatting check, and a `scalafmtOnly` path-parse error). Running `core/scalafmt` and `core/Test/scalafmt` fixed both files.
- Final run: `core/scalafmtCheck core/Test/scalafmtCheck core/testOnly SnapshotLabelSpec CodePointGuardSpec TestRegistrationSpec` passed: 22 of 22 tests (17, 2 and 3), exit 0.

## Tests

The spec covers:
- valid inputs: every producer and fixture shape, a single character, and the 64-character limit;
- the equivalence corpus against `IdSyntax.isVersionToken`;
- rejection of empty input, null, leading punctuation, 65 characters or more, ASCII punctuation, and whitespace (including non-ASCII spaces);
- rejection of non-ASCII digits and letters, and of control, format, private-use, noncharacter and tag code points (all built with `Character.toChars`);
- rejection of a trailing LF or CRLF;
- escaped error messages;
- set rules and `combine`;
- the frozen wire examples.

## Orchestrator verification (2026-10-20)

- `git status` shows exactly the two new core files as untracked.
- This step added nothing new to `modules/spark`, `modules/storage`, `modules/hadoop`, `modules/entity-resolution` or `tests`. Files already modified there by earlier, already-reviewed Phase 7 steps are unchanged in status.
