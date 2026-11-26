Phase 2 human gate decision

 1. What was reviewed

- The complete Phase 2 diff: .gitattributes, .gitignore, .scalafmt.conf, build.sbt,
  project/{build.properties,plugins.sbt,BuildPolicy.scala,Versions.scala}, and
  docker/services/Dockerfile.
- code-reviewer's first review (APPROVE, 4 minor findings, 4 nits) and its focused re-review of
  repair-01 (APPROVE, findings 1-3 and the .gitignore nit closed, 3 new non-blocking items
  raised: m1, n1, n2). Both in full in review-report.md and repair-01.md.
- sbt Test/compile and sbt check output, in-repo and in a scratch copy, including the
  failing-test/marker-untouched demonstration and the repair-01 eight-case failure matrix — all in
  commands.md.

 2. What was accepted or rejected, and why

Accepted, with known risk logged rather than closed to zero. Findings 1-3 (marker certifying
uncompiled/untested code; the pin check not covering dependencyOverrides/Test scope) were
fixed in repair-01 and independently re-verified by code-reviewer, not just self-reported.

m1, n1, n2 (from the repair-01 re-review), finding 4 (image digest pinned by tag only), and nits
5-7 (from the first review) are accepted as known risk, not fixed, because:
- m1 requires deliberately placing a hidden version override under project/src/main/scala/ to
  evade the pin scan — not a mistake that happens from ordinary development, unlike findings 1-3.
- That path doesn't exist in the repo yet (project/ currently has no src/ directory), so there
  is nothing to exploit today.
- n1/n2 are cosmetic (a log message, an over-broad file read), not correctness gaps in the marker.
- Finding 4 needs a separate dependency-updater work order (adding the digest to
  project/Versions.scala) and doesn't block anything in Phase 2 itself.

 3. Manual changes

None to the repo. The toolchain (Temurin JDK 17, sbt, Docker Desktop) was installed directly on
the human's machine by the human, not by any agent — the device bridge cannot install software
there.

4. Remaining risk

- m1, n1, n2 (repair-01 re-review) — see above.
- Finding 4 (image digest) and nits 5-7 from the first review — deferred to a later
  dependency-updater/build-engineer pass.
- Spark runtime on EMR: no release chosen yet. Stock EMR Spark targets Scala 2.12; this build's
  Scala 3 code needs a Scala 2.13 runtime. Must be settled before Phase 4 or 6.
- Guard over-blocks noted for factory-engineer: sys\.env in a search treated as a secret read;
  stat -c combined with reads refused as test-marker forgery; mkdir on a scratch .claude
  folder outside the repo refused as a constitutional-file write.
- For factory-engineer, informational (neither blocks Phase 2): the Stop hook doesn't watch
  *.java, so editing a Java source never makes .claude/.last-test-run stale; and NTFS
  junctions on Windows may be treated differently by the hook and by the build's source digest —
  unverified.
- Empty directories (modules/*/src/..., tests/*, datasets/*, etc.) won't survive the commit;
  each owner's first real file makes its directory permanent.

 5. Ratification statement

I ratify the Phase 2 changes on 2026-10-01 after reviewing the diff, both review reports, and the
command evidence. I confirm the session will be restarted before Phase 3.