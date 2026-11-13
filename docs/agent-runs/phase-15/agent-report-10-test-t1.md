# Agent report 10: test-engineer, work order test-t1 (Phase 15, change set 1, D-10 contract re-pin after D-07)

The orchestrator archived this final report from the subagent hand-back (lightly condensed; every status, file, command result, coverage decision and risk is kept). The ServicesContractSpec cross-check was added mid-run.

Results label (M5): all FIXTURE; no REAL-DATA; no AWS call; no sbt check, clean or git write.

STATUS: BLOCKED-ON. BLOCKED-ON OWNER: human (gate 1) and spark-engineer / test-engineer follow-up (5 failures in SparkDriverSafetySpec caused by the in-flight spark change set, not by D-10).

## Files created
tests/adversarial/scholarchain/tests/adversarial/PlannerSynthesisV2V3ContractSpec.scala (36 tests without model or pipeline: planner v2 20 refused replies, PLAN_INVALID for 7 placement cases, derived-target table; synthesis v3 21 refused replies, empty-claim refusal, array order, claimType mapping).

## Files modified (tests/** only)
- tests/integration/scholarchain/tests/support/: Phase9Support.scala (flat v2 `reply(...)`; `target(...)` removed); Phase9Pipeline.scala (ClaimScript.SchemaVersion v3; `toV3`, `replyObject`, `arrayOf` build the nine arrays); Phase9Benchmark.scala (prompt pins v5/v4; extras may carry `refusalCode` and `resolvedPeople`; no VERIFY stage expected after SYNTHESIS_OUTPUT_REJECTED); ServicesRig.scala (flat v2 planner reply, v3 synthesis; an empty reply becomes a `limitationClaims` entry because v3 needs at least one claim).
- tests/integration/.../integration/: BedrockSpikeHarnessSpec, ForcedToolPipelineSpec, BenchmarkPart1Spec, BenchmarkPart2Spec, GroundednessSpec, ExecutorBackedResolverSpec.
- tests/adversarial/.../adversarial/: PromptInjectionPlannerSpec, SynthesisReplyAdversarialSpec, EndToEndAdversarialSpec, DisplayPrecisionAdversarialSpec, StoredTextInjectionSourcesSpec.
- Data: tests/resources/phase9/benchmark-part1.json, benchmark-part2.json.
- Hashes pinned as literals from prompts/runtime/manifest.json: planner sha256:a9ad2cd3bd5caeccbef850a5403daad99515c422852c7abd770a5064afecc592; synthesis sha256:f03cc44751d62a823a6c66ab7a7d87e9b728d2a4d475ec7d9d9dc0ffd016d4db.
- ServicesContractSpec.scala: no edit needed (reads service examples as data; no version string or hash pinned); passes.

## Commands run (output seen by the agent)
- `sbt -batch -Dsbt.server.forcestart=true "crossModuleTests/Test/compile"`: exit 0.
- Targeted testOnly runs; last: EndToEnd, DisplayPrecision, StoredTextInjection, V2V3 spec: 323 passed, 0 failed; BenchmarkPart1, BenchmarkPart2, Groundedness, ServicesContractSpec: 181 passed, 0 failed.
- Full `sbt -batch -Dsbt.server.forcestart=true "crossModuleTests/test"`: exit 1; 1802 run, 1797 passed, 5 failed, 0 canceled, 0 ignored, 0 pending; 88 suites, 0 aborted. crossModuleTests is the only project aggregating tests/contracts, tests/integration, tests/adversarial (build.sbt line 326); RequiresAws excluded by `-l scholarchain.RequiresAws`.

## The 5 failures (all scholarchain.tests.adversarial.SparkDriverSafetySpec; none D-10)
1. "every driver-side collection in modules/spark/src/main is allowlisted as bounded": unreviewed KnownNeighbours.scala:58, :73, :93 `.collect`.
2. "every call excluded as proven Scala ... is pinned and reviewed (MAJ-1)": RunContext.scala:181, :205; Summaries.scala:353, :355; KnownNeighbours.scala:127 unreviewed.
3. "RunContext.scala `.take(limit)` is excluded by type context": 2 `.take` calls where the pin expects 1 (RunContext.scala:181, :205).
4. "n1: the Anchors `map {...}.reduce` ... fails".
5. "NIT-C: a misclassified Dataset `v.take` ... collides".
Evidence: uncommitted spark changes (RunContext, Summaries, Export, SparkAnalytics modified; KnownNeighbours, RunStats, SemanticCap new); the Anchors message cites line 121 while the file now has the call at 107 (file changed during or after the run). No allowlist entries added for unfinished code.

