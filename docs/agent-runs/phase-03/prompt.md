# Phase 3 work order

Verbatim from `docs/course-spec.md`, "Phase 3: define contracts, configuration, and dataset
manifests" (work-order block).

```text
Use the dataset-engineer and domain-engineer, in separate delegated work orders, to create the ScholarChain data contracts and dataset manifest.

Dataset-engineer work:
- Create datasets/dataset-manifest.yaml for DBLP and every selected enrichment dataset.
- Include source, license, snapshot, format, size estimate, S3 prefixes, checksums, subset rule, schema, linkage keys, update method, limitations, privacy notes, and validation commands.
- Create bounded download and sample-generation scripts under datasets/scripts.
- Create representative legal sample files under datasets/samples, small enough for the repository.
- Create schema notes under datasets/schemas.
- Scripts must be idempotent and must not download a full corpus by default.

Domain-engineer work:
- Create immutable Scala domain records for WorkRecord, AuthorMention, CanonicalResearcher, AuthorshipRecord, PublicationTeam, CoauthorPairCandidate, CoauthorEdge, ResearcherMetrics, Venue, Institution, Topic, Provenance, MatchDecision, GraphNode, GraphEdge, EvidenceItem, EvidenceBundle, QueryPlan, AnswerClaim, and AnswerResponse.
- Define stable researcher, work, edge, evidence, and run ID functions.
- Define enums for source type, match outcome, evidence type, collaboration metric, query operation, and verification status.
- Define a configuration loader using environment variables plus versioned HOCON or YAML files. Do not hardcode bucket names, endpoints, thresholds, model IDs, AWS account IDs, graph windows, or bridge-algorithm parameters.
- Create serialization and schema-version tests.
- Freeze representative JSON wire examples in contract tests.
- Add validation that rejects missing provenance, invalid confidence ranges, unsupported schema versions, malformed stable IDs, invalid undirected pair ordering, and time windows where start year exceeds end year.

Run sbt check.
Report sample serialized records, stable ID formulas, pair canonicalization rule, configuration precedence, schema versions, and known unresolved dataset questions.
```

Required stable ID principles (`docs/course-spec.md`, same section):

```text
work ID: namespace plus authoritative source ID when available
researcher ID: canonical external identifier when validated, otherwise a versioned ScholarChain identity ID
coauthor edge ID: hash of canonical ordered researcher IDs plus graph-window and policy version
chunk or profile ID: hash of entity ID, source version, document type, ordinal when needed, and text hash
graph edge ID: hash of edge type, canonical endpoints, policy version, and source evidence
run ID: timestamp-independent unique identifier stored with an immutable run manifest
```

## Routing note (already in force, not an amendment)

`docs/agents.md`'s lifecycle-routing table (row "3: contracts and manifests") specifies
**dataset-engineer, then domain-engineer** — two separate, sequential delegated work orders, not
parallel threads. This is consistent with the ownership matrix: `dataset-engineer` owns
`datasets/**` only and may not write Hadoop/Spark/entity-match code; `domain-engineer` owns
`modules/core/**` only and may not retrieve datasets. Neither work order in the spec text above
names the other's output as a dependency, but running dataset-engineer first means its manifest,
schemas, and samples exist before domain-engineer writes contract tests and serialization tests
against them, should they need concrete examples. No proposed amendments are pending for this
phase (`docs/agents.md`, "Proposed amendments" section reads "None pending" as of Phase 2's
ratification).

## Dataset-list decision (human, not invented by dataset-engineer)

`docs/course-spec.md`'s "Dataset portfolio" section (lines 437-451) is where the spec names the
candidate set and its own recommendation:

> DBLP is the mandatory seed dataset. At least three additional datasets must be used in the
> implemented workflow. A strong submission uses five or more datasets and assigns each one a
> clear analytical role.
>
> For the collaboration research questions, the recommended minimum enrichment portfolio is DBLP
> plus OpenAlex, ORCID, and either Crossref or Semantic Scholar. ... OpenCitations, arXiv, S2ORC,
> and Papers with Code are optional enrichments rather than core requirements for the
> coauthorship analysis.

**Decision: DBLP + OpenAlex + ORCID + Crossref + Semantic Scholar** (5 datasets total, 4
enrichment). This takes both halves of the spec's "either/or" recommendation instead of choosing
one, which reaches the "five or more" strong-submission bar (spec line 437; see also lines 2823,
3032, 3054) while staying entirely inside the spec's own recommended core portfolio — none of the
explicitly optional datasets (OpenCitations, arXiv, S2ORC, Papers with Code) are added, so there
is no scope beyond what the spec already calls out as central to the coauthorship analysis.

`dataset-engineer`'s work order should name this list explicitly rather than leaving it to pick:
every source in it is named in the spec (table, lines 441-447, and the official-access links at
lines 3221-3227), so none is invented, and the reviewer's invented-source check has a fixed list
to verify against.

## Note: `sbt check` belongs to the domain-engineer step

In the verbatim work-order block above, "Run sbt check. Report sample serialized records, ..."
immediately follows the **domain-engineer** bullet list, not the dataset-engineer bullet list —
dataset-engineer has no Scala to compile. When splitting this into the two separate delegated work
orders the routing note above calls for, give dataset-engineer only its own bullets and the
dataset-list decision above; its gate is manifest validation plus bounded, idempotent scripts (see
the Gate section below, which already omits `sbt check` for this reason). Give domain-engineer its
own bullets plus `Run sbt check` and the report line.

## Gate (docs/course-spec.md, Phase 3)

- Every record has provenance.
- Wire-format contract tests pass.
- Dataset manifest validation passes.
- Sample scripts do not silently fetch large files.
- Pair ordering and time-window tests pass.
- The reviewer verifies that no dataset license, identifier, or source is invented.
