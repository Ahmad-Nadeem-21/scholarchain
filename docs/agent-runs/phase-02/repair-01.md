# Phase 2 repair record 01: close findings 1-3 and nit 8

Assembled by the orchestrator. No hidden model reasoning is stored.

## Trigger

`code-reviewer`'s Phase 2 review (`review-report.md`) approved the phase with no critical or
major findings, but recommended fixing three minor findings and one nit before acceptance:

> **Finding 1.** A test placed at the repo root (`./src/test/scala`) is compiled but never run,
> so a failing test there would still produce a fresh marker.
>
> **Finding 2.** The marker covers every `*.scala` file in the repo, but `check` only compiles the
> eight sbt projects. A broken file in `tests/end-to-end`, `experiments/**`, `load-tests/**`, or
> `datasets/scripts/**` would still get a fresh marker.
>
> **Finding 3.** `verifyBuildPins` only checks that a version string appears somewhere in the
> ledger, not that the dependency reads it from there. It also skips `dependencyOverrides` and
> `Test / libraryDependencies`.
>
> **Nit (`.gitignore`).** `.gitignore` doesn't cover `*.tfplan` plan files.

> **Recommendation:** Fix findings 1-3 before you accept the phase. 1 and 2 let the marker certify
> code that was never compiled or tested. 3 means the one-ledger gate is only partly enforced.
> ... Finding 4 and the other nits can wait for a later phase.

No `BLOCKED-ON` was involved — the trigger was a review recommendation, accepted by the human in
place of accepting Phase 2 as-is.

## Blocked agent and owning agent

- **Blocked:** none.
- **Owner of the repair:** `build-engineer`, which owns `build.sbt`, `project/BuildPolicy.scala`,
  and `.gitignore` (the three files findings 1-3 and the nit live in). Routing passed through the
  orchestrator; no subagent invoked another.

## Work order given to the owner

The human was given this instruction to relay to the orchestrator:

```text
Send build-engineer a repair work order for findings 1, 2, and 3 from code-reviewer's Phase 2
review, plus nit 8 (.gitignore should cover *.tfplan). Defer finding 4 and the remaining nits to
a later phase. After the fix, run sbt check again and send the diff back to code-reviewer for a
focused re-review of just these changes.
```

**Gap, noted rather than papered over:** the orchestrator's own restatement of what it sent
`build-engineer` ("I've sent build-engineer the repair for findings 1, 2 and 3, plus the
`.gitignore` entries for Terraform plan files" — `agent-report.md`, Report 3) matches this
instruction's intent and the two assumptions it records (on findings 1 and 2) match what the
instruction left open. The exact literal text handed to `build-engineer` itself was not captured
in this conversation — only the instruction given to the orchestrator and the orchestrator's own
paraphrase of having sent it. This is the same class of gap Phase 1's `repair-01.md` and this
phase's `agent-report.md` flag for agent report formats generally: recorded as a carried-forward
item, not a blocker.

## Owner's final report

`build-engineer`'s own native report text was not captured verbatim (see `agent-report.md`'s
report-format note). What is captured, in full, is `code-reviewer`'s focused re-review, which
itself describes exactly what `build-engineer` changed and the evidence for it — reproduced next,
since it is the authoritative record of the repair's content and is itself a form of independent
verification (code-reviewer re-ran the checks rather than taking a self-report at face value).

### code-reviewer, re-review of repair-01 (verbatim)

build-engineer reports repair-01 COMPLETE. I checked the marker myself and it is fresh
(`verify-tests-ran.sh --check` exits 0). code-reviewer is now running the focused re-review of
only these changes.

**What changed** (only `build.sbt`, `project/BuildPolicy.scala` and `.gitignore`;
`project/Versions.scala` was not touched):
- Finding 1, root tests never ran: the root project no longer has any source folders of its own.
  A test file placed under `./src/` is never compiled, and the new coverage check below fails
  `check` on it.
- Finding 2, marker covered uncompiled files: a new step, `verifySourceCoverage`, runs inside both
  `check` and `markTestRun`. It fails if any `*.scala` file is outside the projects `check`
  compiles, and names the files. `tests/end-to-end` was left unwired, so any Scala file there, or
  under `experiments/`, `load-tests/` or `datasets/`, fails `check` until its owner asks to wire it.
- Finding 3, weak pin check: the pin check now covers `dependencyOverrides` as well as
  dependencies, in every project and configuration. A new text scan rejects version-like string
  literals in `*.sbt` files and `project/*.scala` files. The only allowed one is `ThisBuild / version`.
- Nit 8: `.gitignore` now covers `*.tfplan`, `*.tfplan.json`, `tfplan` and `tfplan.json`.

**Test results** — see `commands.md` §6-7 for the full in-repo `sbt check` output and the
eight-case scratch-copy failure matrix (each case exits 1 and leaves the marker unchanged; one
passing-test control exits 0 and writes it).

