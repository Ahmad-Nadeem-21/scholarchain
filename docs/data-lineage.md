# ScholarChain data lineage and provenance

Author: documentation-engineer. Final version for Phase 17, 2026-11-29 (replaces the 2026-11-20 draft). Every statement cites the file it comes from. No AWS call and no pipeline run was made for this update. Evidence labels: FIXTURE, AWS-FIXTURE, REAL-DATA LOCAL, REAL-DATA EMR ([evidence-classes.md](evidence-classes.md)). Figures from a run are copied from the cited file and appear in section 5, which is the real-data chain. NOT MEASURED means no archived result exists.

Companion documents: [architecture](architecture.md), [integration contract](integration-contract.md) (S3 layout and table keys), module READMEs for [hadoop](../modules/hadoop/README.md), [spark](../modules/spark/README.md) and [storage](../modules/storage/README.md).

## 1. The provenance rule

[CLAUDE.md](../CLAUDE.md): every data transformation keeps source dataset, source record ID, snapshot, run ID, and policy or schema version. A record without provenance is rejected, not defaulted. The shared type is `Provenance` in `modules/core/src/main/scala/scholarchain/core/model/Records.scala:52-62`:

| Field | Type | Meaning |
|---|---|---|
| `sourceDataset` | `SourceType` | one of `dblp`, `openalex`, `orcid`, `crossref`, `semantic_scholar`, `scholarchain` (`Enums.scala:33-39`) |
| `sourceRecordId` | string | the record's key in its source |
| `snapshot` | string | snapshot label of the source |
| `runId` | string | the run that produced this record (`run:v1:...`) |
| `schemaVersion` | string | version of the record format |
| `policyVersion` | optional string | normalization, match, graph or metric policy version |
| `promptVersion`, `modelVersion` | optional strings | set only when a language model took part |
| `contentHash` | optional string | content hash (evidence text carries one) |

Run-time claims trace the same way: an answer's `provenance` object carries `runId`, `snapshot`, `promptVersion` and `modelVersion`, and every claim lists `evidenceIds` ([API reference](api-reference.md), `POST /v1/query`).

## 2. End-to-end lineage

```mermaid
flowchart LR
  A["Source datasets<br/>DBLP XML, OpenAlex, ORCID, Crossref<br/>datasets/dataset-manifest.yaml"] --> B["Raw / subset S3<br/>raw/ and subset/ prefixes<br/>snapshot_date=..."]
  B --> C["Hadoop on cluster H<br/>works, mentions, profiles, venues,<br/>teams, pairs, match candidates,<br/>rejects, flags"]
  C --> D["Entity resolution<br/>decisions.jsonl (er-decision-v2)<br/>ACCEPTED / REJECTED / UNRESOLVED / CONFLICT"]
  C --> E["Spark on cluster S"]
  D --> E
  E --> F["Parquet tables + run manifest +<br/>run metrics + load manifests<br/>(run=&lt;runId&gt;/)"]
  F --> G["Loaders"]
  G --> H1[("Neptune")]
  G --> H2[("DynamoDB")]
  G --> H3[("S3 Vectors")]
  G --> H4[("Ordinary S3")]
  H1 --> R["Runtime workflow"]
  H2 --> R
  H3 --> R
  H4 --> R
  R --> I["Evidence bundle + answer<br/>evidence IDs, content hashes,<br/>run, snapshot, prompt and model versions"]
```

## 3. Stage by stage

### 3.1 Datasets and the manifest (dataset-engineer)

