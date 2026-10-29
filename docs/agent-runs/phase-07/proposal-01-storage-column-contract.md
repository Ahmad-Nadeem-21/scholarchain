# Phase 7 D-30 item 2: storage-engineer column-classification proposal

The orchestrator assembled this from the subagent's read-only report. It is model output, not a human decision. It is awaiting the human's confirmation.

**Status:** BLOCKED-ON human. The classification awaits confirmation.

**Verification:** no file under `modules/**`, `tests/**`, `build.sbt` or `project` is newer than `decisions.md`, where D-30 was recorded just before dispatch.

## Findings that shape the proposal

- **The 21 refused columns** are exactly the Spark columns that the strict core records (`@allowUnknownKeys(false)`) or the field-by-field decoders do not know.
- **The other 10 loaded tables** carry no extra columns.
- **Silently dropped columns.** These columns are accepted today but dropped with no stated reason, and each is classified below:
  - Work: `memberWorkIds`, `sourceDatasets`, `primaryProvenance`;
  - Researcher: `nameVariants`;
  - mention: `affiliationIds`;
  - metrics: `maximumTeamWorkIds` and the row `provenance`.
- **The read side refuses unknown `m_*` metric names.** Every new per-window metric therefore needs a read-decoder change.
- **`NodeHash` covers all properties.** Adding a property changes the hash of every node with that label. It causes no property removals, because removal works by comparing property names.

## Classification

### `nodes/researchers` (12 columns)

| Column | Today | Proposal |
|---|---|---|
| researcherId | node ID | ID |
| displayName | stored | STORE (unchanged) |
| nameVariants | dropped | IGNORE: a list of personal names; the mention nodes already hold each rawName; unbounded |
| externalIds | stored as `externalIdsJson` | STORE (unchanged). Privacy: see below. |
| identityPolicyVersion | stored | STORE (unchanged) |
| provenance | stored as `prov_*` | STORE (unchanged) |
| mentionIds | REFUSED | IGNORE: derivable from RESOLVES_TO; unbounded. Checked by count (C2). |
| mentionCount | REFUSED | **STORE** `mentionCount` (Whole, >= 1). Read view: `ResearcherView`. |
| identityStatus | REFUSED | **STORE** `identityStatus` (Text). Read view: `ResearcherView`. Closed set: LINKED, LINKED_WITH_INTERNAL_DISAGREEMENT, CONFLICT_CANDIDATE, UNRESOLVED_CANDIDATE, REJECTED_ONLY, NO_CANDIDATE. |
| sourceDatasets | REFUSED | **STORE** `sourceDatasetsJson` (a sorted JSON array of core `SourceType` values, at most 4). Read view: `ResearcherView`. |
| anchorKind | REFUSED | IGNORE: pipeline-internal ID-formula input |
| anchorKey | REFUSED | IGNORE: pipeline-internal, and a name-derived key, so it is extra personal data |

### `nodes/works` (17 columns, all handled today)

- **Unchanged:** ID; title and normalizedTitle; year; yearFromOtherMember; recordType, venueName, doi, arxivId; memberCount; primaryMentionCount; provenance.
- **Carried by edges:** venueId is on PUBLISHED_IN and topicIds is on HAS_TOPIC (IGNORE).
- **Dropped:**
  - memberWorkIds: IGNORE. The list is in S3 `nodes/source_works`, and the count is stored.
  - primaryProvenance: IGNORE, because the primary record is `canonicalWorkId`. Not confirmed: how a WorkId encodes its dataset.
  - **sourceDatasets: decision D2** (below).

### `nodes/author_mentions` (16 columns)

