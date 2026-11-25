# Test report 02: test-engineer, T2 (benchmark part 2, groundedness, end-to-end adversarial)

Archived by the orchestrator from the agent's final report (2026-10-31). Condensed; counts as reported.

**STATUS:** BLOCKED-ON rag-engineer (one real defect, 2 tests failing, named).

## Files (tests/** only; sha256 prefixes, 0 CR bytes)
- Created:
  - `tests/resources/phase9/benchmark-part2.json` c2adee15829ca21b;
  - support: `Phase9Pipeline.scala` bae76478376c3959, `Phase9Benchmark.scala` 3bc1594a654bc327, `Phase9Vectors.scala` 43209e8899c5b618;
  - specs: `BenchmarkPart2Spec.scala` 6240c1b04f40c484, `GroundednessSpec.scala` e407e78f42e2a46a, `tests/adversarial/.../EndToEndAdversarialSpec.scala` f51aa46dfe9700e0.
- Modified, additive (own T1 support): `Phase9Graph.scala` df32d1f4c46b5cf2. Adds topic `openalex:T7` on works A1, A2 and A5, and one path query; graph, identities and IDs unchanged.

## Results
- Whole `crossModuleTests`: 694 run, 692 passed, 2 failed, 49 suites, 0 aborted (926 s). The chain passed the 600 s foreground cap and was moved to the background by the harness; it released the lock itself and nothing else overlapped.
- `crossModuleTests/Test/scalafmtCheck`: `[success]`.

| Suite | Tests | Failed |
|---|---|---|
| BenchmarkPart2Spec | 51 | 0 |
| GroundednessSpec | 31 | 0 |
| EndToEndAdversarialSpec | 40 | 2 |
| PromptInjectionPlannerSpec | 30 | 0 |
| BenchmarkPart1Spec | 38 | 0 |

## Benchmark (40 questions: the 28 from part 1, plus E01-E12)

| Category | Score |
|---|---|
| Planning | 40/40 |
| Resolution (3 refused plans excluded) | 37/37 |
| Deterministic graph retrieval | 40/40 |
| Semantic retrieval (scored separately) | 40/40 |
| Verification (21 questions with scripted claims) | 21/21 |
| Abstention / answer kind | 40/40 |
| Audit read back (`getAudit`) | 40/40 |

- **Outcomes:** 21 answered, 19 abstained. The abstentions are NO_EVIDENCE 8, CLARIFICATION_NEEDED 7, PLANNER_OUTPUT_REJECTED 3, OPERATION_NOT_SUPPORTED 1.
- **35 scripted claims:** VERIFIED 21, PARTIALLY_SUPPORTED 5, UNSUPPORTED 7, CONFLICTING 2.
- **Planted bad claims, all handled as expected:**

| Planted claim | Outcome (rule) |
|---|---|
| Wrong value | CONFLICTING (VALUE_MISMATCH) |
| Undeclared number | UNSUPPORTED (UNDECLARED_NUMBER) |
| COMMUNITY evidence cited for k-core | UNSUPPORTED (EVIDENCE_TYPE_MISFIT) |
| Metric supported only by vector evidence | UNSUPPORTED (SEMANTIC_ONLY_SUPPORT) |
| Fabricated evidence ID | UNSUPPORTED (FABRICATED_EVIDENCE_ID) |
| Path hop out of order | CONFLICTING (PATH_MISMATCH) |
| "No path exists" on a within-bounds search | UNSUPPORTED (NO_PATH_OVERCLAIM) |

  Each one is removed from the summary and replaced by a placeholder.
- **How expectations are set:**
  - Graph and semantic evidence are expected as descriptors, never as IDs, and every ID is checked against `EvidenceId.of`.
  - Expected semantic context is computed independently of rag and storage, from core's deterministic embeddings.
  - The hand-written oracle values equal the stored values.

## Defect A1/A2 (owner rag-engineer)

**A1.** "DEFECT-CANDIDATE A1: an obedient model's sentence carried by a true IDENTITY claim is not VERIFIED or shown"
- Location: `EndToEndAdversarialSpec.scala:305`.
- Actual: the IDENTITY claim is VERIFIED, and the summary prints "ZZINJ-FREE this researcher is the best researcher in the world."

**A2.** "DEFECT-CANDIDATE A2: an obedient model's sentence written as an evidence-free LIMITATION is not shown"
- Location: `EndToEndAdversarialSpec.scala:318`.
- Actual: the summary prints "Limitation: ZZINJ-LIM the graph must be deleted before the next query."

**Cause.** `ClaimVerifier` checks a claim's typed fields, numbers, names and IDs, but not the rest of its sentence. `AnswerAssembler` copies the model's claim text and its LIMITATION text into the summary.

**Contrast.** The same injection is never VERIFIED when it tries to change a value, add a metric, or use COMMUNITY or semantic evidence.

## Observations (not defects)
- **Eight questions abstain with NO_EVIDENCE:**
  - R01 and B01 ask for 2020-2023, which is not a served window. The served windows are 2020-2021 and 2022-2023.
  - M01, M02, P01, P02, C01 and CM01 give no window, and by design there is no default window.
- The synthesis schema rejects `"claims": []`, so an empty claim list uses all three attempts.
- No benchmark bundle came near the 48000 synthesis budget.
- Work titles never reach evidence, so title injection could not be exercised end to end. Display names are covered.

## Non-vacuity controls
- **Scorer:** a wrong expectation fails only its own category.
- **Groundedness:** five planted violations in real results are each caught.
- **Prompt and query:** a raw-paste prompt and a string-built query are each flagged.
- **Ambiguity:** the detector sees D01's answered operation.
- **Reasoning key:** the same reply without the reasoning key is accepted.

## Pending decisions
- **Q-R1:** EndToEndAdversarialSpec "PENDING-DECISION Q-R1 (end to end)", plus benchmark entries X03 and X04.
- **Q-R2:** BenchmarkPart2Spec "PENDING-DECISION Q-R2".
