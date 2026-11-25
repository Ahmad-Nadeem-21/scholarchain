# Phase 7 fix-round scoped re-review (D-09/D-10): code-reviewer

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision.

- **Attempts.** The first attempt stalled with no output ("no progress for 600s"). This report comes from the single retry.
- **Harness flag.** The harness marked the report as instruction-shaped, because it discusses `.claude/settings.json`, which was in review scope. It contained no directives.

**Verdict: APPROVE.** Critical 0, major 0, minor 0, nit 2.

## Verified

### Q1: numeric config values

- Every numeric reader in `Config.scala` checks an ASCII pattern before parsing:
  - `posInt` (:325-335)
  - `long` (:337-347)
  - `unit` (:349-360)
  - `parseVersion` (:187-189)
- No other numeric parse of unvalidated text remains. Windows, the port and `account_id` use ASCII `[0-9]` regexes, and there is no `\d`.
- `ConfigNumericSpec` covers 6 non-ASCII digit scripts plus a mixed value, for every key, through both env and file. ASCII positives are covered too.
- **Compatibility effect.** These are now rejected: `+64`, `+0.5`, `.5`, `5.`, `5e-1`, `0.5d`/`f`, `NaN`, hex, `--7`, `+1` as a version, and out-of-range values. Leading zeros are still accepted. No tracked config or fixture uses a rejected form.

### m1: code-point guard

- A Grep scan of `modules/core/src/test/**` and `modules/spark/src/test/**` for forbidden code points is clean.
- `CodePointGuardSpec`:
  - its classifier matches the stated classes and is independent of `ConfigText`;
  - it is not vacuous: it walks the whole tree including resources, uses strict UTF-8, finds itself, has a self-check, and the probe failed as expected;
  - the NFD fixture still holds its combining marks.

### m2: escaping

- `cannotRead` (:175-178), the `config_version` error (:213-220), the origin label (:206), YamlSubset (:41, :134) and all the extra paths escape their values.
- No raw interpolation remains. The interpolations that are left are regex-restricted keys, an ASCII-limited `v.head`, constants and parsed numbers.

### m3: run scope rule

- `Export.scala:144-149` contains the exact D-09 item 4 sentence. The doc (:124-127), `README.md:228-230` and `Enums.scala:178-181` are consistent with it.
- Two independent pins:
  - `RunScopeSpec.scala:202-209`
  - `SparkPipelineAdversarialSpec.scala:340-350`, with checks at :1127, :1128, :1262 and :1263, including absence checks
- No stale copy remains in `modules/**`, `tests/**` or `docs/` outside `agent-runs`.
- `LoadManifests.Version` v2 is acceptable (D-05).

### n1 and n2

- `RunScopeSpec.scala:113` and `AnchorSpec.scala:36/50` build their test strings from code points.
- `Enums.scala:166-169` names all four loaders.

### Q4

`.gitignore:28` contains `tests/artifacts/`.

### `.claude/settings.json`

- No `sbt --client` entry remains.
- The allow list, the deny list, and the PreToolUse, PostToolUse, Stop, SubagentStop, SessionStart and Notification hooks are structurally intact.

### Ownership

Each change is in its owner's tree, nothing is hardcoded, and the ceilings remain code constants (Q2).

## Findings (nits, optional)

| # | Where | Finding | Owner |
|---|---|---|---|
| 1 | `modules/spark/README.md:228` | The m3 sentence is pasted as one line over 120 characters. The surrounding text wraps at about 100. Re-wrap without changing words. | spark-engineer |
| 2 | `ConfigEscapeSpec.scala:54-62` vs `Config.scala:167` | The test calls `cannotRead` directly. A future inline raw message in `loadFromSystem` would not be caught. Optional: add a seam, or accept as is. | domain-engineer |

## Unverified questions

- **Q-a: are the fixture values preserved against HEAD?** The reviewer had no git access. **The orchestrator resolved this read-only** (2026-10-20) with `git diff HEAD -- …ResearcherAnchorSpec.scala …StableIdsSpec.scala …AnchorSpec.scala | cat -A`. All four rewritten fixtures produce the same code-point sequence as before:
  - `ResearcherAnchorSpec` `spaced`. Old bytes: C2A0 `Zoë\t` C2A0 `Ångström…l  0001` E28083. New: `Nbsp + "Zoë\t" + Nbsp + "Ångström…l  0001" + EmSpace`. Equal.
  - `ResearcherAnchorSpec` `"Pell" C2A0 "Ruskin 0002 "` becomes `"Pell" + Nbsp + "Ruskin 0002 "`. Equal.
  - `StableIdsSpec`: EFBFBF (U+FFFF) and F0908080 (U+10000) become `Character.toChars(0xffff)` and `Character.toChars(0x10000)`. Equal.
  - `AnchorSpec`: `" Pell" C2A0 " Ruskin 0002"` becomes `" Pell" + Nbsp + " Ruskin 0002"`. Equal. Only the doc comment changed, to `<nbsp>`.
- **Q-b: `RunScopeSpec.scala:191` loops over three targets, not dynamodb.** This predates the round and is out of scope. The adversarial spec covers all four.
- **Q-c: invisible characters in entity-resolution tests.** `modules/entity-resolution/src/test/scala/scholarchain/er/ErNormalizeSpec.scala:25` holds a literal U+200B and U+00AD. Same class as m1, but outside the core-only D-09 scope. Backlog candidate for entity-resolution-engineer (human decision).
