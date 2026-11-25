# Phase 16: M1 root-cause diagnosis (read-only; assembled by the orchestrator from three agent reports)

Human decision: item 2 under "Human decisions" in `prompt.md`. All three work orders were READ-ONLY. No repository file was changed, and the scratch scripts live in the session scratchpad (`m1-spark/`, `m1-er/`, `m1-hadoop/`). **No fix has been made.**

## Verdict
- **Root cause.** The fault is in the entity-resolution match policy (er-policy-v2), not in Hadoop or Spark.
  - `modules/entity-resolution/src/main/scala/scholarchain/er/ids/ExactIdentifiers.scala:24` declares `IdNamespace.OpenAlexWork` authoritative. It is a per-source record key, not an identity claim.
  - OpenAlex holds **two** records for the Mont-Blanc paper: `openalex:W2516529309` and `openalex:W2750064372`, a repository copy with the same DOI.
  - That pair is natively CONFLICT (`id-agree:doi`, `id-conflict`, `id-disagree:openalex`). Source: `Resolver.scala:481-487`.
  - The component-consistency post-pass (`Resolver.scala:777-781`, edge marking at `:805-811`, downgrade at `:818-838`; enabled by `MatchPolicy.scala:101`) then downgrades the 5 other DOI-agreeing EXACT_ID accepts in the 4-record group to CONFLICT.
  - Spark merges works only on ACCEPTED WORK_WORK decisions (`modules/spark/.../pipeline/Identity.scala:251-275`, documented at `:34-36`). That is correct per the "no silent merge of unresolved/conflict" rule, so the works stay separate.
- **Owning artifact.** entity-resolution-engineer (`modules/entity-resolution/**`).

## Evidence by layer
| Layer | Agent | Finding |
|---|---|---|
| Hadoop | hadoop-engineer (P16-H1) | **No defect for M1.** The DBLP record has a `doi.org` ee link and is normalized to `doi 10.1109/sc.2016.37` (`DblpNormalizer.scala:37`, `:134-144`). Crossref and both OpenAlex records carry the DOI. All 4 records share block `work-doi` / `10.1109/sc.2016.37` (hadoop-block-v3, size 4), and all 6 WORK_WORK candidates were emitted with `doi.equal=1`. Run-wide: 9,719 DOI groups of size ≥2 cover 28,984 works and form 28,816 pairs. **0 pairs lack a candidate.** |
| ER | entity-resolution-engineer (P16-E1) | All 6 decisions are WORK / EXACT_ID / CONFLICT with scores 0.9677-0.9826: 1 native id-conflict and 5 component downgrades. Run-wide WORK decisions: 28,786 ACCEPTED and 30 CONFLICT (5 native, 25 downgraded); no other paths or outcomes. |
| Spark | spark-engineer (P16-K1) | **No defect.** All 28,786 ACCEPTED WORK_WORK pairs fall within one canonical work (0 cross-cluster). The run's ER input is byte-identical (`cmp`) to `.ops/rehearsal/er-out/decisions.jsonl`. |

## Frequency (run:v1:640666acad851b6bff49e24cb06fa7b7, 10,104 canonical works; spark-engineer `c.py`)
- **(a) Shared DOI**, which is the same set as **(a)+(b), accepted links never unapplied**, and as **the CONFLICT-link components**: **5 clusters, 20 works (15 excess), all of size 4**. Each cluster consists of {crossref, dblp, 2 × openalex}. The DOIs:
  - 10.1109/sc.2016.37 (2016)
  - 10.1109/bigdata47090.2019.9005668
  - 10.1145/3459637.3482352
  - 10.1145/3436487
  - 10.1007/978-3-030-85665-6_10
- **(c) Heuristic, normalized title + year**: 43 clusters and 136 works. This is not reviewed and may include generic-title false positives; it is not evidence of identity.

