# Phase 4 repair-01: domain-engineer, missing core contracts

Assembled by the orchestrator per `docs/agent-runs/README.md`, "Repair records".

## Trigger

hadoop-engineer dispatch #1 returned `STATUS: BLOCKED-ON` with `BLOCKED-ON OWNER: domain-engineer`.
Its report is verbatim in `agent-report.md`, section 1. Evidence quoted from it:

> 1. **No MatchCandidate type or RecordKind.** ...
> 2. **CoauthorPairCandidate (Records.scala:130) lacks author positions** ...
> 3. **PublicationTeam (Records.scala:119) holds resolved researcherIds.** Hadoop runs before entity resolution, so it needs a mention-level team record ...
> 4. **WorkRecord has no fields for:** recordType, ee and url links, venue name when there is no venue ID, externalIds ..., and topicIds. AuthorMention has no affiliation IDs.
> 5. **No source author-profile record.** ... 11 records in the sample run.
> 6. **No VenueId function.**

Human decisions (from the human's answers to the orchestrator):
- Fix all six items now, including MatchCandidate. Entity resolution defines the real features in Phase 5.
- When the same source author appears twice on one paper, emit the pair with a flag instead of rejecting it.
- Accept the Windows test-only harness.

Item 7 (config-contract keys for Hadoop thresholds) was not requested. The thresholds stay as
required job settings.

## Blocked agent and owning agent

Blocked: hadoop-engineer. Owner: domain-engineer. Routed by the orchestrator.

## Work order given to the owner (verbatim)

````text
WORK ORDER: Phase 4, repair-01. Core contract changes requested by hadoop-engineer (BLOCKED-ON domain-engineer). The human approved all six items, with the decisions noted below.

Context: hadoop-engineer built the Phase 4 MapReduce jobs in `modules/hadoop/**` (see `docs/agent-runs/phase-04/prompt.md` for the work order). It is blocked because `modules/core` lacks contracts. Your scope is `modules/core/**` only, including the contract tests in `modules/core/src/test/**`. Do not edit `modules/hadoop/**`. hadoop-engineer adapts to your changes afterwards. If a change breaks hadoop compilation or tests, `sbt check` will fail. In that case, keep the core change, report the exact compile and test errors, and return BLOCKED-ON hadoop-engineer. Do not edit hadoop to fix it.

The items, quoted from hadoop-engineer's evidence (files are modules/core/src/main/scala/scholarchain/core/model/Records.scala and SchemaVersions.scala, plus ids/StableIds.scala):

1. **MatchCandidate record and RecordKind** (new, "match-candidate-v1" or whatever your versioning convention dictates). Requested fields:
   - a candidate ID from a stable ID function
   - candidateType: work-work or mention-mention (an enum)
   - leftId and rightId, in canonical order
   - left and right source datasets
   - blockingFamily and blockingKey
   - features: Map[String, Double], finite values only
   - featureVersion
   - provenance

   The human decided this contract is added now, even though entity-resolution-engineer will define the real feature set and blocking policy in Phase 5. Keep the feature map open (named features plus featureVersion) so Phase 5 can extend it without a breaking schema change. Validation must reject non-finite values, non-canonical ordering, and missing provenance. MatchCandidate carries no outcome or score, because it is a candidate and not a decision.
2. **CoauthorPairCandidate** (Records.scala:130) needs `positionA: Int` and `positionB: Int`. Validate that `MentionId.of(workId, positionX)` matches mentionX (or the equivalent under your ID rules), and that the position order is consistent with the canonical pair order. **Human decision:** when the same source author appears twice on one paper (repeated name), the pair is emitted, not rejected, and carries a flag. Add a field for this, for example `sameSourceAuthor: Boolean` or a typed flags set, whichever fits your conventions. Document its meaning.
3. **Mention-level publication team.** PublicationTeam (Records.scala:119) holds resolved researcherIds, but Hadoop runs before entity resolution. Add a mention-level team record with workId, year, ordered mentionIds, teamSize, and provenance, with its own RecordKind. Validate that teamSize equals the mention count and that the ordering is consistent with positions. Do not break the existing PublicationTeam unless you judge it should be renamed or versioned. Explain your choice.
4. **WorkRecord and AuthorMention fields.** Add these where they are missing:
   - WorkRecord: recordType (the source record type, such as the DBLP article or inproceedings element), ee and url links, venue name when there is no venue ID, externalIds (source-specific IDs such as S2 `externalids.DBLP`, keyed by namespace), and topicIds.
   - AuthorMention: affiliation IDs.

   These must be optional or empty-able so that sources without them stay valid. Bump schema versions per your convention.
5. **Source author-profile record.** This is new. It is for OpenAlex authors, Semantic Scholar authors, and ORCID records, which are currently rejected for lack of a contract. It needs the source author ID and namespace, display name and name variants, external IDs (ORCID and others), affiliation IDs, and provenance. It is not a canonical researcher.
6. **VenueId stable ID function**, parallel to WorkId and the others. Hadoop currently invents `dblp-venue:<key prefix>`. Define the canonical namespacing.

Constraints:
- Every new or changed record keeps full provenance. A record without provenance is rejected, never defaulted.
- Wire codecs round-trip.
- Schema versions are bumped per your existing convention.
- Every behavior change has a contract test that fails without it.
- Nothing is hardcoded.
- Do not invent identifier formats you cannot justify. Record assumptions.
- Run `sbt check` after your last change and report its actual output. Do not stage or commit.

Final report: use the structured format from docs/agents.md. In it, give the exact final signatures (fields, types, RecordKind strings, and ID function signatures) of every new or changed type. hadoop-engineer will receive that section verbatim.
````

## Owner's final report (verbatim)

````text
STATUS: BLOCKED-ON

OWNER: domain-engineer
WORK ORDER: Phase 4, repair-01. Core contract changes requested by hadoop-engineer (items 1 to 6, human-approved).

## 1. Summary
All six contract changes are in `modules/core`, and all 192 core tests pass. `sbt check` fails because `modules/hadoop` no longer compiles against the new contracts (7 errors, all where hadoop builds the changed records). As the work order says, I kept the core change and did not edit hadoop: BLOCKED-ON hadoop-engineer.

## 2. Artifacts changed (all within `modules/core/**`)
Paths below are relative to `C:\Users\konum\Documents\scholarchain\modules\core\`.
- modified `src/main/scala/scholarchain/core/model/Records.scala`
- modified `src/main/scala/scholarchain/core/model/Enums.scala`
- modified `src/main/scala/scholarchain/core/model/SchemaVersions.scala`
- modified `src/main/scala/scholarchain/core/ids/StableIds.scala`
- modified `src/main/scala/scholarchain/core/validation/Validation.scala`
- modified `src/test/scala/scholarchain/core/{Fixtures,WireContractSpec,ValidationSpec,StableIdsSpec,EnumWireSpec}.scala`
- created `src/test/resources/wire/v2/{work-record,work-record-openalex,work-record-s2,author-mention,coauthor-pair-candidate,coauthor-pair-candidate-same-source-author}.json`
- created `src/test/resources/wire/v1/{publication-mention-team,match-candidate,source-author-profile,source-author-profile-s2}.json`
- unchanged on purpose: `wire/v1/{work-record,author-mention,coauthor-pair-candidate}.json` stay as history. A test asserts they are now rejected.

## 3. Tests/commands run
- `sbt -no-colors core/test` (first run, before the frozen files existed): exit 1. `Tests: succeeded 182, failed 10`. All 10 failures were "missing frozen example". I reviewed the printed encodings by hand, then wrote the files.
- `sbt -no-colors core/scalafmt core/Test/scalafmt`: exit 0. "Reformatted 3 Scala sources" and "Reformatted 2 Scala sources". Core only; I did not run `sbt fmt` because it would touch hadoop files.
- `sbt -no-colors check`: **exit 1**. Root format check, verifyBuildPins ("11 dependencies pinned") and verifySourceCoverage ("all 46 Scala/Java sources are checked") passed, and core main and test compiled. Then:
  ```
  [error] WorkBuilder.scala:73:21  missing argument for parameter affiliationIds of method apply in object AuthorMention
  [error] WorkBuilder.scala:91:29  missing argument for parameter recordType of method apply in object WorkRecord
  [error] WorkBuilder.scala:105:33 Ambiguous given instances: ... Validator[A] (cascade of :91)
  [error] WorkBuilder.scala:106:34 Not found: w        (cascade)
  [error] WorkBuilder.scala:110:14 Not found: es       (cascade)
  [error] PairExpansion.scala:103:90 Found: (prov : Provenance) Required: Int
  [error] PairExpansion.scala:104:35 Ambiguous given instances: ... (cascade of :103)
  [error] 7 errors found
  [error] (hadoop / Compile / compileIncremental) Compilation failed
  ```
  `markTestRun` did not run, so the marker was not updated.
- `sbt -no-colors core/test`: exit 0. `Total number of tests run: 192`, `Suites: completed 5, aborted 0`, `Tests: succeeded 192, failed 0`.
- `sbt -no-colors core/scalafmtCheck core/Test/scalafmtCheck`: exit 0, both `[success]`.

## 4. Gate status
| Gate | Status | Evidence |
|---|---|---|
| Contract and schema-version tests | PASS | core/test 192/192 |
| `sbt check` | FAIL | hadoop compile errors above |
| Provenance validation | PASS | "new records without provenance are rejected", plus the WireContractSpec missing/null provenance tests for all 4 new kinds |
| Pair ordering | PASS | MatchCandidate non-canonical order and self-pair tests; pair-candidate v2 position tests |
| Time windows | PASS | existing tests unchanged and passing |
| Code review | pending | |

## 5. BLOCKED-ON
- BLOCKED-ON OWNER: hadoop-engineer
- BLOCKED-ON EVIDENCE: the `sbt check` errors above, in `modules/hadoop/src/main/scala/scholarchain/hadoop/common/WorkBuilder.scala:73,91` and `modules/hadoop/src/main/scala/scholarchain/hadoop/teams/PairExpansion.scala:103`.
- Minimal changes needed in hadoop:
  1. Add the new fields to the `AuthorMention` and `WorkRecord` constructors.
  2. Build `CoauthorPairCandidate` with its positions and `sameSourceAuthor`.
  3. Use `VenueId` instead of hand-built venue IDs.
  4. Emit the new records.
  5. Adapt the hadoop tests.

## 6. Open issues

### Final signatures (paste verbatim to hadoop-engineer)

```scala
// ---- scholarchain.core.model (Enums.scala)
enum MatchCandidateType(val wire: String):
  case WorkWork       extends MatchCandidateType("WORK_WORK")
  case MentionMention extends MatchCandidateType("MENTION_MENTION")

enum SourceAuthorNamespace(val wire: String, val prefix: String):
  case DblpPerson      extends SourceAuthorNamespace("dblp_person", "dblp-person")
  case OpenAlex        extends SourceAuthorNamespace("openalex", "openalex-author")
  case SemanticScholar extends SourceAuthorNamespace("semantic_scholar", "s2-author")
  case Orcid           extends SourceAuthorNamespace("orcid", "orcid-record")

// ---- RecordKind (SchemaVersions.scala); 22 kinds, supported = current only
Work                   "work-v2"                      (was work-v1)
AuthorMention          "author-mention-v2"            (was author-mention-v1)
CoauthorPairCandidate  "coauthor-pair-candidate-v2"   (was coauthor-pair-candidate-v1)
PublicationMentionTeam "publication-mention-team-v1"  (new)
MatchCandidate         "match-candidate-v1"           (new)
SourceAuthorProfile    "source-author-profile-v1"     (new)
// all other kinds unchanged

// ---- Records.scala
final case class AuthorMention(
    mentionId: String, workId: String, position: Int, rawName: String, normalizedName: String,
    sourceAuthorId: Option[String], orcid: Option[String], affiliationNames: Vector[String],
    affiliationIds: Vector[String],              // NEW: namespaced institution IDs, distinct
    provenance: Provenance)

final case class WorkRecord(
    workId: String, source: SourceType, sourceRecordId: String,
    recordType: Option[String],                  // NEW: source record type as given (DBLP element name, OpenAlex type)
    title: String, normalizedTitle: String, year: Option[Int],
    venueId: Option[String],                     // now must satisfy VenueId.isValid
    venueName: Option[String],                   // NEW: printed venue name, with or without venueId
    doi: Option[String], arxivId: Option[String],
    eeLinks: Vector[String],                     // NEW: DBLP ee, source order
    urls: Vector[String],                        // NEW: DBLP url, source order (may be dblp-relative)
    externalIds: Map[String, String],            // NEW: namespace -> id; keys "doi"/"arxiv" forbidden;
                                                 //      values under dblp/openalex/s2 must be WorkId-normalized
    authors: Vector[AuthorMention],              // now must be in position order: authors(i).position == i+1
    topicIds: Vector[String],                    // NEW: namespaced, distinct
    abstractTextRef: Option[String], provenance: Provenance)

final case class PublicationMentionTeam(
    workId: String, year: Option[Int],
    mentionIds: Vector[String],                  // mentionIds(i) == MentionId.of(workId, i+1)
    teamSize: Int,                               // == mentionIds.size, >= 1
    provenance: Provenance)

final case class CoauthorPairCandidate(
    workId: String, year: Option[Int],
    mentionA: String, mentionB: String,          // mentionA < mentionB (CanonicalOrder)
    positionA: Int,                              // NEW: mentionA == MentionId.of(workId, positionA)
    positionB: Int,                              // NEW: mentionB == MentionId.of(workId, positionB)
    teamSize: Int,                               // >= 2; 1 <= positions <= teamSize
    sameSourceAuthor: Boolean,                   // NEW: see meaning below
    provenance: Provenance)

final case class MatchCandidate(
    candidateId: String,                         // MatchCandidateId.of(...)
    candidateType: MatchCandidateType,
    leftId: String, rightId: String,             // canonical order, no self-pair; WorkIds or MentionIds per type
    leftSource: SourceType, rightSource: SourceType,  // swap together with the IDs
    blockingFamily: String,                      // version-token syntax
    blockingKey: String,                         // non-blank
    features: Map[String, Double],               // names ^[A-Za-z][A-Za-z0-9_.-]{0,127}$, finite values, may be empty
    featureVersion: String,                      // version token
    provenance: Provenance)

final case class SourceAuthorProfile(
    profileKey: String,                          // SourceAuthorKey.of(namespace, sourceAuthorId)
    namespace: SourceAuthorNamespace,
    sourceAuthorId: String,                      // normalized (SourceAuthorKey.normalize)
    displayName: String,                         // non-blank
    nameVariants: Vector[String],
    externalIds: Map[String, Vector[String]],    // each list non-empty, distinct, trimmed; "orcid" values must be valid iDs
    affiliationIds: Vector[String],              // namespaced, distinct
    affiliationNames: Vector[String],
    provenance: Provenance)                      // sourceDataset must match namespace
                                                 // (dblp_person->dblp, openalex->openalex,
                                                 //  semantic_scholar->semantic_scholar, orcid->orcid)

// ---- scholarchain.core.ids (StableIds.scala)
enum VenueNamespace(val prefix: String):
  case DblpStream extends VenueNamespace("dblp-venue")
  case OpenAlex   extends VenueNamespace("openalex")
object VenueId:
  def normalize(ns: VenueNamespace, raw: String): Either[String, String]
  def fromSource(ns: VenueNamespace, raw: String): Either[String, String]   // "<prefix>:<normalized>"
  def fromDblpKey(dblpKey: String): Either[String, String]                  // "dblp-venue:" + key minus last segment
  def isValid(id: String): Boolean
object SourceAuthorKey:
  def normalize(ns: SourceAuthorNamespace, raw: String): Either[String, String]
  def of(ns: SourceAuthorNamespace, raw: String): Either[String, String]    // "<ns.prefix>:<normalized>"
  def isValid(key: String): Boolean
object MatchCandidateId:
  def memberValid(candidateType: MatchCandidateType, id: String): Boolean
  def of(candidateType: MatchCandidateType, id1: String, id2: String,
         blockingFamily: String, blockingKey: String, featureVersion: String): Either[String, String]
  def isValid(id: String): Boolean                                           // ^mc:v1:[0-9a-f]{32}$
```

### ID formulas
- **MatchCandidateId:** `"mc:v1:" + Digest.fields("scholarchain/match-candidate/v1", Seq(type.wire, canonA, canonB, blockingFamily, blockingKey, featureVersion))`. The order of the two IDs does not matter. The same pair found in two blocks gets two candidate IDs. Frozen test value: `mc:v1:9f4c83cfa90b14cb76cf7571e302846a`.
- **VenueId**, no hashing:
  - DBLP: `dblp-venue:<key without last segment>`, so `journals/scsynth/QuorvaneTA19` gives `dblp-venue:journals/scsynth`.
  - OpenAlex: `openalex:S<digits>`, with the URL prefix stripped and upper-cased.
  - Venues known only by name get no ID. Their name goes in `WorkRecord.venueName`.
- **SourceAuthorKey normalization:**
  - OpenAlex: `A<digits>`, using `ResearcherId.fromOpenAlex` rules.
  - Semantic Scholar: `[A-Za-z0-9]+`, trimmed.
  - ORCID: `ResearcherId.normalizeOrcid`.
  - DBLP person: the name trimmed, non-empty, with no control characters.
- **Prefixes:** they are chosen so a profile key can never be valid as a WorkId or ResearcherId. A test asserts this.
- **Pair canonicalization (unchanged):** UTF-8 byte order of the mention IDs. The positions follow their mentions, so `positionA > positionB` is valid. In the W1 fixture, mention 2 sorts first.

### What `sameSourceAuthor` means
It is `true` when both mentions have the same non-empty `sourceAuthorId`, compared as exact strings. It is a source observation, not an identity decision:
- The pair is emitted with the flag, not rejected.
- Core cannot verify the flag, because the pair record has no source author keys.
- Spark must not count a flagged pair as a collaboration without an entity-resolution decision.

### Sample records
The frozen JSON files listed in section 2.

### Why `PublicationTeam` was not renamed
`PublicationTeam` (resolved researchers, used by Spark) is unchanged. I added a separate `PublicationMentionTeam`:
- The two belong to different stages and use different ID spaces.
- Renaming would break a frozen v1 contract for no gain.
- A work with zero authors gets no mention-team record (`teamSize >= 1`).

### Other decisions and risks
- **Old v1 data is not readable.** The v1 forms of work, author-mention and pair-candidate cannot be read by this build. This is recorded in `RecordKind` and tested.
- **Stricter venue checks.** `Venue.venueId` and `WorkRecord.venueId` are now validated with `VenueId.isValid` instead of the generic namespaced check. I did not bump `venue-v1`, because its shape is unchanged and no outputs had been accepted yet.
- **GraphNode not tightened.** `GraphNode` Venue nodes still use the generic namespaced check. That is left for a later change.
- **Feature-map ordering.** uPickle may write `features` maps with more than 4 entries in hash order. If byte-identical output matters, the producer should sort keys.

### Assumptions (UNVERIFIED)
- A DBLP key without its last segment identifies the venue stream. dataset-engineer should confirm this against DBLP documentation.
- S2 author IDs are alphanumeric.
- The new prefixes (`openalex-author`, `s2-author`, `orcid-record`) are new. I chose them so profile keys stay separate from work and researcher IDs. `dblp-person` was already used as an anchor key in core.
- `recordType`, `eeLinks` and `urls` are stored as given, not normalized.

### Hadoop adaptations required
- **`WorkBuilder`:** add the new fields; fill `recordType`, `eeLinks`, `urls`, `venueName`, `externalIds` (S2 `externalids.DBLP` under `dblp`), `topicIds`, and `affiliationIds`; keep authors in position order.
- **`PairExpansion`:** fold `GeneratedPair`'s positions and flag into the record. Per the human decision, write flagged pairs to `pairs/`, not `rejects/` (this changes what `modules/hadoop/README.md:81-82` describes).
- **`DblpNormalizer.scala:122`:** use `VenueId.fromDblpKey`.
- **OpenAlex venues:** use `VenueId.fromSource(VenueNamespace.OpenAlex, ...)`.
- **New records:** emit `PublicationMentionTeam`, `MatchCandidate` (job 5), and `SourceAuthorProfile` for OpenAlex authors, S2 authors and ORCID records. These are currently rejected as UNSUPPORTED_NO_CORE_CONTRACT.
- **Tests:** update the affected tests, for example `DblpParseSpec:77` and `PairExpansionSpec:68`.

### Later downstream owners
- **entity-resolution-engineer:** `MatchCandidate`, `SourceAuthorProfile`, the meaning of `sameSourceAuthor`, and the feature names under `featureVersion`.
- **spark-engineer:** pair-candidate v2 and `PublicationMentionTeam`.
- **test-engineer:** adversarial cases (repeated authors, positions out of order).
- **dataset-engineer:** confirm the DBLP stream-key assumption.

### Configuration
No configuration contract changed. The Hadoop thresholds named in `modules/hadoop/README.md:96` were not requested in this work order and remain open.

### Declined requests
None. I made no edits to `modules/hadoop/**`.

## 7. Handoff to orchestrator
- **Next:** route a hadoop-engineer work order with section 6's signatures and adaptation list, then rerun `sbt check`.
- **Review:** after that, send to code-reviewer (core diff and hadoop adaptation).
- **Human decisions needed:**
  - Confirm or replace the new profile-key prefixes and the `dblp-venue:<stream key>` scheme before they are frozen by data.
  - Confirm that v1 of the three changed kinds is deliberately not readable.

NEXT GATE: hadoop-engineer adaptation, then `sbt check` passes (marker freshness checked by the orchestrator), then code-reviewer.
````

## Gate rerun evidence

domain-engineer's own gate passed (`core/test` 192/192, core scalafmt checks). Its `sbt check`
failed on the hadoop compile errors above, which was the expected cross-owner break. The
orchestrator did not run `sbt check` itself while the next agent was building. The gate was
re-established by the blocked agent's rerun below. The orchestrator's FRESH marker check after that
rerun is in `commands.md`.

## Blocked-agent rerun (fresh context): hadoop-engineer dispatch #3

Work order (verbatim):

````text
WORK ORDER: Phase 4, repair-01 follow-up. hadoop-engineer rerun in a fresh context (orchestrator dispatch #3).

## Background
The Phase 4 work order is `docs/agent-runs/phase-04/prompt.md`. Read it, including its Gate section.

A previous hadoop-engineer run built five MapReduce jobs in `modules/hadoop/**` (see `modules/hadoop/README.md`):
- dblp-extract and source-normalize feed identifier-keys, blocking and team-pairs.
- They run on LocalJobRunner over `datasets/samples/**`, with a test-only Windows harness under `src/test/scala/scholarchain/hadoop/testkit/`. The human has accepted that harness.

That run returned BLOCKED-ON domain-engineer for missing core contracts. domain-engineer has now changed `modules/core`. `sbt check` currently FAILS because hadoop no longer compiles:
```
WorkBuilder.scala:73:21  missing argument for parameter affiliationIds of method apply in object AuthorMention
WorkBuilder.scala:91:29  missing argument for parameter recordType of method apply in object WorkRecord
WorkBuilder.scala:105-110 cascades
PairExpansion.scala:103:90 Found: (prov : Provenance) Required: Int
PairExpansion.scala:104:35 cascade
```

## Human decisions (binding)
1. **Job 5 (MatchCandidate feature construction) is built now**, using the new `MatchCandidate` contract. entity-resolution-engineer will define the real feature set and blocking policy in Phase 5.
   - Implement only clearly mechanical features, for example exact identifier equality, normalized-title equality, year delta, same venue ID, shared normalized coauthor-name count, and initials compatibility.
   - Put them under a hadoop-declared `featureVersion`, document every feature in the README and in ASSUMPTIONS, and do not present them as match policy.
   - MatchCandidate carries no score or decision.
   - Keep blocks bounded and reuse the existing caps.
2. **Pairs where the same source author appears twice on one paper are emitted to `pairs/` with `sameSourceAuthor = true`, not rejected.** Count them with a counter. Update the README (it currently says rejects/, around lines 81-82).
3. The Windows test harness is accepted. Keep it test-only.

## New core contracts (verbatim from domain-engineer's report)
[The "Final signatures" block from domain-engineer's report above, reproduced in the work order unchanged.]
Read the actual source in `modules/core` for the validation rules. It is authoritative over this summary.

Note from domain-engineer: uPickle may serialize `features` maps with more than 4 entries in hash order. Your output must stay byte-deterministic, so write the features sorted, or otherwise prove determinism.

## Adaptations required
- **WorkBuilder:** fill recordType, eeLinks, urls, venueName, externalIds (for example S2 `externalids.DBLP` under `dblp`), topicIds, and affiliationIds when present. Authors must be in position order.
- **DblpNormalizer** (around line 122): use `VenueId.fromDblpKey`. For OpenAlex venues, use `VenueId.fromSource(VenueNamespace.OpenAlex, …)`.
- **PairExpansion and TeamPairJob:** write positions and `sameSourceAuthor` (decision 2). Emit `PublicationMentionTeam` per retained work. Pair records must carry positions, which closes the earlier gate FAIL.
- **SourceAuthorProfile:** emit it for OpenAlex authors, S2 authors and ORCID records. The previous run rejected 11 such records as UNSUPPORTED_NO_CORE_CONTRACT.
- **Job 5:** the MatchCandidate job (decision 1).
- **Graph export layout:** include the new kinds.
- Update the affected tests (for example DblpParseSpec:77, PairExpansionSpec:68), add feature tests for every new behavior, and update `modules/hadoop/README.md`.

## Constraints (unchanged from dispatch #1)
- **Scope:** `modules/hadoop/**` only. No AWS or EMR, and no EMR smoke script.
- **Shared types:** if you need anything more in `core`, return BLOCKED-ON domain-engineer with the exact spec. Do not create substitute cross-module types.
- **Build:** build changes go to BLOCKED-ON build-engineer.
- **No hardcoding:** thresholds, caps, partition counts, paths, run ID and snapshot come from job settings or arguments. They stay as required `-D` settings; a core config contract for them is not part of this work order.
- **Local outputs:** write them only under `modules/hadoop/target/` or a temp directory.
- **Gate evidence:** re-evidence every Gate item from prompt.md with the local run, including repeat-run byte equivalence and provenance on all output kinds.
- **Finish:** run `sbt check` after your last source change and report its actual output. Do not stage or commit.

## Final report
Use the structured format from docs/agents.md. Also give the work order's report items from actual output:
- the job graph (now 6 jobs)
- mapper and reducer key-value contracts
- partition counts
- counters per job
- rejected records
- output paths
- maximum observed team size
- largest pair expansion
- largest observed blocking group
- the MatchCandidate count and feature list
````

Orchestrator note: the bracketed line above stands for the signatures block. The work order
carried it verbatim, and it is identical to the "Final signatures" block in domain-engineer's
report in this file. It is not repeated here, to avoid duplication.

The final report from the rerun is in `agent-report.md`, section 2 (STATUS: COMPLETE, `sbt check`
exit 0, core 192, hadoop 72). Orchestrator check after it: marker FRESH, exit 0 (`commands.md`).

## Outcome

Resolved. The core contracts exist. hadoop builds against them, and all six jobs, including
match-candidates, run on the samples.
