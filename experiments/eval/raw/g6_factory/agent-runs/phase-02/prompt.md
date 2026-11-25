# Phase 2 work order

Verbatim from `docs/course-spec.md`, "Phase 2: create the build and repository skeleton" (work-order block).

```text
Use the build-engineer agent to create the ScholarChain sbt multi-project build and repository skeleton from scratch.

Required projects:
- core
- hadoop
- entityResolution
- sparkAnalytics
- storage
- rag
- services

Required principles:
- Scala 3 everywhere.
- Use Hadoop and Spark Java or DataFrame APIs where that avoids unsupported Scala binary assumptions.
- Pin every dependency and plugin version in a single version ledger.
- No floating or latest versions.
- Select one JSON library for the entire Scala codebase. Prefer uPickle unless a documented compatibility problem requires another choice.
- Select ScalaTest or MUnit and use it consistently.
- Keep Hadoop and Spark dependencies Provided when the runtime supplies them.
- Keep test-only libraries in Test scope.
- Keep logging implementation in Runtime scope.
- Use scalafmt with the Scala 3 dialect.
- Create a markTestRun task that updates .claude/.last-test-run only after tests pass.
- Define aliases: fmt, check, packageJobs, and dockerLocal.
- check must run format checking, compilation, tests, contract tests that do not need AWS, and markTestRun.
- Container images must use a pinned Java runtime, a non-root user, and percentage-based memory limits.
- Build behavior may depend only on explicitly documented environment variables.
- No secrets, cloud endpoints, or deployment procedures in the build definition.

Create:
- build.sbt
- project/build.properties
- project/plugins.sbt
- .scalafmt.conf
- .gitignore
- local compose file for emulators or test dependencies only when justified
- empty module source roots
- empty required top-level directories from the approved ownership map

Verify on a clean repository state with sbt Test/compile and then sbt check once the marker test exists.
Report the complete version ledger, module dependency graph, environment input surface, packaging choices, and any compatibility risk involving Scala 3, Hadoop, or Spark.
```

## Addendum: amendment A-1 (.gitattributes), ratified in Phase 1

Not part of the original course-spec work order above. Ratified during Phase 1 (see
`docs/agent-runs/phase-01/human-gate.md` section 8) after this phase was already written.

Before any other build change, build-engineer creates the repository-root `.gitattributes` with
exactly the content recorded in `docs/agents.md`, "Required initial content of `.gitattributes`."
This is now build-engineer's first action in Phase 2, ahead of `build.sbt` and everything else in
the list above.

## Gate (docs/course-spec.md, Phase 2)

- No application logic is present.
- `sbt Test/compile` succeeds.
- `sbt check` has a stable definition.
- The module graph does not create cycles.
- Dependency versions appear in one ledger.
- Code review returns APPROVE.