- Source of truth: `datasets/dataset-manifest.yaml`. It records, per dataset, the source, license (with `verification_source`), snapshot, S3 prefixes, checksums, subset rule, schema notes, linkage keys, update method, limitations and privacy notes (`datasets/README.md`). Entries: `dblp`, `openalex`, `orcid`, `crossref`, `semantic_scholar`. DBLP is CC0 per the DTD header quoted in the manifest. Semantic Scholar is listed but not selected, and its license is still marked `UNVERIFIED` there. ORCID is not CC0: the manifest records a limited non-commercial licence under the ORCID public API terms and leaves the non-commercial reading to the human.
- Raw layout: `s3://${SCHOLARCHAIN_RAW_BUCKET}/raw/<dataset_id>/snapshot_date=${SNAPSHOT_DATE}/` (manifest line 117). Bounded subsets: `.../subset/<dataset_id>/snapshot_date=.../subset_rule=<rule>/size=<label>/` (manifest lines 118-121). A rerun on another date writes a new `snapshot_date` prefix and never overwrites (manifest lines 63, 408).
- Pinned DBLP snapshot: 2026-11-01, with the file's sha256, the DTD's sha256 and the raw DTD key recorded at manifest lines 187 and 227. Subsetting keeps record bytes unchanged and writes `.sha256`, `.provenance.json`, `keys.txt`, `dois.txt`, `orcids.txt` and `counts.json` beside each subset (manifest line 222). Enrichment retrievals write a provenance sidecar (`retrieved_at_utc`, units, request counts) and `filter-manifest.json`. These sidecars live under the untracked `datasets/.work/`; the manifest quotes their figures. They are not repeated here as results.
- Committed samples under `datasets/samples/` are **synthetic**: no upstream record was copied (`datasets/samples/README.md`). `datasets/samples/SHA256SUMS` lists them and `bash datasets/scripts/validate-datasets.sh` checks them (replayed 2026-11-20, exit 0).
- What the real subsets contain at the sizes used (counts, linkage rate): the manifest records them for the retrievals the human ran (see its `observed` blocks). Counts for the real `n10000` run are in section 5.

### 3.2 Hadoop stage (hadoop-engineer)

Source: [modules/hadoop/README.md](../modules/hadoop/README.md).

| Item | Detail |
|---|---|
| Jobs | `dblp-extract`, `source-normalize`, `identifier-keys`, `blocking`, `match-candidates`, `team-pairs`. All six are real MapReduce jobs. There is no combiner, by design, so counters stay deterministic. |
| Input | uncompressed DBLP XML (`input.dblp-xml`, plus `dblp.dtd-path`) and the enrichment JSON lines (`input.openalex-works`, `input.openalex-authors`, `input.crossref-works`, `input.orcid-records`, `input.s2-papers`, `input.s2-authors`) |
| Partitioning | `StableKeyPartitioner` hashes the whole shuffle key bytes modulo the configured reducer count, so placement is deterministic. Duplicate and conflict handling are in the reducers (`KeyedRecords`). |
| Output layout | `<output-root>/run=<run id>/<job>/<kind>/dataset=<source>/snapshot=<snapshot>/part-r-NNNNN` (JSON lines). Cross-source outputs (`blocks`, `match-candidates`, `identifier-groups`) have no `snapshot=` segment because one record can combine snapshots; the run ID and `_RUN_INPUTS.json` identify them, and per-record snapshot labels stay in the records. |
| Provenance written | each record carries the core `Provenance` (source dataset, source record ID, snapshot, run ID, schema version; `policyVersion` carries `hadoop-normalize-v2` for normalized fields). `_RUN_INPUTS.json` (`hadoop-run-inputs-v1`) records the input paths (relative to the input root), snapshot labels and a content hash of the logic-deciding settings, and a rerun into the same directory fails on a difference. |
| Rejects and flags | `rejects/` (disposition REJECTED) and `flags/` (FLAGGED), format `hadoop-reject-v1`, with the reason, the input file and the raw bytes (cut at `dblp.max-record-bytes`). Every reject is written; none is dropped silently. |
| Oversize | `oversize-teams/` and `oversize-blocks/`, `oversize-identifier-groups/` report teams or groups above the configured bound, instead of expanding them. This bounds coauthor-pair expansion (n(n-1)/2). |
| Counters | group `scholarchain`: `INPUT_RECORDS`, `ACCEPTED_RECORDS`, `REJECTED_RECORDS`, `DUPLICATE_RECORDS`, `CONFLICT_RECORDS`, `OVERSIZE_BLOCKS`, `OVERSIZE_AUTHOR_TEAMS`, `EMITTED_PAIRS`, `MISSING_KEY_RECORDS`, `SCHEMA_FAILURE_RECORDS` are always reported (zero included). Counter values from the EMR run (step `hadoop-n10000`) are in section 5. |
| Idempotency | a job whose output directory has `_SUCCESS` is skipped; a directory without `_SUCCESS` makes the job fail without touching it. |
| Files handed to the next stages | works (`work-v2`), mentions (`author-mention-v2`), source author profiles, venues, institutions, topics, mention teams (`publication-mention-team-v1`), coauthor pair candidates (`coauthor-pair-candidate-v2`), match candidates (`match-candidate-v1`). |

### 3.3 Entity resolution (entity-resolution-engineer; gold labels human-owned)

