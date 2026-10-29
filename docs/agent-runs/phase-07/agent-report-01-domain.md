# Phase 7 Step 1a: domain-engineer report (runScope config field)

Assembled by the orchestrator from the subagent's final report (model output, not a human decision).

Orchestrator verification (2026-10-15): `bash .claude/hooks/verify-tests-ran.sh --check` printed `FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.` (exit 0). `git status --short` showed changes only under `modules/core/**`:
- `modules/core/src/main/resources/scholarchain/config/reference-v1.yaml`
- `modules/core/src/main/scala/scholarchain/core/config/Config.scala`
- `modules/core/src/main/scala/scholarchain/core/model/Enums.scala`
- `modules/core/src/test/scala/scholarchain/core/ConfigSpec.scala`
- `modules/core/src/test/scala/scholarchain/core/EnumWireSpec.scala`

## Report (verbatim in substance)

- STATUS: COMPLETE
- OWNER: domain-engineer
- Summary:
  - New closed enum `scholarchain.core.model.RunScope { Bounded("bounded"), Full("full") }` with `given ReadWriter`, `parse` (exact: no trim, no case folding, no default) and `render`.
  - New config key `run.scope`, env `SCHOLARCHAIN_RUN_SCOPE`, required. The typed reader is `Settings.runScope(values): Either[Vector[ConfigError], RunScope]`.
  - The default `bounded` lives only in `reference-v1.yaml` (added to `ReferenceValueAllowed`).
  - Unknown, blank, null and wrong-case values are rejected.
- Commands:
  - The first `sbt check` gave EXIT=1 (scalafmt on Config.scala).
  - `core/scalafmt core/Test/scalafmt` reformatted it.
  - The second `sbt check` gave EXIT=0 in 803 s. Test blocks: 272/0 failed, 145/0 failed/1 canceled (pre-existing), 62/0, 328/0, 135/0. markTestRun wrote the marker.
  - `verify-tests-ran.sh --check` reported FRESH.
- New tests: 3 in EnumWireSpec, 5 in ConfigSpec, plus a reference-file assertion.
- Assumptions:
  - No `config_version` bump (additive key; it stays at 1). **Human decision requested: confirm or overrule.**
  - The loader trims whitespace for all keys, so `" full "` from env reads as `full`. Case is never folded.
  - An explicit `scope: null` in a deployment file is rejected.
- Risk: a deployment meant to be `full` that omits the key runs silently as `bounded` (the safe direction). Emitting the scope in the manifest makes it visible.
- Contract for spark-engineer: no existing Spark call site must change. Call `Settings.runScope` on the loaded `ConfigValues` and emit `runScope.wire`.
- Guard notes for factory-engineer, not worked around:
  - A heredoc containing the Scala text `(_.key)` was refused by rule `secret-read` (over-block).
  - A compound command was refused with `unknown-cwd-target`; it was split.
- NEXT GATE: code-reviewer (bundled into Step 1c), then spark-engineer Step 1b.
