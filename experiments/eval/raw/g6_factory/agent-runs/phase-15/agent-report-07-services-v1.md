# Agent report 07: service-engineer, work order services-v1 (Phase 15, change set 1, D-10 re-pin)

The orchestrator archived this final report from the subagent hand-back (lightly condensed).

Results label (M5): all FIXTURE; no REAL-DATA; no AWS call.

STATUS: BLOCKED-ON. BLOCKED-ON OWNER: human (gate 1, `sbt check` human-run). BLOCKED-ON EVIDENCE: services/test green (186/186); sbt check is human-run.

FILES CREATED: none
FILES MODIFIED (modules/services/src/test):
- scala/scholarchain/services/TestKit.scala: `plan(...)` emits flat query-planner-output-v2 (no `targets`; `communityTarget` helper removed; rankingMetric and resultLimit null; windows "2015-2019" strings). `claim(...)` and `synthesisReply` emit answer-synthesis-output-v3 (root `metricClaims` array of flat METRIC claims with researcherId, metric, value, "2015-2019" window, no nulls).
- resources/examples/explain-completed.json: versions re-pinned (query-planner-v4, query-planner-output-v2 at :78-79; answer-synthesis-v5, answer-synthesis-output-v3 at :100-101, :116); derived hashes re-pinned: `planHash` (:42), `answerHash` (:199).
- resources/examples/job-result-completed.json:67 and query-answered.json:51: answer-synthesis-v5.

COMMANDS RUN (output seen by the agent):
- `sbt -batch "services/test"`: exit 2 (ServerAlreadyBooting pipe lock).
- `sbt -batch -Dsbt.server.forcestart=true "services/test"` via retry loop: first run exit 1, 186 tests, 185 succeeded, 1 failed (ExamplesSpec "example explain-completed": live response differed only in planHash and answerHash). After re-pin: exit 0, `Total number of tests run: 186`, `Suites: completed 13, aborted 0`, `Tests: succeeded 186, failed 0, canceled 0, ignored 0, pending 0`, `All tests passed.`
- No sbt check, no clean, no git writes.

VALIDATION: grep of modules/services/src finds no remaining old version strings or `"targets"` scripted replies. Thin routes unchanged (no production code) PASS; ExamplesSpec PASS (FIXTURE); end-to-end fixture answer with evidence under v4/v5 PASS (FIXTURE); sbt check NOT RUN; code review pending.

ASSUMPTIONS: the fixture synthesis claim needs no `metricVersion` (optional in v3).

RISKS: planHash and answerHash pins in explain-completed.json were taken from the live fixture output; the passing rerun confirmed they were the only differences; they changed because plan and claim shapes changed (expected). Reviewer may confirm. No production behaviour change.

NEXT GATE / cross-check for test-engineer: tests/adversarial/scholarchain/tests/adversarial/ServicesContractSpec.scala reads modules/services/src/test/resources/examples/*.json (:27-36, :147, :179) and will see the new version strings and hashes; check for pinned values. Already routed in the rag report: BedrockSpikeHarnessSpec, ForcedToolPipelineSpec, Phase9Benchmark, benchmark-part1.json, benchmark-part2.json.