## Edge-weight inflation on COAUTHORED_WITH (variant (a))
| Window | Inflated edge rows | Excess support rows | Share of joint total | Max inflation |
|---|---|---|---|---|
| 2015-2018 | 561 (1.909%) | 1,122 | 3.430% of 32,710 | +2 |
| 2015-2023 | 591 (0.676%) | 1,182 | 1.260% of 93,820 | +2 |
| 2019-2023 | 30 (0.051%) | 60 | 0.098% of 61,110 | +2 |
| ALL rows | 1,182 of 175,807 (0.672%) | 2,364 of 187,640 (1.260%) | | +2 |

- Every inflated row has weight 3 where it should be 1.
- 0 edges would vanish after collapsing.
- Under the heuristic (c), the ALL-rows figures are 1,988 inflated rows and 4,364 excess rows, with max +9. These are unreviewed.
- **Side effect, not counted above:** in the Mont-Blanc case, the fourth work `openalex:W2750064372` supports a *different* set of 561 edge rows per window, on different researcher IDs. The likely cause is that its author mentions resolved to separate researchers, which would duplicate the edges. This has not been diagnosed.

## Proposed fix (not implemented; this is a policy change that requires a human decision)
- Move the fix to er-policy-v3, bumping the version so that run IDs change.
- Treat record-key namespaces (`OpenAlexWork`, `S2Paper`, `DblpKey`; already grouped as `RecordKeyNamespaces` at `ExactIdentifiers.scala:245` for the version-of path) as **non-authoritative for disagreement** when a non-record-key identifier (the DOI) agrees *and* the corroboration checks pass:
  - title similarity ≥ `deterministic.workTitleMin`
  - same year
  - author overlap ≥ `workAuthorsOverlapMin`
- Emit ACCEPTED with the reason code `duplicate-source-record`. Apply the same exemption in the component pass (`Resolver.scala:~777`). Without corroboration, the outcome stays CONFLICT. DOI disagreement and arXiv version-of cases also stay CONFLICT.
- An alternative Spark-side mitigation was considered: a visible `distinctWorkCount` column, with no merging on CONFLICT. It needs a core schema change, and it is not recommended.
- **Feature tests (described):**
  1. A 4-record same-DOI fixture with matching title, year and authors. Expect 6 ACCEPTED pairs and one cluster.
  2. The same fixture with a differing title or year on one OpenAlex record. Expect CONFLICT for that record.
  3. Records with different DOIs. Expect them to stay non-merged.
  4. A replay of the 5 real DOI groups. Expect 30 ACCEPTED and 0 CONFLICT.
  5. A policy-version test (v3 ≠ v2).
  6. A Spark known-graph test on 4 works with ACCEPTED links. Expect 1 canonical work and an edge weight of 1, plus a counter-test with CONFLICT links (weight stays 3). As a regression oracle, total excess support should fall from 2,364 to 0, and cae:v1:72fcd577… should have weight 1.

## Discrepancies between the reports (orchestrator resolution)
- entity-resolution-engineer wrote that the Spark run shows "three nodes" and that W2750064372 was "probably outside its input (not verified)". spark-engineer **measured** 4 canonical works in that cluster, W2750064372 included. The measured result stands; the ER statement is an unverified inaccuracy.
- entity-resolution-engineer called 34 DBLP works with a doi.org link but a null `doi` a "Hadoop extraction gap". hadoop-engineer shows that these 34 have **multiple distinct DOIs** and are left null by design under `IDENTIFIER_CONFLICT` (`DblpNormalizer.scala:140-143`, matching the 68-conflicts counter). The real extraction gap is **14** works whose only DOI link is `doi.ieeecomputersociety.org`, which `DoiLink` does not match. That gap is separate from M1. A fix would change work IDs and blocking, so it needs a human decision.
- Also from ER: 351 DBLP works have no `doi` field and never get a WORK candidate, because `work-doi` is the only WORK blocking family. This is a coverage observation, not the cause of M1.

## Effect on Phase 16 group 2
- ID-level integrity, duplicate checks and support verification stay valid.
- Cross-source work duplication is a **measured negative result**: 5 DOI clusters, and 1,182 edge rows (0.67%) with weight inflated by +2.
- The group 2 write-up must report this. It must not describe the audit exception as "only crossref and openalex source records".
