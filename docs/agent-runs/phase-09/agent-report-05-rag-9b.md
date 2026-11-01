# Agent report 05: rag-engineer, step 9b (metrics, path, community), re-dispatch after repair-01

Archived by the orchestrator from the agent's final report (2026-10-31). Condensed; facts and counts as reported (sha256 prefixes, 16 hex).

**STATUS:** BLOCKED-ON human for the foreground `sbt check` gate only.

## Partial files from the interrupted run
- Kept unchanged: CollaborationMetricsAgent, CommunityAnalystAgent, DeterministicRetrieval, GraphEvidence, GraphSession, ResearcherReads, Results, RetrievalSupport, GraphFake.
- Changed: `PathFinderAgent.scala` (11c72401…): the two-ended search always expanded the source side on ties, so a symmetric chain was searched one-ended. Now: smaller frontier first; tie by smaller depth, then source side.
- Changed tests: `CollaborationMetricsAgentSpec` (77903c23…, a wrong expected top value 7.0 corrected to 9.0, unused code removed); `PathFinderAgentSpec` (f652b1a6…): depth-override helper raises the plan depth with the cap; call-budget case isolated to CALL_BUDGET only; per-hop test graph rebuilt so the only route is hidden by cut lists; a tautological assertion replaced by `searchCalls == 4`. None weakened (agent's statement).
- Created: `CommunityAnalystAgentSpec` (198f1937…, 18 tests), `GraphPortProviderSpec` (dffb7325…, 8), `DeterministicRetrievalSpec` (23bfe903…, 6). No 9a files or prompts changed.

## Results
- `rag/test`: 302 passed, 0 failed (207 + 95). Format checks `[success]`. 0 CR bytes in the 15 graph files.
- Includes a randomized comparison against plain BFS over 40 random graphs.
- Port refresh tested with the real `ExecutorGraphReadPort` over a scripted executor: run A, pointer moves, `refresh()`, run B; a session handed out before the refresh keeps reading run A.

## Design
- No LLM; only `researcher`, `coauthors`, `coauthorEdge`, `rankByMetric` calls. Stored values with `metricVersion` and graph run ID. Differences are `DerivedDifference` (labelled arithmetic with both evidence IDs, not evidence). Optional metrics absent = not computed; served window without row = P = 0 stated as evidence; missing window = `WindowNotGiven`, no call.
- Evidence IDs `EvidenceId.of(type, basis, graphRunId, textHash)`, bases `metric:<rid>:<window>:<group>`, `ranking:<metric>:<window>:<limit>`, `edge:<edgeId>:<window>`, `path:<src>:<tgt>:<window>`, `path-search:<src>:<tgt>:<window>`.
- Types: METRIC (collaboration, maximum-team, component, structure = bridge/coreness, zero-publications, ranking); COMMUNITY (community facts only); COAUTHOR_EDGE; GRAPH_PATH with `evidenceKind` PATH_RESULT (`pathFound=true`) or PATH_SEARCH_BOUNDS (`pathFound=false`). `score` None on all graph evidence. The 9d verifier must key on `evidenceKind` and `pathFound`.
- Path search: level-wise two-ended BFS, sorted IDs, per-hop read of limit + 1 to detect cuts; stops on exhausted frontier, depth sum, call budget (minus calls reserved for hop verification), timeout. Found paths verified hop by hop (`HopNotVerified` otherwise). `NoPathExists` only when a side's component is exhausted with no cut list on that side; otherwise `NoPathWithinBounds` with caps hit as evidence.
- Community: `DegreeBridgeContrast` Divergent, Aligned, Tied, NotComparable (pairwise on stored values, no threshold, no blend). Membership lists out of scope, stated.

## Risks
- Real loader/decoder path exercised only by T1 integration tests and the gate.
- A neighbour list exactly at the row maximum is flagged as possibly cut (conservative).
- Semantic operations return NotHandled here (9c).