- Input: Hadoop `match-candidates`. Output: `decisions.jsonl` in format `er-decision-v2`, wrapping the core `MatchDecision` (`modules/entity-resolution/.../model/ErDecision.scala`; core type at `Records.scala:405`). Four outcomes are kept distinct: `ACCEPTED`, `REJECTED`, `UNRESOLVED`, `CONFLICT` (`Enums.scala:48-52`). Ambiguous identities are never silently merged, and LLM adjudication can abstain ([CLAUDE.md](../CLAUDE.md)).
- Every decision records its path (`EXACT_ID`, `DETERMINISTIC_BIBLIOGRAPHIC`, `PROBABILISTIC`, `LLM_ADJUDICATED`) both as an envelope field and as a `rulesFired` entry `path:<wire>` (`ErDecision.scala`), and carries per-side `MemberProvenance` (record ID, source dataset, source record ID, snapshot, run ID, work ID, position). The policy version is `SCHOLARCHAIN_MATCH_POLICY_VERSION`, thresholds are `SCHOLARCHAIN_MATCH_ACCEPT_THRESHOLD` and `SCHOLARCHAIN_MATCH_REJECT_THRESHOLD` (configuration, not code).
- Spark reads these decisions **as data** (`modules/spark/README.md`, "Inputs"); it does not link `entityResolution` code.
- Precision, recall and F1: on the synthetic 168-pair gold set only (a policy-logic check). On real data they are NOT MEASURED, because GOLD-SET-V2 was not labelled ([evaluation.md](evaluation.md) section 2). Label-free real-data decision counts are in section 5.

### 3.4 Spark stage (spark-engineer)

Source: [modules/spark/README.md](../modules/spark/README.md).

- **Inputs** are the Hadoop outputs and `er-decisions`, decoded with the core codec (strict, provenance required). Failing lines, conflicting duplicates and integrity violations go to the `rejects` table with stage and reason; identical duplicates collapse and are counted.
- **Identity.** Researcher clusters are connected components of ACCEPTED mention-mention decisions. IDs are scheme `scr:v2:`, anchored on the source-native author ID; ORCID and external IDs stay evidence and never form or change an ID; contested keys are removed from every cluster; unlinked mentions get their own singleton identity (never merged). Work clusters are components of ACCEPTED work-work decisions, canonical work ID = smallest member. Internal disagreements are written to `identity/internal_disagreements`.
- **Graph.** Edge = (window, researcher A, researcher B) with the joint publication count, first and last year, capped `representativeWorkIds`, and the full list in `edges/coauthor_support`. Pairs use the canonical ordering from core. Every dropped pair is written to `graph/dropped_pairs` with its reason.
- **Metrics** stay separate: P, T, A, M, C, W per researcher and window; no combined score. Methods: min-label propagation for components, label propagation for communities, participation coefficient for bridges, distributed h-index iteration for k-core, bounded bidirectional BFS for paths. Their parameters and limits are in the module README's "Graph methods" table.
- **Outputs** under `<outputRoot>/run=<runId>/`: parquet tables per area (`nodes/`, `edges/`, `metrics/`, `components/`, `communities/`, `paths/`, `temporal/`, `windows/`, `semantic/`, `identity/`, `rejects`), `run/run-manifest.json` (the run ID is the core `RunId` of it), `run/run-metrics.json` (counters, invariants, iteration and shuffle stats), and load manifests `load-manifests/{neptune,dynamodb,s3vectors,s3}.json` in format `spark-load-manifest-v3`. `_RUN_SUCCESS` is written only when no invariant failed. An existing run directory is never overwritten.
- **Provenance written.** Every exported table, including `rejects`, carries a `provenance` struct (source dataset, source record ID, snapshot, run ID, schema version, policy version). Pass-through tables keep their upstream provenance. Semantic summaries have a `textHash` and a `summaryId` (the S3 Vectors key) derived from entity ID, summary format version, document type and text hash; source text appears only as labelled, escaped string literals so consumers treat it as data.
- **Run scope** (`bounded` or `full`) is in every load manifest, and each loader refuses a target whose recorded scope differs.
- Row counts of the real local runs are in section 5. EMR Spark timings: none (Spark never ran on EMR).

### 3.5 Storage and loaders (storage-engineer)

Source: [modules/storage/README.md](../modules/storage/README.md) and [integration contract](integration-contract.md) sections 3 and 4.

