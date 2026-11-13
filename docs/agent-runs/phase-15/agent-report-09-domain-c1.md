# Agent report 09: domain-engineer, work order domain-c1 (Phase 15, change set 1)

The orchestrator archived this final report from the subagent hand-back (lightly condensed).

Results label (M5): all FIXTURE (synthetic config values; no REAL-DATA; no AWS).

STATUS: BLOCKED-ON. BLOCKED-ON OWNER: human (gate 1). Nothing else blocks.

## Summary
The 11 `storage.graph_load_*` keys are in the core configuration contract and reference-v1.yaml, with names, defaults and bounds exactly as in the work-order table and matching storage's `GraphLoadKeys`. core/test and storage/test pass.

## Files created (modules/core)
src/main/scala/scholarchain/core/config/GraphLoadConfig.scala (`GraphLoadContract`, `GraphLoadSettings`, `GraphLoadConfig.read(ConfigValues): Either[Vector[ConfigError], GraphLoadSettings]`); src/test/scala/scholarchain/core/GraphLoadConfigSpec.scala (7 tests)

## Files modified (modules/core)
src/main/scala/scholarchain/core/config/Config.scala (`ConfigContract.Phase15Keys`, 11 keys appended last as optional; `ReferenceValueAllowed` includes 10, `reduced_window` stays null); src/main/resources/scholarchain/config/reference-v1.yaml (11 keys in the `storage:` block); src/test/scala/scholarchain/core/ServicesConfigSpec.scala (three "last key"/"legacy keys keep their place" assertions account for the appended keys); src/test/scala/scholarchain/core/ConfigHygieneSpec.scala (`GraphLoadConfig.read` added to the sections list).

## Keys (env var = SCHOLARCHAIN_ + key upper-cased, dots to underscores)
records_per_job 100000 [1000,1000000]; rows_per_file 100000 [1000,1000000]; parallelism MEDIUM {LOW,MEDIUM,HIGH}; job_timeout_base_seconds 600 [60,7200]; job_timeout_seconds_per_thousand_records 6 [0,600]; poll_interval_millis 5000 [1000,60000]; inventory auto {auto,full,lazy}; verify_batches true; scope full {full,reduced}; reduced_window null (= latest window), YYYY-YYYY, only with scope=reduced; inmemory_row_limit 200000 [0,100000000]. All prefixed `storage.graph_load_`.

Validation: errors collected, each names the key and env var, never echoes the value; words exact and case-sensitive; integers ASCII digits; reduced_window checked for shape, start <= end, and scope=reduced (scope check skipped when scope itself is invalid).

## Decision: no config_version bump
config_version stays 1 per the existing rule (D-05 item 2, applied in Phases 9, 10, 12, 13): additive keys with reference default or null, no change of meaning. Existing v1 files and environments stay valid. Pinned by tests: legacy key digest and count (53) unchanged, new keys appended last, `SupportedVersions == Set(1)`.

## Storage wiring
No storage change needed: storage reads via `ConfigValues.get`; `GraphLoadTuning.resolve` takes flags, then ConfigValues, then defaults. `ConfigLoader.load` merges only declared keys, so storage could not see these until now. Storage still re-validates the same bounds (no cross-module equality test). Intentional difference: core also rejects a reversed reduced window; storage checks shape only. Storage's comment above `GraphLoadKeys` ("NOT in the core configuration contract yet") is now stale (storage-engineer).

## Tests run (output seen; exit codes not captured, counts read from piped output)
- `sbt -batch -Dsbt.server.forcestart=true "core/test"`: first run 508 succeeded, 2 failed (an error message echoing "2010"; hygiene sections list missing the new reader), both fixed. Final: total 510, succeeded 510, failed 0, canceled 0, ignored 0, pending 0, 27 suites.
- `sbt -batch -Dsbt.server.forcestart=true "storage/test"`: total 1579, succeeded 1579, failed 0, 101 suites.
- GraphLoadConfigSpec covers names and env vars; optional/appended/version 1; defaults; env override of every key and file/env precedence; min, max, min+1, max-1 per integer key and rejection outside; non-ASCII/decimal/exponent/hex rejected; exact word sets; blank env value is an error; reduced_window rules with no echo; a v1 file setting the keys loads, an unknown sibling key still refused.

## Gate status
Contract tests (core) PASS 510/510; storage wiring PASS 1579/1579; sbt check NOT RUN; code review pending.

## Handoff
- documentation-engineer: add the 11 env vars to docs/integration-contract.md.
- infra-engineer: no Terraform environment required (reference defaults non-null for 10 keys); the loader task may set the vars or pass flags (flags win).
- storage-engineer: update the stale `GraphLoadKeys` comment.
- tests/contracts does not pin the total key count (Phase13LoaderPinsContractSpec unaffected).
