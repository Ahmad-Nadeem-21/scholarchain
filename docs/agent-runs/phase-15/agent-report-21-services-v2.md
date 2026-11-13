# Agent report 21: service-engineer, work order services-v2 (Phase 15, change set 1, re-pin to the final answer-synthesis-output-v3)

The orchestrator archived this final report from the subagent hand-back (lightly condensed).

Results label (M5): FIXTURE; no AWS call; no sbt check, clean or git writes.

STATUS: BLOCKED-ON. BLOCKED-ON OWNER: human (gate 1). services/test green (186/186).

FILES MODIFIED: modules/services/src/test/scala/scholarchain/services/TestKit.scala: removed the remaining `"claimType" -> "METRIC"` line from `claim(...)`; the fixture claim is flat with exactly the metricClaims required fields (evidenceIds, researcherId, metric DISTINCT_COAUTHOR_COUNT, value, window "2015-2019"; no metricVersion, no claimType); the reply uses only `metricClaims`. Checked against prompts/schemas/answer-synthesis-output-v3.schema.json as it stands.

Re-pinned values: none. explain-completed.json services-v1 pins still pass unchanged (planHash sha256:6e3c0acfa6afed92367204148050d02bde4c3258ebbcbde275317a5654045898, answerHash sha256:2cb2444683426111c1136684f9c8a725af78c2726b34ce52dba3794edd6de15b). No services example carries a promptSha256 (version strings only, already v4/v5/output-v2/output-v3).

COMMANDS (output seen by the agent): `sbt -batch -Dsbt.server.forcestart=true "services/test" "services/scalafmtCheckAll" "services/Test/scalafmtCheck"`: exit 0; Total 186; Suites completed 13, aborted 0; succeeded 186, failed 0, canceled 0, ignored 0, pending 0; both scalafmt checks `[success]`. `grep -c $'\r'`: 0 CR bytes in TestKit.scala and all 24 example JSON files; TestKit.scala ASCII text (LF).

VALIDATION: ExamplesSpec PASS (FIXTURE); end-to-end fixture answer with evidence PASS (FIXTURE); format check PASS (`scalafmtCheckAll` logged "Checking 1 Scala sources"; Test scope relied on `services/Test/scalafmtCheck` success); sbt check NOT RUN.

RISKS: test-engineer's ServicesRig.scala (~383-418) and ServicesContractSpec need their own re-pin (in test-t6).