| Target | What is loaded | Lineage and idempotency controls |
|---|---|---|
| Neptune | researcher nodes and `COAUTHORED_WITH` edges by bulk load (openCypher, mode `NEW`); one scope-claim node per cluster | loads only when the manifest's `runStatus` is COMPLETE and the completion marker exists; the cluster records its scope; edges point to evidence through `edges/coauthor_support` |
| DynamoDB | run ledger, entity-link cache, artifact registry, query sessions, evidence bundles | conditional writes; `runId` keys the run record; the evidence bundle table is put-if-absent; sessions carry a TTL |
| S3 Vectors | five indexes of embedded semantic summaries, key = `summaryId`, metadata `sourceVersion`, `metricVersion`, `evidenceIds`, `runId`, `snapshotId` | an unchanged summary keeps its key, so its embedding is reused; metadata columns are overwritten on every load; bounded and full runs use different indexes |
| Ordinary S3 | summary text, evidence bundles, run manifests, reports and logs | stable keys for summary text and evidence bundles; evidence text carries content hashes; scope marker written once by conditional put |

The embedding path: summary texts reach the embedding queue through the `enqueue` task; the `embedder` service writes the vectors (`infra/terraform/modules/ecs/main.tf`, `embedder`). Titan embeddings are rate-limited, see [service limits](service-limits.md). Loaded counts: the only AWS loader evidence is AWS-FIXTURE (Phase 14, [`reports/deployments/`](../reports/deployments/)). The only real-data vector load is the REAL-DATA LOCAL laptop load of 9,862 vectors (section 5). Neptune and DynamoDB never received real data.

### 3.6 Runtime evidence chain (rag and services)

- A query creates a session in DynamoDB, keyed by principal and `Idempotency-Key` (so two callers who choose the same key never share a session) and records an evidence bundle (put-if-absent) whose items carry provenance: source dataset, source record ID, snapshot, run ID, schema and policy versions and a content hash, as present ([API reference](api-reference.md), `GET /v1/evidence/{evidenceId}`).
- `GET /v1/explain/{queryId}` returns, from stored records, the plan reference (operations, windows, plan hash and version), stages with latency, retries and tokens, model, prompt and schema versions, the evidence IDs with retrieval scores, and claim counts. It never returns the question, a prompt, a raw model output or any reasoning (`modules/services/.../explain/ExplainRoute.scala:169-184`).
- Hidden model reasoning is never stored or presented as proof ([CLAUDE.md](../CLAUDE.md)).

## 4. Where lineage can break (known gaps, not results)

| Gap | Source |
|---|---|
| Cross-source Hadoop outputs have no single snapshot label, so a reader must use the run ID and `_RUN_INPUTS.json` | `modules/hadoop/README.md`, "Output layout and idempotency" |
| A preprint and its version of record both count as joint publications (VERSION_OF relations stay distinct works) | `modules/spark/README.md`, "Identity" |
| C and W exclude oversize-team works (Hadoop does not expand those pairs); `oversizeWorkCount` shows the gap | `modules/spark/README.md`, "Metrics" |
| Upstream licence and several upstream facts remain `UNVERIFIED` in the manifest | `datasets/dataset-manifest.yaml`; validator output |
| Real-run lineage (an actual run ID, snapshot labels, manifests, counts) was not produced in Phase 15 session S1 | [S1 incident](incidents/2026-11-18-s1-partial-stack-left-running.md); real values are in section 5 (REAL-DATA LOCAL and REAL-DATA EMR) |

## 5. The real-data chain, with run IDs (n10000)

This is the lineage of the real `n10000` subset. Every row names its evidence. The runs differ in class: the laptop runs are REAL-DATA LOCAL, the Hadoop EMR step is REAL-DATA EMR. Local and EMR results are not summed or compared as equal ([evidence-classes.md](evidence-classes.md)).

