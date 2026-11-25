# Phase 7 S1 repair round, step 3 (D-12 Q2): spark-engineer adopts SnapshotLabel

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision.

**Status:** BLOCKED-ON orchestrator (deferred gate), human (contract decision below), and hadoop-engineer (Hadoop adoption).

## Change

- **`SparkJobSettings.scala:162`.** The non-blank check is replaced by `SnapshotLabel.parse(s.snapshot)`.
  - Errors are merged into the existing settings errors.
  - Exit code 2, raised before any output.
  - The error message is escaped.
- **`SparkJobSettings.scala:76-80`.** The scaladoc now says a plain label is required and a `+` set label is refused.
- **New test suite:** `modules/spark/src/test/scala/scholarchain/spark/SnapshotLabelSettingsSpec.scala` (4 tests).
  - **Accepted:** fixture labels and the 64-character boundary.
  - **Refused:** empty, blank, whitespace, control, format and non-ASCII characters (built with `Character.toChars`), leading punctuation, labels of 65+ characters, `a+b`, and null. The error must be exactly one escaped, ASCII-only message.
  - **Merged errors:** a bad label is reported together with other settings errors.
  - **Before output:** `runConfigured` never executes, exits 2, and writes no output or checkpoint.
- **Deliberate-failure check:**
  - With the old check restored, `SnapshotLabelSettingsSpec` reported 0 passed and 4 failed (exit 1).
  - After restoring the change, 54/54 passed across the five suites `SnapshotLabelSettingsSpec`, `LimitsSpec`, `RunScopeSpec`, `ContractSpec` and `PipelineSpec`. `scalafmtCheck` passed for main and test sources.

## Other snapshot flows checked

- `RunContext.scala:26` feeds `Provenance.snapshot`, the run-metrics `snapshot`, and the s3vectors `snapshotId`.
  - All of these carry `job.snapshot` unchanged, so the new check covers them.
- `Decoders.scala:156` forwards upstream data and needs no change.
- Every snapshot literal used in `tests/**` still passes the new rule.
- NIT-A: the `Vector(g, b, q).collect` pin (count 1) in `SparkJobSettings.scala` still matches, and no driver collection was added.

## Finding: storage now refuses every real Spark run

- **Spark side.** `InputDigests.scala:150` builds `RunInput(SourceType.Scholarchain, s"$snapshot#$kind", root, digest)`, for example `fixture-snap#works`. `SparkAnalytics.scala:151-159` writes these into `RunManifest.inputs`.
- **Storage side.** `S3RunLoader.scala:211` and `:241-243` run `SnapshotLabel.parseSet` on every `inputs.snapshot`. A `#` character is not allowed by `[A-Za-z0-9._-]`, so the load is rejected with `Invalid`.
- **Orchestrator confirmation (2026-10-20).** I re-read `InputDigests.scala:148-151` and `S3RunLoader.scala:238-245` read-only and confirmed both sides.
- **Why the storage tests missed it.** They use a hand-written fixture, which is the gap review m3 identified. No cross-module test exists yet.

### Options (none implemented)

| Option | Change | Run IDs | Cost |
|---|---|---|---|
| (a) | Spark changes the `RunInput.snapshot` shape, for example to the plain label, and moves the kind elsewhere. | **Changes** them (`RunId.of` hashes `i.snapshot`) and `summarySourceVersion`. | Likely needs a core contract change and golden-test re-baselining. |
| (b) | Storage validates this field differently. Either it checks only the part before `#`, or core defines a documented `<label>#<kind>` input-snapshot form. | **Unchanged.** | None to run identity. |
| (c) | Core adds a separate `kind` field to `RunInput`. | **Changes** them. | Schema-version change by domain-engineer. |

## Hadoop

`modules/hadoop/src/main/scala/scholarchain/hadoop/common/Settings.scala:71-75` still uses `IdSyntax.isVersionToken`. It differs from the core rule in two ways:
- it accepts an empty label;
- it echoes the value unescaped.

Fixing this needs hadoop-engineer.
