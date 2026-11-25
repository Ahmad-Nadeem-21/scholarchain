# Agent report 41: domain-engineer, work order domain-c2 (Phase 15, change set 2: services.evaluation_enabled)

The orchestrator archived this final report from the subagent hand-back (lightly condensed).

Results label (M5): FIXTURE. STATUS: COMPLETE (work-order gates; sbt check not run). BLOCKED-ON OWNER: none.

Accessor for service-engineer: `cfg.services.evaluationEnabled: Boolean` (`cfg` = the ServicesConfig from `ServicesConfig.load/from/fromSystem`; `evaluationEnabled` is the new last field of `ServicesSettings`). Main passes `evaluationEnabled = cfg.services.evaluationEnabled`.

Files: created modules/core/src/test/scala/scholarchain/core/ServicesEvaluationConfigSpec.scala (7 tests). Modified Config.scala (`ConfigContract.ServicesEvaluationEnabledKey`, `Phase15ServicesKeys`; key in ReferenceValueAllowed; `Key("services.evaluation_enabled", "SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED", required=false, ...)` appended last after the 11 graph-load keys; `Phase15Keys` unchanged); ServicesConfig.scala (`ServicesSettings.evaluationEnabled` last field; `ProfileSettings.services` accepts exactly true/false, else ConfigError naming key and env var with no value echo; blank/unset false); reference-v1.yaml (`services.evaluation_enabled: false` after `stale_refresh_min_gap_ms`); test pins GraphLoadConfigSpec ("last 11" drops the new key first), ServicesConfigSpec (two "last key" assertions, legacy-keys test).

config_version stays 1 (D-05 item 2: additive, optional, reference default, no meaning change); `SupportedVersions == Set(1)`; legacy key count (53) and digest unchanged.

Commands (output seen by the agent): `sbt -batch -Dsbt.server.forcestart=true "core/scalafmt" "core/Test/scalafmt" "core/test" "core/scalafmtCheckAll" "core/Test/scalafmtCheck"`: exit 0; core/test Total 517, Suites 28, succeeded 517, failed 0; scalafmt tasks succeeded. First runs had 2 failures, fixed (a literal U+200B in the new test forbidden by CodePointGuardSpec, now built via `0x200b.toChar`; an over-strict no-echo check). `sbt -batch -Dsbt.server.forcestart=true "services/test"` (read-only): exit 0, 202/202. ServicesEvaluationConfigSpec covers name, env var, optional, appended last, ReferenceValueAllowed, version 1, reference text; default false; env true/false; file true with env override; rejection of TRUE, True, FALSE, yes, no, 1, 0, on, off, truee and a secret-shaped sentinel without echo; hidden-character rejection; other services settings unchanged. ConfigHygieneSpec and ConfigNoEchoSpec cover the key automatically.

Risks: `ServicesSettings` gained a positional field; the only constructor call is inside core (grep). Only the services profile reads the key.

Next: service-engineer wires Main + config-to-composition test; documentation-engineer adds SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED to docs/integration-contract.md; infra sets the env var only in experiment sessions after Main is wired; test-engineer contract addition optional.
