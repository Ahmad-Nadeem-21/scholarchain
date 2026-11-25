# Phase 7 D-13 item 4 / D-41 item 3: hadoop-engineer report, settings-reader `String.trim` hygiene

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run since `gate-s4.md`.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is the human's foreground run.

## Orchestrator verification (2026-10-29)

- **Scope.** `find .` for files newer than `gate-s4.md`, with the usual paths pruned. It lists exactly the 3 Hadoop files below, plus the orchestrator's own `close-checklist.md`, `human-gate-draft.md` and `decisions.md`.
- **JVMs.** Only the two pre-existing `java.exe` processes are running.

| File (`modules/hadoop/`) | sha256 |
|---|---|
| `src/main/scala/scholarchain/hadoop/common/Settings.scala` | `237dbc03b2ac2ad5f7546f80498c70c58f0af9da68482d73529976983f83d19e` (was `ac4551cb…`) |
| `src/test/scala/scholarchain/hadoop/common/SettingsHygieneSpec.scala` (new, 9 tests) | `acafd4b9574e76bf1c86e4cbf19017b583721642b7a452f63f71f82299b7f05a` |
| `src/test/scala/scholarchain/hadoop/common/SnapshotSettingSpec.scala` | `374add9358f04e7d5cc5dd1b0133e62f16295b41ada0e88e943da35688beb9a6` |

## Change

**Reuses core's `ConfigText`** (`clean`, `stripSpaces`, `escape`). `hadoop` already depends on `core`, so no rule is duplicated.
- **`str` and `optStr`.** They strip only surrounding U+0020. They reject control and format characters (TAB, BEL, LF, CR, VT, FF, NUL, U+0085, ZWSP, NBSP, RLO, BOM) with one error that names the key and shows the value escaped, as printable ASCII. A hygiene failure is not also reported as "missing".
- **`list` elements.** Spaces are stripped per element. The whole value has already passed `str`.
- **`posInt` and `posLong`.** ASCII digits 0-9 only (D-11 item 3).
  - Scala's `toIntOption` accepted Arabic-Indic and fullwidth digits and a leading `+`. Those are now rejected.
  - `0042` is still accepted as 42.
  - The message changed to an escaped value plus "written with ASCII digits 0-9". No test asserted the old text.
- **`runId`.** The malformed-value message is escaped.
- **`SnapshotSettingSpec`.** The BEL, ZWSP and RLO cases moved to a new reader-level test, because the reader now rejects them before the label pattern sees them.
- **Unchanged.** Output formats, counters, job keys and run identity.

## Tests and probe

- **Final run.** `hadoop/testOnly scholarchain.hadoop.*` plus `Test/compile`. It exited 0, with **149** passed: 139 before, plus 9 in `SettingsHygieneSpec` and 1 in `SnapshotSettingSpec`.
  - `hadoop/scalafmtCheck hadoop/Test/scalafmtCheck` succeeded, with exit 0 read via PIPESTATUS.
- **Probe.** `optStr` was reverted to `.map(_.trim)`. `SettingsHygieneSpec` then exited 1, with 1 failed ("optStr rejects them too..."). The restored sha256 is identical (`237dbc03…`).

## Open item (for the human)

Other `.trim`-based reads remain **outside `Settings.scala`**:

| Location | Read |
|---|---|
| `RunInputs.scala:79` | list split |
| `RunInputs.scala:93, :97` | snapshot and key=value reads |
| `SourceNormalizeJob.scala:97` | comma split |
| `DblpExtractJob.scala:86` | DTD path |
| `HadoopPipeline.scala:47, :96` | `.trim.isEmpty` presence checks |

`RunInputs` and `SourceNormalizeJob` feed inputs and run identity, and they still accept control characters. A follow-up for these, or a backlog item, is the human's choice.