## Task 1: pins
All rag-routed pins updated. Final grep of tests/** finds the retired versions only in deliberate refusal tests; remaining `"targets"` keys are deliberate smuggling tests plus BenchmarkPart1Spec.actualPlan (reads the derived core plan).

## Task 2: prompt-injection coverage
PromptInjectionPlannerSpec attack catalogue 28 -> 41, every one rejected with its typed code; old assertions unchanged. Not expressible in the flat shape (replaced, not dropped): target-level operation/extra-key/12-targets attacks -> smuggled `targets` key (UNKNOWN_PROPERTY) plus stringified `targets` (Nova shape); target-level metric/limit attacks moved to top-level rankingMetric/resultLimit (same SCHEMA_VIOLATION); window attacks moved to "YYYY-YYYY" strings, old object form now its own attack. Added: extra `reasoning` field, window object, malformed window string, stringified windows and researcherNames, null in a required array, rankingMetric on a non-ranking op, resultLimit with two / no limit ops, two name-taking ops over two names, 17 venues, retired v1 version string. Synthesis: closed-schema list rebuilt per claim kind (missing, null, wrong type, enum, pattern, length, line terminators per array); new wrong-kind cases (wrong array 12 pairs, claimType on single-type array, claimType naming another kind, retired `claims` array, extra top-level array, stringified array, window object, 5 claims in a 4-item array). No longer expressible: foreign slots per kind (now unknown properties, whole reply refused); two researcher IDs on single-researcher kinds; verifier DECLARATION_INCONSISTENT for a foreign slot; A1/A2 markers now ride in `researcherId` (IDENTITY) and `evidenceIds` (LIMITATION).

## Task 3: benchmark
- Part 1: 28 questions before and after (the human's "28 < 30" is correct). None used different name sets.
- Part 2 is NOT empty: 43 entries before (28 + E01-E15), 48 after (28 + E01-E20). Scores: planning 48/48, resolution 43/43, graph 48/48, semantic 48/48, verification 34/34, abstention 48/48, audit 48/48.
- E05/E06 rewritten as SHORTEST_PATH + COMMUNITY_COMPARISON over one shared name list (keeps "no path proven" and "bad NO_PATH claim"; E06's bad claim now cites a collaboration item). E16/E17: original mixed-name plans kept as expected PLANNER_OUTPUT_REJECTED. E19/E20 (direct coauthors of Alice, 2 verified COAUTHOR claims each) restore joint-count coverage. EndToEnd "E. one clear name and one ambiguous name" rewritten (ranking + DIRECT_COAUTHORS for Sam Lee); mixed original kept as new test "E0" expecting PLANNER_OUTPUT_REJECTED.
- Forced by v3: E07 lost its no-`value` claim (MISSING_DECLARATION), replaced by E18 expecting SYNTHESIS_OUTPUT_REJECTED; scripted claims in M01, T01, X03, E07, E08, E09 reordered to decoder array order with renumbered "claim N"; expected targets changed for B01 (BRIDGE target derived) and S01 (no target); S01/E09 readiness lists no people; one benchmark test now asserts E18 expects SYNTHESIS_OUTPUT_REJECTED instead of MISSING_DECLARATION among end-to-end codes (follows the contract).

## Task 4: adversarial cases
All requested cases exist and are refused, never coerced (PromptInjectionPlannerSpec, SynthesisReplyAdversarialSpec, PlannerSynthesisV2V3ContractSpec).

## Validation
Every test pinned to the new contracts passes against the production decoders; no decoder defect found. ServicesContractSpec passes. Gate: relevant test for every changed behaviour PASS; all tests pass FAIL (5 SparkDriverSafetySpec, not D-10); no production edits PASS; sbt check NOT RUN.

## Assumptions
manifest.json hashes authoritative; S01/E09 readiness "no people" is a design change (SEMANTIC_EXPLANATION has no target); array-order claim numbering accepted.

## Risks (observations for rag-engineer, no failing test)
1. SEMANTIC_EXPLANATION is READY with no people; readiness no longer links the explanation to named researchers (identity evidence and audit still do). Confirm intended.
2. v3 caps IDENTITY, ranking, path and no-path arrays at 4 each; more fails the whole reply.
3. MISSING_DECLARATION and DECLARATION_INCONSISTENT can no longer be triggered by a reply (verifier unit tests only).
4. A v3 reply must contain at least one claim.
5. Mixed questions about different researchers refused by design.
6. Some suites take ~15 min (BedrockSpikeHarnessSpec, benchmark runs).

## Next gate
Review the new Spark driver-side collections and pin SparkDriverSafetySpec (test-engineer follow-up), code-reviewer, gate 1. Fast D-10 subset: `crossModuleTests/testOnly scholarchain.tests.adversarial.PlannerSynthesisV2V3ContractSpec scholarchain.tests.adversarial.PromptInjectionPlannerSpec scholarchain.tests.adversarial.SynthesisReplyAdversarialSpec scholarchain.tests.adversarial.EndToEndAdversarialSpec scholarchain.tests.integration.BenchmarkPart1Spec scholarchain.tests.integration.BenchmarkPart2Spec scholarchain.tests.integration.GroundednessSpec scholarchain.tests.integration.ForcedToolPipelineSpec scholarchain.tests.integration.BedrockSpikeHarnessSpec`.
