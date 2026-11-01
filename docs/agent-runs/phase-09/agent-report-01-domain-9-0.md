# Agent report 01: domain-engineer, step 9-0 (core prerequisites)

Archived by the orchestrator from the agent's final report (2026-10-31). Condensed; facts, hashes, counts and signatures are as reported.

**STATUS:** BLOCKED-ON human for the foreground `sbt check` gate only. All deliverables done.

## 1. Name normalization (`scholarchain.core.text.NameNormalization`)

- A verbatim port of hadoop `TextNorm`. `normalizationVersion = "name-normalize-v1"`, `storedPolicyVersion = "hadoop-normalize-v2"`.
- `normalizedName(source, raw)`: DBLP gives `normalizeText(stripDblpHomonymSuffix(raw))`; every other source gives `normalizeText(raw)` (matches `DblpNormalizer:110`, `SourceNormalizers` 302, 567, 610). `lookupKey(typedName)` is the non-DBLP form.
- Golden corpus `NameNormalizationGolden.cases` (66 rows, in main for test-engineer). Expected values were produced by compiling and running hadoop's real `TextNorm` in the scratchpad, not by core.
- ER `ErNormalize` produces no stored `normalizedName`; nothing for ER to change.
- Risk: output depends on JDK Unicode tables; producer and consumer JDKs should match.
- The PostToolUse scalafmt hook rewrites `\u` escapes into literal characters; the golden file uses a doubled-backslash escape expanded by `decode`.

## 2. QueryPlan v2 (`query-plan-v2`, `planVersion = "plan-v2"`)

```scala
final case class OperationTarget(operation: QueryOperation, researcherNames: Vector[String],
  rankingMetric: Option[CollaborationMetric], resultLimit: Option[Int])
final case class QueryPlan(queryId, question, operations, targets: Vector[OperationTarget], researcherNames,
  windows: Vector[YearWindow], topics, institutions, venues, limits: QueryLimits, planVersion, provenance)
```
- `window` became `windows`; the top-level `rankingMetric` moved into `OperationTarget`. `PlanRef` is untouched.
- Rules: distinct windows, TEMPORAL_COMPARISON needs at least 2, others at most 1, at most 8; one target per operation; SHORTEST_PATH exactly 2 names, COMMUNITY_COMPARISON at least 2; `rankingMetric` required for RESEARCHER_RANKING, BRIDGE or none for BRIDGE_RANKING; `resultLimit` in [1, graphLimit] for rankings and DIRECT_COAUTHORS. Contract ceilings: 16 names, 8 windows, 16 topics, institutions, venues.
- v1 is deliberately unreadable (never persisted); the frozen v1 example is kept and asserted rejected.
- `Validators.withinBounds(q, maxGraphLimit, maxVectorLimit, maxPathDepth, maxWindows)` added.
- Consumers: storage `QuerySession.scala` needs no source change (`planHash` values change); storage `EvidenceFixtures.scala` already adapted (still `planVersion = "plan-v1"`, optional fix). rag, services, hadoop and `tests/**` do not use `QueryPlan`. All test modules compile (Metals).

## 3. QueryAudit (`query-audit-v1`) and `QueryStage`

```scala
enum QueryStage: Resolve, Plan, Retrieve, Synthesize, Verify   // mayUseModel: false, true, false, true, true
final case class StageAudit(stage, latencyMs, retryCount, inputTokens: Option[Int], outputTokens: Option[Int],
  modelId, modelVersion, promptVersion, outputSchemaVersion: Option[String])
final case class VerificationCounts(verified, partiallySupported, unsupported, conflicting)
final case class QueryAudit(queryId, sessionId: Option[String], planHash, researcherIds, evidenceBundleId: Option[String],
  evidenceIds, metricVersions, graphRunId: Option[String], stages: Vector[StageAudit], totalLatencyMs,
  verificationStatus: Option[VerificationStatus], verificationCounts, answerHash: Option[String],
  abstentionReason: Option[String], provenance)
```
- Validation: session ID `qs:v1:<32hex>`; `sha256:` hashes; stages unique and in order; non-model stages carry no model fields; VERIFIED needs only verified claims; an outcome (answer hash or abstention reason) is required. Hashes and identifiers only, never answer text, prompts or reasoning (tested).

## 4. Runtime bounds and promoted rag constants

`Settings.runtimeBounds` gives `RuntimeBounds`; `Settings.ragBounds` gives `RagBounds`. Additive keys, `config_version` stays 1, each with a contract ceiling, env override `SCHOLARCHAIN_<KEY>`.

| key | default | ceiling |
|---|---|---|
| runtime.planner_max_output_tokens | 1024 | 32768 |
| runtime.synthesis_max_output_tokens | 2048 | 32768 |
| runtime.prompt_budget_chars | 12000 | 1000000 |
| runtime.structured_output_max_attempts | 3 | 10 |
| runtime.path_search_max_depth | 4 | 10 |
| runtime.path_per_hop_limit | 25 | 1000 |
| runtime.path_call_budget | 200 | 10000 |
| runtime.resolver_max_candidates | 5 | 100 |
| runtime.max_graph_evidence_items | 50 | 1000 |
| runtime.max_semantic_evidence_items | 8 | 100 |
| runtime.vector_top_k | 10 | 100 |
| runtime.stage_timeout_ms | 30000 | 600000 |
| rag.semantic_max_items | 8 | 100 |
| rag.semantic_max_item_chars | 1200 | 1000000 |
| rag.semantic_max_total_chars | 6000 | 1000000 |
| rag.semantic_max_source_chars | 16384 | 16777216 |
| rag.chunk_max_chars | 1500 | 100000 |
| rag.chunk_overlap_chars | 200 | 50000 |
| rag.chunk_max_chunks | 32 | 1000 |
| rag.chunk_max_input_chars | 48000 | 10000000 |

