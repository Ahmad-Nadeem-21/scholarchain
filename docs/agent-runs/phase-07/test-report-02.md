# Phase 7 repair round, step 2d: test-engineer (resumed run)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. Authority: `decisions.md` D-05, D-06 d.

**Interrupted first run.** The first 2d run ended on an API session limit before it wrote a report. Its background `sbt check` had finished and the marker was FRESH, but which items it completed was not recorded. A fresh test-engineer then inventoried every item, re-proved the probes, and reran the gate.

**Orchestrator verification (2026-10-19).** After the report, `verify-tests-ran.sh --check` printed FRESH (exit 0).

## Report (verbatim in substance)

- STATUS: COMPLETE. OWNER: test-engineer.
- All nine items were already present from the first run. Each was verified against the code. The resumed run made no net content change.

### Items

1. **Compile fixes.** Done. `maxPathQueries` = 100 and `maxInputFiles` = 10000 were added.
   - The optional tests are also in place: removing either key is refused; a v1 settings file is refused; a file relabelled as `spark-job-settings-v1` is refused.
2. **N2 (invisible characters).** Done. A grep scan over `tests` for invisible, format and control characters returned nothing (exit 1).
   - The pattern was confirmed against a scratch file with two planted characters: 2 hits.
   - A broader Python category scan found 0 invisible characters. The only hits were 10 combining marks inside visible Hebrew, Arabic and Devanagari words, which those tests compare on purpose.
   - Code-point equivalence against HEAD (decode `\u` escapes, ignore ASCII whitespace) was True for:
     - FinalSigmaFoldSpec (3 escapes)
     - TextNormV2AdversarialSpec (17)
     - UnicodeNormalizationSpec (15)
     - SparkKnownGraphAdversarialSpec (1)
3. **N3, contract half.** Done. `RunScopeConfigContractSpec.scala:194` drives `SparkAnalytics.runConfigured` with a counting `execute` that wraps `runChecked`.
   - Each case asserts five things: execute count 0, exit code 2, the error names the key, no output root, and no checkpoint directory.
   - Cases: 16 look-alikes plus `""` and `"Full"`, with one valid-scope control case. Stale comments were fixed.
   - **Probe, re-proven by this run.** `realSeam` was made to ignore the loaded values. `crossModuleTests/testOnly RunScopeConfigContractSpec` then gave EXIT=1, 6 passed and 2 failed:
     - "execute ran 1 time(s)", "exit code 0, not 2", "result does not name run.scope"
     - the `models.*` hidden-character case also reported output and checkpoints written
   - The probe was reverted, and a grep for `PROBE` finds nothing.
4. **N5.** Done. `SummaryConfigGoldenContractSpec.scala` builds an explicit settings-v2 `EffectiveConfig` and pins two values:
   - a 912-byte JSON literal;
   - its digest, `sha256:afb4bd85344e620473435a9514e18f042d013abf8707e394ea91ee3c3d26b9bb`. Python's `hashlib` gives the same value independently.

   The spec header states that changing this value re-versions every `sourceVersion` and needs a reviewed decision.
   - These do not move the value: runScope, the operational and manifest keys, `max_windows`, and unused bridge sampling.
   - Every logical value does move it.
5. **Phase 6 backlog.** Done.
   - n1: the Dataset `map{…}.reduce` form `k` was added, with a real-file injection test.
   - n2: a separate NIT-A test now derives the pinned-file sets from the spec's own notes, with a self-test.
   - n4: a mechanical `not an action:` rule covers 11 entries, with negative self-tests.
   - `runApproximateJob` is now in ForbiddenNames.
   - The import gap is unchanged (still accepted).
6. **Manifest expectations.** Done.
   - Pin comments updated: `SparkDriverSafetySpec` at about lines 810-822 and 1031-1041.
   - `SparkPipelineAdversarialSpec:1246-1284` covers, for all four manifests, `runScope` and `runScopeRule` with exact text.
   - The DynamoDB run record is checked for: key `{runId}` only, a `runScope` attribute, and `attribute_not_exists(runId)`.
   - `snapshotId` and `snapshotIdRule` must appear in s3vectors only and be absent from the other three manifests.
7. **New cross-module tests.** Done.
   - `maxInputFiles`: at the exact count the run proceeds; at count−1 it exits 2 with no output (`:1307`). There is also a per-run test across 18 part files (`:1349`).
   - `maxPathQueries`: at the exact count the run proceeds; at count−1 it exits 2 (`:1378`).
   - `checkAllValues` rejects a hidden character in `models.*`, from both env and file (`RunScopeConfigContractSpec:216`).
8. **Nothing weakened.** No test was weakened or deleted.

### Gate

`sbt check`: EXIT=0 in 2014 s. markTestRun wrote the marker. `--check` printed FRESH.

| Block | Passed | Failed | Notes |
|---|---|---|---|
| core | 288 | 0 | |
| entityResolution | 145 | 0 | 1 canceled, pre-existing: symlink environment |
| crossModuleTests | 354 | 0 | was 339; 36 suites |
| sparkAnalytics | 79 | 0 | |
| hadoop | 135 | 0 | |

TestRegistrationSpec: declared 352, registered 354. The difference comes from looped registrations, which are allowed.

### Guard

Two commands were refused, both documented over-blocks. Neither was retried as a variant:
- `wmic` (`windows-shell-denied`)
- a `sed` loop over a loop variable (`opaque-write-argument`)

### Risks

- `sbt check` now takes about 33.5 minutes.
- `tests/artifacts/` holds two empty untracked `spark-<uuid>` directories. These are unowned outputs. Suggested fix: a `.gitignore` entry (build-engineer), or pointing the Spark local directory at `tests/target`.
- The golden value pins the current construction.
