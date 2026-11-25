# Phase 7 S1 repair round (D-12 Q2): hadoop-engineer adopts SnapshotLabel

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. STATUS is BLOCKED-ON orchestrator by design: the full `sbt check` waits for the human's foreground gate (D-12 item 1).

## Change

- **`modules/hadoop/src/main/scala/scholarchain/hadoop/common/Settings.scala`.** `SettingsReader.snapshot` now runs `if v.nonEmpty then SnapshotLabel.parse(v).left.foreach(m => fail(s"$key: $m"))`.
  - **Why the `nonEmpty` guard stays:** `str` already reports "required setting is missing" for an empty or unset key. Without the guard, that case would produce a second, redundant error.
  - **Acceptance:** identical to before, because `isVersionToken` and `SnapshotLabel.Pattern` accept the same set.
  - **Error message:** now `<key>: snapshot label must match <Pattern>, got <escaped value>`.
- **`MatchFeatures.snapshotLabel`:** NOT switched to `combine`.
  - `combine` returns Left for any label that is not plain, and for more than 8 members.
  - `MatchFeatures.snapshotLabel` takes `ref.snapshot` from input records, which may already be a set label or unvalidated.
  - Switching would therefore change output or make jobs fail. The current formula already equals `combine` for plain labels.
  - Adopting it would need a decision on how to handle a Left.
- **New test file:** `modules/hadoop/src/test/scala/scholarchain/hadoop/common/SnapshotSettingSpec.scala` (4 tests).
  - Valid labels are accepted unchanged.
  - Labels are trimmed, like every setting.
  - A missing label gives exactly one error.
  - Invalid labels are rejected with a message that contains the key and the pattern and is printable ASCII only. The invalid cases are:
    - 65 characters
    - a leading `-`
    - a space
    - `/`
    - Arabic-Indic and fullwidth digits
    - `é`
    - BEL in the middle of the label
    - ZWSP
    - RLO
    - a supplementary math digit
- **Unaffected:** no existing test asserted the old message, and no `tests/**` expectation breaks.

## Commands

- **JDK:** Temurin 17.0.20.1, verified first.
- **First targeted run:** `hadoop/testOnly scholarchain.hadoop.common.* scholarchain.hadoop.PipelineRerunSpec`, plus the format checks. 34 tests ran: 33 passed, 1 failed.
  - The failure was the agent's own test. `str`'s `String.trim` removed a trailing BEL, so the agent moved the BEL into the middle of the label.
- **Second run:** `SnapshotSettingSpec` passed 4/4, and `scalafmtCheck` reported `[success]` for main and test.
- **Exit codes:** not captured, because output was piped through `tail`. This is targeted evidence only; the human's foreground `sbt check` is the gate.

## Observation for the human

Hadoop's settings reader `str` trims with `String.trim`, which strips every character ≤ U+0020, including control characters, before validation. This is the same class of issue that D-09 N1 fixed in core config. Hadoop's own reader still behaves the old way.

**Backlog candidate:** hadoop-engineer aligns `str` with core's hygiene (strip U+0020 only, reject non-printables). Not in D-12.
