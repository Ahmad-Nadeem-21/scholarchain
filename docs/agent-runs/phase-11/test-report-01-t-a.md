# Test report 01: test-engineer, T-A (batch layer, categories 1-9)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** BLOCKED-ON domain-engineer (D-A1, D-A2) and spark-engineer (D-A3).
- **New files:** four, all under `tests/adversarial/scholarchain/tests/adversarial/`. No production file, build file or `modules/*/src/test/**` file was changed.
  - `DblpTruncationSpec.scala`
  - `DoiDuplicateAdversarialSpec.scala`
  - `AuthorOrderInvarianceSpec.scala`
  - `SparkDegenerateGraphSpec.scala`
- **Commands:**
  - all sbt runs were in the foreground, under the lock, and the lock was released afterwards;
  - `crossModuleTests/Test/scalafmtCheck` exited 0;
  - the 4 new files contain 0 CR bytes.
- **Guard refusal, not retried:** a compound `rmdir; cd; git status; sed` was refused (`unknown-cwd-target`).

## Results

| Suite | Run | Passed | Failed |
|---|---|---|---|
| DblpTruncationSpec (new) | 14 | 14 | 0 |
| AuthorOrderInvarianceSpec (new) | 7 | 7 | 0 |
| SparkDegenerateGraphSpec (new) | 21 | 18 | 3 (D-A3) |
| DoiDuplicateAdversarialSpec (new) | 15 | 11 | 4 (D-A1 ×3, D-A2 ×1) |
| 11 existing matrix suites | 127 | 127 | 0 |

The 11 existing matrix suites:
- DblpXmlAdversarialSpec 17, DblpEncodingAdversarialSpec 12, UnicodeNormalizationSpec 10;
- TextNormV2AdversarialSpec 11, DuplicateIdSpec 7, CommonNameBlockingSpec 5;
- GiantTeamSpec 8, HotVenueKeySpec 3, SparkKnownGraphAdversarialSpec 13;
- NoBlocksRunSpec 7, SparkPipelineAdversarialSpec 34.

Whole `crossModuleTests` and `sbt check` were not run.

## Coverage by category (E = existing, N = new)

| # | Category | Coverage |
|---|---|---|
| 1 | Malformed and truncated XML | E: deep for markup and splits. N: DblpTruncationSpec, with cuts at every byte offset, ghost records in comments, markup edge cases, and end-to-end extraction on 5 truncated files with reconciled counters. |
| 2 | Unicode and confusables | E: deep for names. N: confusables in DOIs, where the Kelvin sign fails (D-A1). |
| 3 | Duplicate and conflicting DOIs | E: DuplicateIdSpec. N: 8 resolver and prefix forms, identical duplicates, conflicting metadata under two spellings, fullwidth DOIs rejected. |
| 4 | Common names and reordered lists | N: AuthorOrderInvarianceSpec. Pairs, orientation, blocking keys and oversize classification do not depend on author order. |
| 5 | Very large blocking groups | E: meaningful (CommonNameBlockingSpec, HotVenueKeySpec, NoBlocksRunSpec). No new tests. |
| 6 | Unresolved or conflicting endpoints | E: pipeline level only (SparkPipelineAdversarialSpec). No new tests. |
| 7 | Empty and disconnected graphs | N: SparkDegenerateGraphSpec. Empty graph, isolated vertices, missing-vertex and self-queries, multi-component graphs. |
| 8 | Known-graph cases | E: SparkKnownGraphAdversarialSpec. N: K4 minus an edge, pendant and tail cores, joined triangles, bridge P = 0.48 and 0.5, duplicates and self-loops. Coreness fails on duplicates and self-loops (D-A3). |
| 9 | Large teams and common-name resolution | E: deep (GiantTeamSpec, PairExpansionSpec, ResolverSpec P1). N: order-invariant oversize tests. |

## Defects (failing tests left in place)

| ID | Owner | Severity (agent's view) | Location | Input → actual vs expected |
|---|---|---|---|---|
| D-A1 | domain-engineer | medium | `modules/core/.../ids/StableIds.scala:136` `WorkId.normalizeDoi` (`toLowerCase(Locale.ROOT)`); `ErNormalize.doi` delegates to it | `10.5555/kelvin-K` (U+212A) and `10.5555/kelvin-k` both become `10.5555/kelvin-k`. Through source-normalize they become a CONFLICTING_DUPLICATE, so both works are rejected. Expected: separate keys, because DOI case-insensitivity is ASCII-only. |
| D-A2 | domain-engineer | low, a judgment call | `StableIds.scala:136`; `trim()` removes only characters up to U+0020 | `"10.5555/pad "` keeps the U+00A0 in the key. A leading U+3000 is kept too. Expected: the same key as `10.5555/pad`. |
| D-A3 | spark-engineer | low, latent | `modules/spark/.../graph/Algorithms.scala:169-170`, where the KCore degree is `count(lit(1))` over rows | Three copies of the edge a-b plus b-c give a=3, b=3, c=1; expected 1/1/1. A vertex with only a self-loop gets 2; expected 0. The doc comment says the degree counts distinct neighbours. The pipeline input cannot reach this. |

## Observations and residual risks

- **O-A1 (design question).** `EntityReducer.scala:86-111` compares the whole WorkRecord JSON, including the raw-record hash. So two spellings of one DOI with identical metadata become a CONFLICTING_DUPLICATE, and both are rejected. This is conservative and visible. The test accepts either outcome and forbids only two accepted works.
- **Bridges.run** (`Algorithms.scala:389-401`) drops edges whose endpoint has no community, while the weighted degree k still includes them. The pipeline never produces such edges, and this was not tested.
- Category 6 has no algorithm-level tests. No ER-level common-name stress test was added.
