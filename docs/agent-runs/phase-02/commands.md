# Phase 2 deterministic command output

All commands below were run on the human architect's Windows machine (`Documents\scholarchain`),
either directly in PowerShell (toolchain verification) or by `build-engineer` inside the repo and a
scratch copy outside it (the failing-test/marker demonstrations, which may not be written under
`modules/**`, `tests/**`, or the root `src/`). Working directory is the repository root unless
noted. No secrets appear in any output below.

## 1. Toolchain verification (PowerShell, `C:\Users\konum`)

```text
$ docker info
Client:
 Version:    29.8.1
 Context:    desktop-linux
...
Server:
 Containers: 0
 Server Version: 29.8.1
 Storage Driver: overlay2
 OSType: linux
 Architecture: x86_64
 CPUs: 14
 Total Memory: 15.35GiB
 Name: docker-desktop
(Server section populated with no connection error — Docker Desktop engine running.)

$ java -version
openjdk version "17.0.20.1" 2026-08-18
OpenJDK Runtime Environment Temurin-17.0.20.1+1 (build 17.0.20.1+1)
OpenJDK 64-Bit Server VM Temurin-17.0.20.1+1 (build 17.0.20.1+1, mixed mode, sharing)

$ sbt --version
sbt runner version: 2.0.9

[info] sbt runner (sbt-the-batch-script) is a runner to run any declared version of sbt.
[info] Actual version of the sbt is declared using project\build.properties for each build.
```

Note: this PowerShell session's own `PATH`/`JAVA_HOME` still pointed at JDK 23 and had no `sbt`
on `PATH` afterward (stale environment predating the installs). `build-engineer` located both
tools by absolute path (`C:\Program Files\Eclipse Adoptium\jdk-17.0.20.101-hotspot`,
`C:\Program Files (x86)\sbt\bin`) and invoked `sbt` with `--java-home` pointing at Temurin 17,
rather than requiring a session restart.

## 2. `sbt Test/compile`, in-repo, Java 17 (pre-repair build)

```text
$ sbt Test/compile
[info] welcome to sbt 1.10.11 (Eclipse Adoptium Java 17.0.20.1)
[info] set current project to scholarchain (in build file:/C:/Users/konum/Documents/scholarchain/)
[info] ans: String = 17.0.20.1
[success] Total time: 25 s, completed Oct 1, 2026, 12:56:02 AM
```

Mid-run fix: the first attempt failed while loading the build (`markTestRun` referenced
`scalafmtSbtCheck` without its scope). `build-engineer` fixed `build.sbt:271` to
`(Compile / scalafmtSbtCheck).value` and reran from the start. No other file changed;
`project/Versions.scala` was not touched.

## 3. `sbt check`, in-repo (pre-repair build)

```text
$ sbt check
[info] scalafmt: Checking 2 Scala sources (C:\Users\konum\Documents\scholarchain)...
[info] verifyBuildPins: 11 dependencies pinned from the ledger
[info] markTestRun: all checks passed; wrote C:\Users\konum\Documents\scholarchain\.claude\.last-test-run
[success] Total time: 1 s, completed Oct 1, 2026, 12:56:28 AM
```

Ran 0 tests — no module code exists yet. Marker written:

```text
scholarchain-test-marker: 1
completed-utc: 2026-10-01T05:56:27Z
source-files: 5
source-digest-sha256: 1e50a077298cf6f6532f17dba89934a74e7c1335d7f7766723aa26c1da3a7b5a
```

## 4. Failing-test/marker demonstration, scratch copy outside the repo (pre-repair build)

Run in a scratch copy because `build-engineer` may not add test files under `modules/**`.

```text
# One passing test
$ sbt check
exit 0; marker written (sha256 a80b4478...f056, mtime 00:57:35.595989200)

# Added a failing test: MarkerDemoSpec asserting 1 == 2
$ sbt check
[info] MarkerDemoSpec:
[info] - deliberately fails *** FAILED *** (15 milliseconds)
[info] Tests: succeeded 1, failed 1, canceled 0, ignored 0, pending 0
[info] *** 1 TEST FAILED ***
[error] Failed tests:
[error]     MarkerDemoSpec
[error] (core / Test / test) sbt.TestsFailedException: Tests unsuccessful
EXIT=1
```

Format and pin checks passed; the failure came from the test itself. Scratch marker afterward:
same sha256 and mtime as before the failing run — no "markTestRun ... wrote" line appeared.
Repo marker (`.claude/.last-test-run`) was unaffected by the scratch-copy demo: sha256
`e48010a0...a61e`, mtime `00:56:27.950120400`.

## 5. Packaging and image build (pre-repair build)

```text
$ sbt packageJobs
exit 0 — built scholarchain-hadoop-0.1.0.jar, scholarchain-entity-resolution-0.1.0.jar,
scholarchain-spark-analytics-0.1.0.jar

$ sbt dockerLocal
exit 0 — built scholarchain-services:local from eclipse-temurin:17.0.16_8-jre-noble,
resolved digest sha256:88665729...199c6
```

Two expected warnings: an empty default for the base image (deliberate — a build without the
ledger value fails), and the container user ID 10001 being above the system range (cosmetic).
Nothing was pushed.

## 6. `sbt check`, in-repo, after repair-01 (findings 1-3 + nit 8)

```text
$ sbt check
[info] verifyBuildPins: 11 dependencies pinned from the ledger
[info] verifySourceCoverage: all 0 Scala/Java sources are checked
[info] markTestRun: all checks passed; wrote C:\Users\konum\Documents\scholarchain\.claude\.last-test-run
```

Exits 0; still runs 0 tests (no module code yet). `project/Versions.scala` was not touched by
repair-01; only `build.sbt`, `project/BuildPolicy.scala`, and `.gitignore` changed.

## 7. Repair-01 failure-case matrix, scratch copy outside the repo

One passing-test control exited 0 and wrote the marker. Each of the following exited 1 and left
the marker unchanged:

| Case | Error message |
|---|---|
| F1: failing test at the repo root | `./src/test/scala/RootFailSpec.scala is not compiled by sbt check` |
| F2: uncompiled file in `tests/end-to-end`, files in `experiments/` and `datasets/scripts/` | each file named as not compiled |
| F3: hard-coded `% "2.0.17"` | version-shaped literal `'2.0.17'` flagged |
| F3: `dependencyOverrides` with `9.9.9` | not in the ledger, plus the literal flagged |
| F3: hard-coded test dependency | literal flagged |
| F3, extra: version not taken from the ledger, in test config and overrides | not in the ledger |
| F3, extra: version built by string interpolation in a subproject `.sbt` file | literal flagged |
| Failing module test | `TestsFailedException` |

`verify-tests-ran.sh --check` was confirmed fresh (exit 0) both immediately after repair-01's
in-repo `sbt check` and again, unchanged, when code-reviewer's focused re-review checked it.