The `rag.*` defaults equal the former constants exactly (tested). Most `runtime.*` defaults are the agent's proposals; the human may adjust them.

## Results

- Final `sbt "core/test" "core/scalafmtCheck" "core/Test/scalafmtCheck"`: exit 0; 443 succeeded, 0 failed (21 suites); both format checks `[success]`.
- Metals compile of core, storage-test, rag-test, services-test, crossModuleTests-test: successful.
- `git ls-files --eol modules/core`: all `i/lf w/lf`; 8 new files 0 CR bytes.
- Disclosure: the agent used Bash heredocs and a short Python script to patch files inside `modules/core/**`.

## Files (sha256)

- `main/resources/scholarchain/config/reference-v1.yaml` 65dcc78161768d47ba06391300f0f52624323caf9002849350194eb7eab55b4b
- `main/scala/.../config/Config.scala` a7249eb7cf6559e9ca405ab9626dcd3fc7ca10d371850513d946a71bb6b51795
- `main/scala/.../model/Enums.scala` 17b1f466234999e83a7bb87d2761d5d9ed18508c51f4bba74a8d370293287349
- `main/scala/.../model/Records.scala` e2bb2e7eb869aa5cc453ea3581f9ed8a3e8b1fdf8462d82ddcff007062f10671
- `main/scala/.../model/SchemaVersions.scala` 91e6c2a5ffba25862fcf18d483871d6135cc617cfddd7edefe78a6a58d559a5f
- `main/scala/.../validation/Validation.scala` 05f8dcf049d17a80b4447b2611f90fe1ac5d005a2e8e80cb6b99490c4b1186bc
- `main/scala/.../text/NameNormalization.scala` e61d524e8234a46000d1e472e4e2daed41299aa9ef1e8d97f08aba9c3d44a5a1
- `main/scala/.../text/NameNormalizationGolden.scala` e557e0882589af2e0df7a64741febbb9aeaa6ebaf89d093bcb8b8811893d5ddb
- `test/resources/wire/v1/query-audit.json` a4e4311ac38d21cc6a97beebccd5351f59d69b7a3f5e6b57341887ec5383cc83
- `test/resources/wire/v2/query-plan.json` 446d52d71413266ce1c7a9254c6e3251f9ae6c885512a485ef8d238bb9741fd7
- `test/scala/.../ConfigHygieneSpec.scala` d5d2cb6f31ea6245262defc328860955aff6e5da65a254a824ad3f7a07635d98
- `test/scala/.../EnumWireSpec.scala` 21d621e97062f4b0cc999cfc244ccbf146e7089b8672d2463931d182a874fb83
- `test/scala/.../Fixtures.scala` 1457e2cd284c303166d619c853b3ce18d58b4f85f94e365ef950f6126bec03c1
- `test/scala/.../RecordStrictnessSpec.scala` 241d6a9e447753edb4034459cd8d6e52f9189af15839e53fcf31ca7b0be1f1c8
- `test/scala/.../ValidationSpec.scala` 1dbf3e486ca0f0c68a8d8860d9f5d4d31b1e7bf2db1ba7e11081d4f7c64e758f
- `test/scala/.../WireContractSpec.scala` 32dad7c0ffa3f4e6faa04b773cc277599032a2f9646ce13f33f888ad3c69853c
- `test/scala/.../NameNormalizationSpec.scala` 0c80005adbd6968ecd929586eea55be11d17d95131615fe9ed26383c247091b0
- `test/scala/.../QueryAuditSpec.scala` 4ed1a11a1421bbb597e507b7a6c1864cd6beb7931218ebc8c1d7b6e86cfb8daf
- `test/scala/.../QueryPlanV2Spec.scala` c5890dea11d9212ebc32012e1fb527e6bf99d3cc705bb998d6b2ba14f808b6f5
- `test/scala/.../RuntimeBoundsSpec.scala` c6e1671bde5a25c6fb7602763cec1eb6ceeb1cccfe515030fbbcb4c89fd0a22e

All under `modules/core/src/`.

## Downstream (owners; nothing edited by domain-engineer)

- storage: 9-0s2 persists `QueryAudit`; optional `planVersion` fix in `EvidenceFixtures`.
- rag: planner emits v2; resolver uses `NameNormalization.lookupKey`; read `Settings.runtimeBounds` / `ragBounds` instead of constants; emit `QueryAudit`.
- hadoop (later): delegate `TextNorm` to core, or keep it with the equality pin.
- test-engineer: cross-module pin of core vs hadoop `TextNorm` over the golden corpus plus fuzzed Unicode.
- service-engineer (Phase 10): read `QueryAudit`.
