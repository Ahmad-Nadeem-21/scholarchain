# Phase 2 review report

`code-reviewer` final report on the Phase 2 build-and-skeleton diff (`agent-report.md`, reports 1-2),
before repair. Routed through the orchestrator; archived verbatim below except for the display
indentation the terminal added. See `repair-01.md` for the findings' disposition and the
focused re-review that followed.

## Verdict

APPROVE, no critical or major findings. Four minor findings and four nits raised; recommendation
was to fix findings 1-3 (and nit 8) before acceptance, which the human accepted — see `repair-01.md`.

## Report (verbatim)

build-engineer reports Phase 2 COMPLETE, and I checked the marker myself: `verify-tests-ran.sh --check`
prints FRESH and exits 0. code-reviewer is now reviewing the Phase 2 diff; that's the last gate
before you accept the phase.

**Fix during the run.** The first `sbt Test/compile` failed while loading the build: `markTestRun`
referenced `scalafmtSbtCheck` without its scope. build-engineer fixed that one line in
`build.sbt:271` to `(Compile / scalafmtSbtCheck).value` and reran everything from the start. No
other file changed, and `project/Versions.scala` was not touched.

1. `sbt Test/compile`: exit 0, confirmed running on Java 17 — see `commands.md` §2.
2. `sbt check` in the repo: exit 0 — see `commands.md` §3. Ran 0 tests because no module code
   exists yet.
3. A failing test leaves the marker untouched — demonstrated in a scratch copy outside the repo,
   because build-engineer may not add tests under `modules/**`. See `commands.md` §4.
4. Packaging: both exit 0 — see `commands.md` §5.

Everything the gate checks holds:
- **Module graph**: the edges match `CLAUDE.md` and there are no cycles. The test-only aggregate
  under `tests/` is allowed by the `CLAUDE.md` table.
- **Scopes**: Hadoop and Spark are `Provided`, ScalaTest is `Test`, logback is `Runtime`, and
  uPickle is the only JSON library.
- **Marker**: `markTestRun` can't run unless every check and module test passes, and its digest
  covers the same files the Stop hook watches.
- **Inputs**: the build reads no environment variables and contains no secrets or endpoints.
- **Dockerfile**: non-root user, percentage-based memory limits, and no default base image.
- **Ownership**: nothing was written outside build-engineer's files.

### Minor findings

| # | Finding | Owner |
|---|---|---|
| 1 | A test placed at the repo root (`./src/test/scala`) is compiled but never run, so a failing test there would still produce a fresh marker. | build-engineer |
| 2 | The marker covers every `*.scala` file in the repo, but `check` only compiles the eight sbt projects. A broken file in `tests/end-to-end`, `experiments/**`, `load-tests/**`, or `datasets/scripts/**` would still get a fresh marker. | build-engineer |
| 3 | `verifyBuildPins` only checks that a version string appears somewhere in the ledger, not that the dependency reads it from there. It also skips `dependencyOverrides` and `Test / libraryDependencies`. | build-engineer |
| 4 | The base image is pinned by tag only, and the pin check allows that. | build-engineer tightens the check; dependency-updater adds the digest |

### Nits (all build-engineer)

1. The marker digest is computed after the tests finish, so a file edited during the test run
   could be digested without being tested.
2. `plugins.sbt` finds the ledger relative to the working directory, so loading the build from
   another directory fails.
3. Tests tagged as needing AWS are skipped silently, with no count shown.
4. `.gitignore` doesn't cover `*.tfplan` plan files. (Nit 8 in the orchestrator's combined
   numbering used in `repair-01.md`.)

### Open risk (not blocking)

The Spark runtime on EMR: no EMR release has been chosen, and the build assumes the cluster
provides Spark 4.0 built for Scala 2.13. For infra-engineer and the human to settle before any
Phase 4 or 6 EMR run. As expected, empty directories will not survive a commit.

### Recommendation (from the report)

> Fix findings 1-3 before you accept the phase. 1 and 2 let the marker certify code that was
> never compiled or tested. 3 means the one-ledger gate is only partly enforced. All three are a
> single build-engineer work order, and nit 8 (`.gitignore` plan files) costs almost nothing to
> add. Finding 4 and the other nits can wait for a later phase, since the image digest needs
> separate work orders for build-engineer and dependency-updater.

## Human decision

Repair accepted over accept-as-is: findings 1-3 are not cosmetic — they're gaps in the project's
core guarantee that a fresh marker means every relevant source file actually passed. See
`repair-01.md` for the work order and outcome.
