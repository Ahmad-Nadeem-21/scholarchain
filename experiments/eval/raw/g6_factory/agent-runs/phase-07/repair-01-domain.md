# Phase 7 repair round, step 2a: domain-engineer (N1 config value hygiene; NIT-3 core window cap)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. Authority: `decisions.md` D-06 a.

Orchestrator verification (2026-10-15):
- `verify-tests-ran.sh --check` printed FRESH (exit 0).
- The new changes are only under `modules/core/**`:
  - new `config/ConfigText.scala`
  - new `ConfigHygieneSpec.scala`
  - modified `YamlSubset.scala`, plus the files already modified in Step 1a.

## Report (verbatim in substance)

- STATUS: COMPLETE. OWNER: domain-engineer.
- **N1. Values are no longer trimmed.** Only leading and trailing U+0020 is stripped, in every layer (env, file, reference).
  - A value containing any of the following anywhere is a ConfigError that names the key and env var. The value appears in escaped form only.
    - Cc controls, including TAB, LF, CR, ESC, DEL and C1 such as U+0085
    - Cf format characters (U+00AD, U+200B-200F, bidi controls, U+2060-2064, U+FEFF, tag characters)
    - U+2028 and U+2029
    - Zs spaces other than U+0020 (U+00A0, U+2000-200A, U+3000, …)
    - unpaired surrogates
    - private-use characters
    - unassigned characters, including U+FFFE and U+FFFF
  - Rejection happens in the typed section readers. A new `Settings.checkAllValues` checks every key.
  - The loader still rejects env values that are blank or contain only control whitespace.
  - YamlSubset is stricter now. It strips only U+0020 and keeps U+0085, U+2028, U+2029 and CR inside values.
  - Docs corrected: `Config.scala` (runScope, loader and contract docs) and `Enums.scala` (RunScope).
- **NIT-3, core part.** New key `graph.max_windows` (env `SCHOLARCHAIN_GRAPH_MAX_WINDOWS`).
  - Reference default 64. The valid range for the cap is [1, 1024], where the ceiling is `ConfigContract.MaxWindowsCeiling`.
  - `Settings.graph` rejects more windows than the cap, with a single error keyed `graph.windows`.
  - `GraphSettings` gains `maxWindows`.
  - `config_version` stays at 1 (D-05).
- **Tests.** 16 in ConfigHygieneSpec, all written with `\u` escapes:
  - every rejected class, from env and from file, for several keys, leading, trailing and inner
  - every contract key rejects U+200B
  - escaping of rejected values
  - valid values are unaffected
  - window cap: 64 is accepted and 65 rejected; the cap can be set from env and from file; the cap's own validation
  - `ConfigSpec` was updated for the new field and the new default.
  - No separate deliberate-failure probe was run. The claim that these tests fail without the change rests on the earlier behaviour: trim used to accept `\u001Ffull`, and the cap key did not exist.
- **Commands.**
  - targeted testOnly: 46/0.
  - `sbt check`: EXIT=0 in 1734 s. Blocks: 288/0, 145/0 with 1 canceled (pre-existing symlink environment), 70/0, 135/0, 339/0. markTestRun wrote the marker.
  - `--check`: FRESH.
  - One command that combined `sed` with the hook path was refused by the guard (`constitutional-file-write`). It was split, not worked around.
- **Assumptions.**
  - U+0020 trimming is kept, so existing configs still load.
  - Rejection happens in the section readers, not the loader. The reason is that `tests/contracts/RunScopeConfigContractSpec` asserts that the loader returns Right for look-alike values.
  - Comments are not checked.
  - The cap default is 64 and the ceiling 1024.
- **Risks.**
  - The UNASSIGNED class depends on the JDK's Unicode tables.
  - Consumers that skip `checkAllValues` will not see hidden characters in keys they never read.
  - YAML parsing is stricter: a TAB before a trailing comment is now rejected. No fixture is affected.
- **For spark-engineer.**
  - Accessors: `GraphSettings.maxWindows`, `ConfigContract.MaxWindowsKey` and `ConfigContract.MaxWindowsCeiling`, `Settings.checkAllValues`.
  - Recommendations:
    - call `checkAllValues` in `EffectiveConfig.of`
    - record the cap in `operationalJson`, not in the run digest
- **For test-engineer.** The comment at `RunScopeConfigContractSpec.scala:44-45` about `String.trim` now describes the old behaviour.
- **Open for human override.** The 64 default, the 1024 ceiling, keeping U+0020 trimming, and leaving comments unchecked.
