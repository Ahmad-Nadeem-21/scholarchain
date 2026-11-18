# Agent report 42: service-engineer, work order services-v4 (Phase 15, change set 2: wire the evaluation flag)

The orchestrator archived this final report from the subagent hand-back (condensed).

Results label (M5): FIXTURE. STATUS: COMPLETE (services scope; sbt check not run). BLOCKED-ON OWNER: none.

Files (modules/services/): Main.scala (PENDING comment and hard-coded `evaluationEnabled = false` removed; Main reads no environment); ServiceComposition.scala (build parameter removed; route registered with `Option.when(config.services.evaluationEnabled)`); evaluation/EvaluationRoute.scala (doc comment); http/ApiServer.scala (touched and restored, net no change); test TestKit.scala (`Rig(evaluation = true)` sets SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED=true in the config env); EvaluationSpec.scala (new test "the route follows the configuration flag, and only the flag": default false -> not registered; explicit false -> 404; true -> registered).

Commands (output seen by the agent): `sbt -batch -Dsbt.server.forcestart=true "services/scalafmt" "services/Test/scalafmt" "services/test" "services/scalafmtCheckAll" "services/Test/scalafmtCheck"`: exit 0; Total 203; Suites 14, aborted 0; succeeded 203, failed 0; five [success]. Examples re-check: live fixture output matches every pin (explain-completed, job-result-completed, query-answered, evaluation-disabled, evaluation-retrieval-fused, evaluation-retrieval-invalid-k); nothing re-pinned.

Access-log reorder (optional task) NOT shipped: moving `metrics.observe` and `log.access` before the response write deterministically broke QuerySpec "504 TIMEOUT only when the request deadline is used up before the run is accepted" (test timed out after 10 s); JobsSpec "async: accept (202), poll RUNNING, then COMPLETED" failed once with a null JSON string (not diagnosed; passed on the next run). Restoring the original order brought QuerySpec back to 14/14. The flake cause (access line written after the response is flushed, ApiServer.scala) remains; a fix needs the clock-driven test redesigned together with an ApiServer change.

Handoff: sbt check (human gate); infra sets SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED=true only in experiment sessions; wire additions unchanged (route, UPSTREAM_FAILED 502, retrieval-evaluation-response-v1).