**Limits it disclosed**
- Over-blocks: any string in a build file that starts with a digit is flagged, such as `"2g"` or
  `"8080"`.
- Gaps: `project/**` is exempt from the coverage check, including nested folders sbt doesn't
  compile; a version assembled entirely by string interpolation escapes the text scan, though it
  must still be a value in the ledger; reusing an unrelated ledger value as a version still passes.

Another guard over-block for factory-engineer: `mkdir` on a scratch `.claude` folder outside the
repo was refused as a constitutional-file write. build-engineer reran setup without that folder
and did not work around the block. This is in addition to the `stat -c` and `sys\.env` cases noted
earlier (`agent-report.md`, Report 1).

### code-reviewer, verdict (verbatim)

The focused re-review approved repair-01, with no critical or major findings. Findings 1-3 and the
`.gitignore` nit are closed. Every new check runs before `markTestRun` writes the marker, so any
failure leaves the marker untouched, and the reviewer found no way to write it after a failure.
Only build-engineer's three files changed; `project/Versions.scala` is the same as before. The
marker is still fresh, since nothing has changed since the last check.

**New items, none blocking (all for build-engineer):**
- **m1 (minor):** the version-literal scan only covers top-level `project/*.scala`. A Scala file
  under `project/src/main/scala/` is also compiled into the build, so it could hold a second,
  hidden set of versions without being caught. This reopens part of finding 3, though only for
  deliberate misuse. The fix is to scan all of `project/**` except `Versions.scala`.
- **n1:** the log line says "all N Scala/Java sources are checked", but only Scala files are
  actually checked for coverage.
- **n2:** the scan also reads `.sbt` files that sbt never loads, such as test fixtures, so it can
  over-block in another owner's tree.

**For factory-engineer to note:** the Stop hook ignores `*.java`, so editing a Java file doesn't
make the marker stale. On Windows, the hook and the build may treat NTFS junctions differently
(unverified).

**Workflow change from repair-01:** any Scala file added under `datasets/scripts/`,
`experiments/`, `load-tests/` or `docs/` now fails `sbt check` until build-engineer wires it into a
project. Expect `BLOCKED-ON build-engineer` from those owners if they add Scala.

**Carried forward:**
- Deferred from the first review: finding 4 (pin the image digest; tighten the check in
  `BuildPolicy.scala`, then dependency-updater adds the digest in `Versions.scala`) and nits 5-7.
- Human decision before Phase 4/6: which Spark runtime EMR will use.
- Guard over-blocks for factory-engineer: `sys\.env` treated as a secret read, `stat -c` combined
  with reads refused as test-marker forgery, and `mkdir` on a `.claude` folder outside the repo
  refused as a constitutional-file write.
- Empty directories won't survive the commit.

## Gate rerun evidence

`verify-tests-ran.sh --check` confirmed fresh by the orchestrator immediately after
`build-engineer` reported COMPLETE, and independently confirmed fresh again by `code-reviewer`
during the focused re-review (unchanged, since nothing had changed between the two checks). Full
`sbt check` output and the eight-case failure matrix: `commands.md` §6-7.

## Blocked-agent rerun

Not applicable — no agent was `BLOCKED-ON` by this repair. `build-engineer` ran once, in a fresh
context, per the work order.

## Outcome

**Resolved.** Findings 1-3 and the `.gitignore` nit are closed, confirmed by an independent
focused re-review, not by `build-engineer`'s self-report alone. Three new non-blocking items
(m1, n1, n2) were raised by the re-review itself and are carried forward as known risk rather than
triggering a repair-02, pending the human's decision below.

m1 is scoped by the reviewer to require **deliberate misuse** (a second, hidden version set
written into a Scala file under `project/src/main/scala/`, which `verifySourceCoverage` itself
does not reach) — a different risk class from findings 1-3, which could silently certify broken or
unpinned code with no malicious intent required. n1 and n2 are cosmetic/over-block issues, not
correctness gaps in the marker guarantee.

## Human decision pending

1. Accept Phase 2 now, logging m1, n1, n2, finding 4, and the remaining nits (5-7) as known risk
   in `human-gate.md` — the same way Phase 1 carried forward its own residual-risk list rather
   than closing every item before ratifying — **or** send m1 to `build-engineer` as repair-02
   first, since it does touch the one-ledger guarantee, even though the reviewer scoped it as a
   deliberate-misuse-only gap.
2. Commit `.gitattributes`, `.gitignore`, `.scalafmt.conf`, `build.sbt`,
   `project/{build.properties,plugins.sbt,BuildPolicy.scala,Versions.scala}`, and
   `docker/services/Dockerfile`, and record the hash in `commit.txt`.

`human-gate.md` and `commit.txt` are human-owned (per `docs/agent-runs/README.md`) and are not
written by this file.