| Column | Today | Proposal |
|---|---|---|
| mentionId | ID | ID |
| workId, position, rawName, normalizedName, sourceAuthorId, orcid, provenance | stored | STORE (unchanged) |
| affiliationIds | dropped | IGNORE: carried by AFFILIATED_WITH, and also in S3 (decision D4) |
| mentionSource | REFUSED | IGNORE: duplicates `prov_sourceDataset` (check C5) |
| workSource | REFUSED | **STORE** `workSource` (Text, a core `SourceType`). It gives `sourceAuthorId` its namespace. No read view (there is no mention template). |
| researcherId | REFUSED | IGNORE: it is the end of the RESOLVES_TO edge (check C1) |
| clusterSize | REFUSED | IGNORE: duplicates Researcher.mentionCount (check C2) |
| resolutionStatus, matchOutcome, confidence | REFUSED | IGNORE on the node: identical values are already stored on RESOLVES_TO (check C4, plus enum and range). Decision D1. |

### `nodes/venues`, `nodes/institutions`, `nodes/topics` (12 columns)

All columns are already stored. Unchanged.

### Relationship tables (46 columns)

All columns are already handled. Unchanged.

| Table | Columns |
|---|---|
| authored | 8 |
| resolves_to | 9 |
| published_in | 6 |
| has_topic | 6 |
| affiliated_with | 6 |
| coauthor | 11 |

`edgeType` and `windowKey` are validated and not stored. Evidence is stored as `evidenceCount`, `evidenceIdsJson` (first 20), `evidenceTruncated`, `evidenceTable` and `evidenceKey`.

### `metrics/researcher` (25 columns, per-window `m_<start>_<end>_<metric>`)

**Already handled (17).**
- Key columns: researcherId, window, windowKey.
- Stored: P, C, T, A, M, W, componentId, communityId, bridgeScore, bridgeMethod, coreness, metricVersion.
- Dropped: provenance (checked against the run) and maximumTeamWorkIds (decision D3).

**New STORE (8).** All are read through `WindowMetricsView`.

| Column | Type | Check |
|---|---|---|
| componentSize | Whole | >= 1 |
| inLargestComponent | Bool | Cannot be derived, because the component tables are not loaded. |
| communitySize | Whole, optional | Present exactly when communityId is present. >= 1. |
| crossCommunityDegree | Whole | <= C |
| crossCommunityWeight | Whole | <= W |
| otherCommunitiesConnected | Whole | <= crossCommunityDegree |
| maximumTeamWorkCount | Whole | >= 1 |
| oversizeWorkCount | Whole | <= P. It keeps visible the oversize-team works that P counts but C and W exclude. |

The metrics stay separate and are never combined into a score.

### Listed but not loaded

The following are listed but not loaded, and nothing changes:
- `edges/coauthor_support`, the evidence pointer target;
- `components/members` and `communities/members`. Their per-researcher content is covered by `metrics/researcher`, now including the sizes. The seeds are IGNORE, as pipeline-internal.

## Summary

| Table | Columns | Already handled | New STORE | New IGNORE |
|---|---|---|---|---|
| nodes/researchers | 12 | 6 | 3 | 3 |
| nodes/works | 17 | 17 | 0 (D2: +1) | 0 |
| nodes/author_mentions | 16 | 9 | 1 | 6 |
| venues, institutions, topics | 12 | 12 | 0 | 0 |
| relationships (6 tables) | 46 | 46 | 0 | 0 |
| metrics/researcher | 25 | 17 | 8 (D3: +1) | 0 |
| **Total (13 tables)** | **128** | **107** | **12** | **9** |

The 12 new STORE columns plus the 9 new IGNORE columns account for all 21 refused columns.

## Implementation shape

1. **`GraphColumnContract`.** One explicit `Vector[ColumnRule]` per loaded table. Each rule has a disposition: `Id`, `Endpoint`, `Store(prop, type)`, `Validated(reason)` or `Ignore(reason)`. Reasons are required.
2. **A gate before decoding.** It refuses:
   - an unlisted column;
   - a missing non-nullable column;
   - a null in a non-nullable column.

   After the gate, Ignore and Validated columns are dropped before the core decode. The new STORE columns are read with strict `JsonFields`.
