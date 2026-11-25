# Test report 01: test-engineer, T1 (pin, injection, executor-backed resolver, benchmark part 1), re-dispatch after repair-01

Archived by the orchestrator from the agent's final report (2026-10-31). Condensed; counts as reported.

**STATUS:** BLOCKED-ON rag-engineer (one real defect; its test stays failing, named).

## Files (tests/** only; no production or module test file touched)
- Kept unchanged from the interrupted run: `tests/contracts/.../NameNormalizationPinContractSpec.scala` (df0cd236…), `tests/integration/.../ExecutorBackedResolverSpec.scala` (896679b7…), `tests/integration/.../support/Phase9Graph.scala` (eed2ad41…), `Phase9Support.scala` (290eb10e…).
- Changed: `tests/adversarial/.../PromptInjectionPlannerSpec.scala` 16f34316ddd2c4db560d3af9e1657e026225689524c8ad05bca55dae4b519d18. Test-side corrections (labels, expected rejection codes for empty, `null` and array replies, naive-acceptor control), defect cases moved to their own test, a topic-in-question control added. Agent: no safety assertion weakened.
- Changed (own Phase 8 test): `tests/contracts/.../ModelCallAndRendererBoundaryContractSpec.scala` 66eddbda9c89429468b1a932eca767ab2a1e98eba2a7b0f0f758bd3ef03c259d. Its "no summary text in rag main" detector falsely flagged 9a's hex-escape and form-feed escape code; pattern narrowed, 3 planted-case assertions added.
- Created: `tests/integration/.../BenchmarkPart1Spec.scala` 0cfd3b2bfba46fdb87970aeccda80ce49b9b2e59828f4b0907b5e21b2803bd01; `tests/resources/phase9/benchmark-part1.json` 8d548ce4d77884b0b4772d1dec309f4b2b56e2567e7ec57f8f3993177a8c6df5.
- 0 CR bytes in all files.

## Results
- Last full `crossModuleTests` run: 572 run, 570 passed, 2 failed (the defect test plus a precondition test written too strictly, since fixed). After the fix, `PromptInjectionPlannerSpec` alone: 30 run, 29 passed, 1 failed (the defect). Expected whole-suite state: 571/572 (not re-run).
- NameNormalizationPinContractSpec 13/13 (golden corpus, 4000-string seeded Unicode fuzz, adversarial sets); ExecutorBackedResolverSpec 25/25; BenchmarkPart1Spec 36 pass; ModelCallAndRendererBoundaryContractSpec pass.
- `crossModuleTests/Test/scalafmtCheck`: `[success]`.
- **Benchmark part 1:** 28 questions, all 11 operations; planning 28/28, resolution 28/28 (25 planned, 3 refused). Bedrock spike set (15): R01, B01, M01, D01, P01, P02, C01, CM01, T01, TF01, IF01, S01, A01, U01, I01.

## Defect (owner rag-engineer)
`QueryPlanMapper.map` grounds names and years in the question but not `topics`, `venues` (and likely `institutions`). An obedient or injected model's strings are accepted into the plan: `topics = ["x}) MATCH (n) DETACH DELETE n // ZZMARK"]`, `venues = ["MATCH (v) DETACH DELETE v ZZMARK"]`, `topics = ["ZZMARKInvented Topic"]` each give `Right(PlannedQuery)`. They are data and never become query text, but the contract is "no plan with that content". Failing test: "DEFECT-CANDIDATE obedient model: topics or venues the question never names give no plan".

## Non-vacuity controls
Naive quote-only renderer detected (at least 20 structural attacks); naive JSON acceptor leaks every payload; topic predicate also sees a topic that is in the question; naive concatenating port detected; benchmark runner scores a wrong person, outcome kind or operation as failure, and a "pick the first candidate" resolver fails A01.

## Pending decision Q-R1
"PENDING-DECISION" tests in ExecutorBackedResolverSpec (sole NO_CANDIDATE, sole REJECTED_ONLY; helper `soleUnlinkedCandidateOutcome`) and BenchmarkPart1Spec (X03, X04 in the JSON).

## Benchmark fixture schema
Top level: `benchmarkVersion`, `prompt {id, version, outputSchemaVersion, promptSha256}` (checked against the manifest), `scoring`, `bedrockSpikeSet`, `questions[]`, `todoT2`. Per question: `id`, `category`, `question`, `plannerOutput`, `expectedPlan` (PLANNED or REFUSED), `expectedResolution`, optional `pendingDecision`. T2 columns (graph and semantic retrieval, evidence IDs, verification) are `TODO-T2`.

## Notes
- The 9c changes did not affect T1 tests.
- Two full-suite sbt runs were `run_in_background` single chains that released the lock; the lock is absent.
