# Agent report 02: storage-engineer, step 9-0s1 (read templates)

Archived by the orchestrator from the agent's final report (2026-10-31). Condensed; facts, hashes, counts and signatures are as reported.

**STATUS:** COMPLETE at storage level; BLOCKED-ON human for the foreground `sbt check` gate only.

## Files (sha256)

Created:
- `modules/storage/src/main/scala/scholarchain/storage/neptune/read/NameRankDecoder.scala` 85b19086b1e032c826736cbd5d5247e2ce04ba7c0806e36efe37a8f7825b5e9d
- `modules/storage/src/test/scala/scholarchain/storage/neptune/read/NameAndRankTemplatesSpec.scala` 58e91e9605a31cb809c6ac90447a191a64846b521f7d811e671ac71dbbb9c54b
- `modules/storage/src/test/scala/scholarchain/storage/neptune/read/NameAndRankPortSpec.scala` f2ca9f9136898ad055df057e135199b6abbf7196f5669ce501609ffa0fb5587f

Modified:
- `.../neptune/read/GraphQuery.scala` be396108f8fa0afbe86788d7329fd8524b5824030fb0a4c0200d1aef2f6035b7
- `.../neptune/read/GraphReadPort.scala` f53e2ac5df7de0c2f4c9fc13b8b65bcfd0b1e5aed6b93dfe423a43dc37d9a8a6
- `.../neptune/read/InMemoryGraphQueryExecutor.scala` 9150099161df38737d8ee70e822003537bd14d26c0808a7e82dc1e6fc0c17c8f
- `modules/storage/src/test/scala/scholarchain/storage/EvidenceFixtures.scala` 88b67de011f830e2a25736624e3c1d6850d407d02d99c78637973427bb193df6 (adapted to the parallel core `QueryPlan` v2 shape: `windows`, `targets`)
- `.../test/.../neptune/read/GraphQuerySpec.scala` 5842e29e9df4c7b27cf455db59981db6c650795202361efac4d6c41f8b303051
- `.../test/.../neptune/read/GraphReadPortSpec.scala` ff940a1103683894bb2d75dbd1cbcff757790112829345c9f31219ab15cb40de

## Port additions (`GraphReadPort`, no write method or type)

```
def candidatesByNormalizedName(q: MentionsByNormalizedNameQuery): Either[StorageError, NameCandidates]
def rankByMetric(q: RankByMetricQuery): Either[StorageError, RankedResearchers]
MentionsByNormalizedNameQuery(normalizedName: String, limit: Int = 25, timeoutMillis: Long = 5000)
RankByMetricQuery(metric: CollaborationMetric, window: YearWindow, limit: Int = 25, timeoutMillis: Long = 5000)
NameCandidates(normalizedName, limit, candidates: Vector[NameCandidate], truncated: Boolean)
NameCandidate(researcherId, displayName, identityStatus, identityPolicyVersion, researcherMentionCount, nameMentionCount,
  resolution: ResolutionSummary, sourceAuthorIds: BoundedIds, orcids: BoundedIds, affiliationIds: BoundedIds)
ResolutionSummary(statuses, outcomes, policyVersions, minConfidence, maxConfidence)
BoundedIds(values (<= 20, sorted), totalDistinct)
RankedResearchers(metric, window, limit, rows: Vector[RankedResearcher], truncated)
RankedResearcher(position, researcherId, displayName, value: Double, metricVersion, bridgeMethod: Option[String])
```
`GraphQueryLimits.MaxNormalizedNameChars = 200`, `MaxListedIds = 20`.

## Templates

- `mentions-by-normalized-name-v1`: parameters normalizedName, fetchLimit (limit + 1, for the truncation flag), runId. Pinned on RESOLVES_TO, Researcher and AFFILIATED_WITH `prov_runId` (AuthorMention carries upstream provenance, so not pinned there). Filters only on name and run; returns identity status plus distinct resolution statuses/outcomes/policy versions and min/max confidence, so LINKED, CONFLICT_CANDIDATE, UNRESOLVED_CANDIDATE, REJECTED_ONLY and NO_CANDIDATE stay visible. Nothing merged.
- `rank-by-metric-v1:<metric wire>`, one constant text per rankable metric: P, C, T, A, M, W, BRIDGE (bridgeScore), K_CORE (coreness). CONNECTED_COMPONENT, COMMUNITY, SHORTEST_PATH refused with `InvalidArgument`. Order value DESC, researcher ID ASC; `metricVersion` per row; optional metrics absent (via `presentOptionalJson`) are excluded, never 0.
- **Injection safety of the window property name:** Neptune openCypher has no dynamic property-key access (cited: https://docs.aws.amazon.com/neptune/latest/userguide/feature-opencypher-compliance.html). The text has a constant `@window@` slot filled at port open by `RankTexts.of(pointer)` from pointer window keys matching `^[0-9]{4}-[0-9]{4}$` only; a caller window is checked against `run.serves` (`WindowNotServed`) and only selects a precomputed copy.

## Deviations

- No `window` on the name request (identity is run-level).
- Coauthor context not in the name template; use `coauthors`.
- Affiliation IDs are the researcher's own, not per mention.

## Results

- `storage/test`: 1014 passed, 0 failed (51 suites). Includes injection payloads passed as parameter values only, run pinning, truncation, strict decoding refusals, retries.
- `storage/scalafmtCheck`, `storage/Test/scalafmtCheck`: pass. EOL: all touched tracked files `i/lf w/lf`; new files 0 CR bytes.
- No new dependencies, AWS calls or Terraform.

## Risks (reported)

- Verified only against the in-memory executor; live Neptune behaviour of OPTIONAL MATCH + `collect(DISTINCT)`, `CONTAINS`, `CASE`, nulls is for the bounded AWS profile.
- Rank templates scan all Researcher nodes of the run (Phase 15 latency watch).
- Per-candidate lists unbounded store-side (capped at decode).

## Process incident (disclosed by the agent)

While polling for the sbt lock, a command ran `rmdir` after a failed `mkdir` (joined with `;`), removing `scholarchain-sbt.lock` while another agent (domain-engineer) held it. The agent recreated it within seconds. If the domain-engineer's sbt run overlapped, it is to be re-run. See decisions.md routing note.