3. **Cross-checks.** All problems are reported, and nothing is repaired.

   | Check | Rule |
   |---|---|
   | C1 | A mention's `researcherId` equals the toId of its RESOLVES_TO edge. |
   | C2 | `mentionCount` equals each mention's `clusterSize`, and equals the number of mentions that resolve to the researcher. |
   | C4 | A mention's resolution fields equal those on its RESOLVES_TO edge. |
   | C5 | `mentionSource` equals the provenance source dataset. |
   | C6 | `identityStatus` and `clusterSize` are consistent with Spark's documented rule. |
   | C7 | The metric ranges listed above. |

   C3 (the `mentionIds` set) is not proposed, because it is redundant.
4. **Storage tests.** These cover:
   - each STORE column produces its property;
   - each IGNORE column is dropped and recorded;
   - an unlisted column is refused (this is the D-30 probe);
   - each cross-check and each bad value is refused;
   - hashes, and removal of a dropped window's new properties.
5. **Real-schema completeness (test-engineer, `tests/**`).** For each of the 13 tables, `GraphColumnContract.columns(table)` equals the real Spark DataFrame columns.

## Effects

- **Hashes.** Researcher and AuthorMention hashes change, and so do metrics properties. Venue, Institution, Topic and all relationships are unchanged. Work hashes change only if D2 is accepted.
- **Deletion plan.** It records additions only. When a later run drops a window, all of that window's `m_<w>_*` properties are removed, including the 8 new ones. The proposal assumes no live graph exists yet.
- **Property count.**
  - The number of per-window properties goes from 12 to 20, or 21 with D3.
  - At the cap of 32 windows, a Researcher node can carry about 650 properties.
  - The Neptune limits page lists a 55 MB cap per property value but no cap on the number of properties per node (https://docs.aws.amazon.com/neptune/latest/userguide/limits.html, read 2026-10-26).
  - The bounded AWS profile should measure a wide node.
- **Read views.**
  - `ResearcherView` gains `identityStatus`, `mentionCount` and `sourceDatasets`.
  - `WindowMetricsView` gains the 8 metrics, with `communitySize` optional.
  - The template text is unchanged.
  - There is no mention view. A mention template is a Phase 8 candidate.

## Decisions for the human

- **D1.** For the resolution fields on the mention node, IGNORE is proposed, because the same values are stored on RESOLVES_TO and C4 enforces equality. The alternative is to also STORE them on the node.
- **D2.** For `Work.sourceDatasets`, proposed: STORE as `sourceDatasetsJson`. This changes Work hashes.
- **D3.** For `metrics.maximumTeamWorkIds`, proposed: STORE as `m_<w>_maximumTeamWorkIdsJson`. It is the evidence behind M, so each ID is checked against the loaded Works, and the value is kept under 8192 characters. The alternative is to leave it in S3.
- **D4.** For the mention's `affiliationIds`, proposed: IGNORE. The alternative is STORE as `affiliationIdsJson`.
- **D5.** For the `identityStatus` value set, proposed: a storage-local closed set. A new status then refuses the run. The alternative is a core enum, which would be a separate domain-engineer dispatch.

## Not confirmed from source

- The Parquet physical types (int or long). Either way, storage stores `Whole(Long)`.
- Why `mentionSource` and `workSource` can differ.
- Whether a WorkId encodes its dataset.
- The value of `representativeWorkLimit`, which sizes D3.
- The domain of `identityStatus`.

## Privacy (re-flagged; S3a decisions, not part of this change)

- **Already stored:**
  - AuthorMention nodes hold `rawName`, `normalizedName`, `sourceAuthorId` and `orcid`.
  - Researcher nodes hold `displayName` and `externalIdsJson`, which contains ORCID and source author keys.
- **Who can read them.** These are readable through any read-only graph credential. The read port exposes only `displayName`.
- **Needed:** human confirmation that these properties persist.
- **What the new STORE columns add:** counts, enums, dataset names and metrics only.