| Stage | Run ID | Policy or schema | Class | What was measured (copied from the cited file) | Evidence |
|---|---|---|---|---|---|
| Source subset | snapshot `2026-11-01` (DBLP, pinned) | `dblp-subset-v1` `n10000` | n/a | 10,000 works | [`datasets/dataset-manifest.yaml`](../datasets/dataset-manifest.yaml); [limitations.md](limitations.md) section 9 |
| Hadoop, six jobs | `run:v1:8153fe37ecf99b60c14f1cc326ab1ab4` | `hadoop-normalize-v2` | REAL-DATA LOCAL, exit 0 | 413,699 match candidates; 10 teams with no author; 951 single-author teams; 0 oversize author teams; 30 oversize blocks (2,034 members not emitted) | [`LOCAL-REHEARSAL/README.md`](../experiments/A/raw/LOCAL-REHEARSAL/README.md); [evidence-classes.md](evidence-classes.md) Phase 4 table |
| Hadoop on EMR | same run ID and the same counters | same | REAL-DATA EMR, step `hadoop-n10000` COMPLETED, 928 s, six jobs | the EMR counters equal the local counters (an observation, not an independent check; no byte-level comparison) | [`results.md`](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md) section 3 |
| ER v2 | `run:v1:03aa19cf03437758a0da587d01b59ee5` | `er-policy-v2`, `er-decision-v2` | REAL-DATA LOCAL | 413,699 decisions: ACCEPTED 222,044; REJECTED 21,914; UNRESOLVED 154,841; CONFLICT 14,900 | [evaluation.md](evaluation.md) section 2.2; [`g1_v2_tables.md`](../experiments/eval/g1-v2/results/g1_v2_tables.md) |
| ER v3 | `run:v1:6041600639e130dbc343bbbc9ff1cfba` | `er-policy-v3` | REAL-DATA LOCAL | 413,699 decisions: ACCEPTED 222,062; REJECTED 21,914; UNRESOLVED 154,841; CONFLICT 14,882. 18 WORK pairs changed from CONFLICT to ACCEPTED | same |
| Spark v2 | `run:v1:640666acad851b6bff49e24cb06fa7b7` | graph and metric policy of that run | REAL-DATA LOCAL | 39,655 researchers; 10,104 works; 175,807 coauthor rows; 87,373 distinct pairs; 187,640 support rows; 0 referential-integrity violations in the checks that matter | [evaluation.md](evaluation.md) section 3.2; [`g2_graph_tables.md`](../experiments/eval/results/g2_graph/g2_graph_tables.md) |
| Spark v3 | `run:v1:e4dbc0e76bf8faffed2a4588476375e5` | `er-policy-v3` decisions as input | REAL-DATA LOCAL | 39,655 researchers; 10,095 works; duplicate-DOI clusters 2 (v2: 5) | [evaluation.md](evaluation.md) sections 2.2 and 3.5 |
| Vector load (S3 Vectors) | graph run `run:v1:e4dbc0e76bf8faffed2a4588476375e5` | embedding model `amazon.titan-embed-text-v2:0`, version `v2`, dimension 1024 | REAL-DATA LOCAL (laptop, real AWS calls) | 9,862 vectors put, 0 rejected: `researcher-profile` 3,500; `collaboration-community` 1,500; `paper-abstract` 4,000; `topic-institution-summary` 862; `collaboration-path` 0 | [`summary.json`](../experiments/E/raw/VECTOR-LOAD-v2/summary.json); [evaluation.md](evaluation.md) section 4.0 |
| Retrieval (evidence out) | run directory `E-RETRIEVAL-full-20261130T015222Z` | `E-RELEVANCE-v1` labels, `rrf-v1` | REAL-DATA LOCAL | 293 queries, 0 errors in every mode | [`experiments/E/derived/E-RETRIEVAL-full-20261130T015222Z/`](../experiments/E/derived/E-RETRIEVAL-full-20261130T015222Z/) |

Not in the chain, because it did not happen on real data: ER, Spark, the Neptune, DynamoDB and S3 Vectors loaders and the API on EMR or ECS. The EMR ER step failed (15-INC-03). Neptune, DynamoDB and the API ran on AWS only with the synthetic fixture (AWS-FIXTURE, Phase 14). So no real-data answer with evidence IDs exists on AWS, and the answer end of this lineage (section 3.6) is evidenced by FIXTURE tests and the AWS-FIXTURE smoke, not by a real-data run.

How a reader traces one fact back: an evidence ID resolves to a bundle item with source dataset, source record ID, snapshot, run ID and content hash (section 3.6). The run ID names a run directory with `run/run-manifest.json`. The Spark run's inputs name the ER decisions and the Hadoop run. The Hadoop `_RUN_INPUTS.json` names the raw inputs and their snapshot labels. Raw checksums are verified by `bash scripts/verify-raw-evidence.sh` (replayed 2026-11-29: `RESULT PASS`, 44 SUMS files, 1,211 files OK, 0 failed).

Notes that bound this table. The 87,373 distinct pairs and the 175,807 rows are both quoted in [evidence-classes.md](evidence-classes.md) (rows 39 and 38); the rows count the same pair once per window. The Spark parquet trees and the ER decisions files are local only and are not in the repository. Only their hashes and summaries are frozen, so a reader cannot recompute those tables from the repository alone ([evaluation.md](evaluation.md) section 9).
