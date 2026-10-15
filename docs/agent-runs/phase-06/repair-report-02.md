# Phase 6 repair report 02: domain-engineer, read-only report recovery for repair-01 (M2, m10)

Assembled by the orchestrator from the subagent's final report, verbatim. It is agent-generated and is not a human decision.

This file is an addendum to `repair-report.md`, which stays unchanged as the historical record. That file records that the original repair-01 dispatch crashed before it delivered a final report, and it marks the repair Open. This addendum archives the report that was recovered later, on 2026-10-13. The agent was not asked to redo the repair. It was asked to read the code on disk and report on it.

## Context

- A fresh domain-engineer dispatch ran on 2026-10-13 in a new context, with a **read-only** work order.
- It was forbidden to use Write or Edit, to run scalafmt, or to run any sbt task that rewrites sources. It was also told not to rerun `sbt check`, because the orchestrator already held the full run from that day (recorded in `repair-report.md`).
- It was told not to trust or search for anything from the crashed session, and to work only from the code on disk, citing file:line.
- It was told to report BLOCKED-ON for anything the code alone could not settle.
- The human wrote the work order. The orchestrator turned it into the dispatch and added the verification evidence and constraints above.

## Orchestrator verification after the report

Command:

```text
git -C <repo> status --porcelain
```

Output (exit 0): identical to the tree before the dispatch. The only new path is this phase's `docs/agent-runs/phase-06/`, which the orchestrator writes.

```text
 M modules/core/src/main/scala/scholarchain/core/ids/StableIds.scala
 M modules/core/src/main/scala/scholarchain/core/model/Records.scala
 M modules/core/src/main/scala/scholarchain/core/validation/Validation.scala
 M modules/core/src/test/scala/scholarchain/core/ValidationSpec.scala
?? docs/agent-runs/phase-06/
?? modules/core/src/test/scala/scholarchain/core/ResearcherAnchorSpec.scala
?? modules/spark/
?? tests/adversarial/scholarchain/tests/adversarial/SparkDriverSafetySpec.scala
?? tests/adversarial/scholarchain/tests/adversarial/SparkKnownGraphAdversarialSpec.scala
?? tests/contracts/scholarchain/tests/contracts/SparkUpstreamWireContractSpec.scala
?? tests/integration/scholarchain/tests/integration/SparkInvariantRunSpec.scala
?? tests/integration/scholarchain/tests/integration/SparkPipelineAdversarialSpec.scala
?? tests/integration/scholarchain/tests/support/SparkLocal.scala
?? tests/integration/scholarchain/tests/support/SparkPipelineFixture.scala
?? tests/resources/
```

Command:

```text
git -C <repo> diff --stat -- modules/core
```

Output (exit 0): unchanged from `repair-report.md`.

```text
 .../scala/scholarchain/core/ids/StableIds.scala    | 435 ++++++++++++++++++++-
 .../scala/scholarchain/core/model/Records.scala    |   5 +-
 .../scholarchain/core/validation/Validation.scala  |  30 +-
 .../scala/scholarchain/core/ValidationSpec.scala   |  29 ++
 4 files changed, 477 insertions(+), 22 deletions(-)
```

Command:

```text
bash /c/Users/konum/Documents/scholarchain/.claude/hooks/verify-tests-ran.sh --check
```

Output: `FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.` (rc=0)

## Effect on the status in `repair-report.md`

`repair-report.md` gave three reasons the repair was still open. This addendum settles only the first:

1. **Missing structured report and API summary for spark-engineer:** now supplied below.
2. **No code review of the `modules/core/**` changes:** still outstanding.
3. **spark-engineer has not adopted the contracts (blocked-agent rerun):** still outstanding.

Repair-01 therefore stays **Open** until items 2 and 3 are done. Risk 1 in the report below also needs a human decision: whether the `scr:v2` value-domain change requires a schema-version bump for the records that carry researcher IDs.

The text below is the subagent's report, verbatim. The harness indented every line by two spaces, and that indentation has been removed. Nothing else is changed.

---

STATUS: COMPLETE

OWNER: domain-engineer

WORK ORDER: Phase 6 repair-01 report recovery, READ-ONLY. I reconstructed the M2 and m10 core contract from the uncommitted `modules/core/**` tree. I did not change anything.

## Summary
I worked only from the code on disk. The tree adds a researcher ID scheme `scr:v2:` that is anchored on one key. The anchor is a source-native person key, or the smallest mention ID when there is none. It also adds core `ComponentId`, `CommunityId` and `PathId` objects. The legacy `scr:v1` functions are unchanged. Spark still uses the v1 functions and the Spark-local IDs, so it must adapt.

## FILES READ
- C:\Users\konum\Documents\scholarchain\modules\core\src\main\scala\scholarchain\core\ids\StableIds.scala (full)
- C:\Users\konum\Documents\scholarchain\modules\core\src\main\scala\scholarchain\core\model\Records.scala (20-130, plus the diff)
- C:\Users\konum\Documents\scholarchain\modules\core\src\main\scala\scholarchain\core\model\SchemaVersions.scala (40-58)
- C:\Users\konum\Documents\scholarchain\modules\core\src\main\scala\scholarchain\core\validation\Validation.scala (diff, plus grep)
- C:\Users\konum\Documents\scholarchain\modules\core\src\test\scala\scholarchain\core\ValidationSpec.scala (diff)
- C:\Users\konum\Documents\scholarchain\modules\core\src\test\scala\scholarchain\core\ResearcherAnchorSpec.scala (1-60, 170-300)
- C:\Users\konum\Documents\scholarchain\modules\spark\src\main\scala\scholarchain\spark\common\Udfs.scala (full)
- C:\Users\konum\Documents\scholarchain\modules\spark\src\main\scala\scholarchain\spark\pipeline\Identity.scala (1-60)
- C:\Users\konum\Documents\scholarchain\modules\spark\src\main\scala\scholarchain\spark\pipeline\Analytics.scala (170-234)
- C:\Users\konum\Documents\scholarchain\modules\spark\src\main\scala\scholarchain\spark\pipeline\PathStage.scala (75-114)
- C:\Users\konum\Documents\scholarchain\modules\entity-resolution\src\main\scala\scholarchain\er\model\ErDecision.scala (full)
- C:\Users\konum\Documents\scholarchain\modules\entity-resolution\src\main\scala\scholarchain\er\io\ErIo.scala (full)
- C:\Users\konum\Documents\scholarchain\modules\hadoop\src\main\scala\scholarchain\hadoop\sources\SourceNormalizers.scala (604-617, plus grep)
- Grep only: hadoop `DblpNormalizer.scala`, `WorkBuilder.scala`; ER `ErNormalize.scala`, `ExactIdentifiers.scala`, `ErContext.scala`; spark `CoauthorGraph.scala`, `Export.scala`, `Temporal.scala`; tests under `tests/**` and `modules/spark/src/test/**`

## FILES CREATED
none

## FILES MODIFIED
none

## COMMANDS RUN
1. `cd /c/Users/konum/Documents/scholarchain && git status --porcelain -- modules/core && git diff --stat -- modules/core` (exit 0)
```
 M modules/core/src/main/scala/scholarchain/core/ids/StableIds.scala
 M modules/core/src/main/scala/scholarchain/core/model/Records.scala
 M modules/core/src/main/scala/scholarchain/core/validation/Validation.scala
 M modules/core/src/test/scala/scholarchain/core/ValidationSpec.scala
?? modules/core/src/test/scala/scholarchain/core/ResearcherAnchorSpec.scala
 .../scala/scholarchain/core/ids/StableIds.scala    | 435 ++++++++++++++++++++-
 .../scala/scholarchain/core/model/Records.scala    |   5 +-
 .../scholarchain/core/validation/Validation.scala  |  30 +-
 .../scala/scholarchain/core/ValidationSpec.scala   |  29 ++
 4 files changed, 477 insertions(+), 22 deletions(-)
```
2. `bash .claude/hooks/verify-tests-ran.sh --check; echo "exit=$?"`
```
FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.
exit=0
```
3. `git diff` on Records.scala, Validation.scala and ValidationSpec.scala (exit 0; findings cited below).
4. `git diff -U0` on StableIds.scala, excluding added doc lines (exit 0). Its removed lines in the v1 area were doc comments only (old 217-219 and 236-239). The code changes are:
   - `IdSyntax.hashed(prefix)` now delegates to the new `hashed(prefix, 1)`. The regex it produces is the same.
   - `ResearcherId.isValid` now also accepts `ScrV2`.
   - Everything else is added: new methods in `ResearcherId` and new types and objects.

I did not run `sbt`. Per the work order, I relied on the orchestrator's evidence for the `sbt check` run on 2026-10-13: exit 0, core 8 suites, 250 tests, 0 failed.

## FINDINGS (items 1-8)

**1. Eligible person keys and precedence.**
- `ResearcherAnchor.Precedence` (StableIds.scala:498-502) is `DblpPerson` (`dblp-person`), then `OpenAlex` (`openalex-author`), then `SemanticScholar` (`s2-author`). Index 0 is preferred.
- The namespace comes from the **work's source dataset**, not from the key's text (`namespaceOf`, :509-513):
  - `SourceType.Dblp` gives `DblpPerson`.
  - `SourceType.OpenAlex` gives `OpenAlex`.
  - `SourceType.SemanticScholar` gives `SemanticScholar`.
  - Every other source gives `None`.
- Excluded from anchors (doc, :458-462): Crossref, ORCID iDs (the mention's `orcid` field), profile-asserted IDs, and Spark `externalIds`.
- Upstream carriage, read as data:
  - DBLP: `sourceAuthorId = Some(n)`, the raw author name with its homonym suffix (hadoop DblpNormalizer.scala:111). WorkBuilder.scala:123 then applies `.trim` and drops blanks.
  - OpenAlex: the bare `A<digits>`, with the `openalex:` prefix stripped (SourceNormalizers.scala:294-297). A malformed ID is dropped with `MALFORMED_IDENTIFIER_DROPPED`.
  - S2: `authorId` (SourceNormalizers.scala:606-611).
  - Crossref: `None` (SourceNormalizers.scala:567).
- **ER outputs do not carry `sourceAuthorId`.** `ErDecision` and `MemberProvenance` hold `recordId`, `sourceDataset`, `sourceRecordId`, `snapshot`, `runId`, `workId` and `position` only (ErDecision.scala:51-59, 95-108). ErIo.scala has no mention or key output (:21-68).
- So Spark must take keys from the Hadoop `AuthorMention.sourceAuthorId` (Records.scala:86) together with the work's `provenance.sourceDataset`. Spark already selects both columns (Identity.scala:51, :59). ER contributes only the cluster membership: "vouching" means the key's mentions are in that ACCEPTED cluster (doc, :470-472).

**2. Normalization.**
- Defined in `ResearcherAnchor.normalizeId` (:516-530) and `personKey` (:535-538).
- Null input is rejected. Namespaces outside `Precedence` are rejected.
- Unicode **NFC** is applied first (:521).
- DBLP:
  - Every run of `(?U)\s+` becomes one ASCII space. This includes NBSP (`UnicodeSpace`, :504, :524).
  - The ends are trimmed with `.strip()`.
  - Case and the homonym number (` 0001`) are kept.
  - Empty strings and strings with any ISO control character are rejected (:525-529).
- OpenAlex and S2 use `SourceAuthorKey.normalize` (:530 → :404-419):
  - OpenAlex: `ResearcherId.fromOpenAlex` drops the URL and upper-cases to `A<digits>`.
  - S2: must match `^[A-Za-z0-9]+$`.
- The output form is `<prefix>:<normalized id>`.
- A value that fails to normalize is **not a candidate**. Nothing is guessed: `personKeyOrNone` returns None (:543-545), and `assign`/`contestedKeys` call `.toOption` (:610, :631).
- `isPersonKey` checks that normalization is idempotent on the key (:554-558).

**3. Choosing among several keys.**
- Defined in `ResearcherAnchor.choose` (:580-600).
- Inputs are deduplicated and nulls are dropped.
- It returns Left when there are no mentions, when a mention ID is malformed, or when a key is not a normalized person key.
- If there is exactly 1 distinct mention, the anchor is that mention.
- Otherwise, if there are no keys, the anchor is the smallest mention ID.
- Otherwise it takes the best `rank` (namespace precedence), then the smallest key by `CanonicalOrder` within that rank.
- The result is a pure function of the key set and mention set. The doc explains why a "most mentions" rule was rejected (:477-484).

**4. Contested keys.**
- Defined in `contestedKeys` (:605-615). Only clusters with at least 2 distinct mention IDs (linked clusters) are counted.
- A key carried by mentions in 2 or more linked clusters is contested. **No** cluster anchors on it.
- A key shared between a linked cluster and an unlinked singleton is not contested. The test at ResearcherAnchorSpec.scala:175-177 covers this.
- The fall-through is implicit. `assign` removes contested keys before calling `choose` (:630-633), so the cluster takes its next-best uncontested key, or its smallest mention.
- Test: ResearcherAnchorSpec.scala:188-199, where a contested DBLP key falls through to the OpenAlex key.
- No-collision argument:
  - Each uncontested key belongs to at most one linked cluster.
  - `assign` rejects a mention that appears in two clusters (:622-624), so mention anchors are unique.
  - `AnchorKind.wire` (`person-key` or `mention`) is hashed in (:278-281), so the two kinds are domain-separated.
- `ResearcherId.ofCluster` (:292-298) **does not check** that its keys are uncontested. The caller must pass uncontested keys only (doc, :286-288).

**5. Fallback and unlinked mentions.**
- A linked cluster with no uncontested key anchors on its smallest mention ID by `CanonicalOrder` (:597).
- A single-mention cluster always anchors on its own mention ID, whatever key it carries (:596).
- `ResearcherId.unlinked(pv, mentionId)` is `anchored(pv, ResearcherAnchor.mention(mentionId))` (:305-307). It equals `ofCluster(pv, anyKeys, Vector(mentionId))` (doc, :303).
- Validation: an UNRESOLVED authorship must have the mention's own singleton identity under either scheme. This is `ResearcherId.isOwnSingleton` (:312-314), used at Validation.scala:341.

**6. Coexistence of v1 and v2.**
- Each scheme has its own version token, regex and hashing domain:
  - v2: version token `scr:v2:`, regex `IdSyntax.hashed("scr", 2)` (:204), domain `"scholarchain/researcher/v2"` (`AnchoredDomain`, :207).
  - v1: version token `scr:v1:`, domain `"scholarchain/researcher/v1"` (:254).
- The v2 hash fields are `Seq(policy, anchor.kind.wire, anchor.key)` (:278-281).
- `isValid` accepts both versions (:321). `isAnchored` accepts v2 only (:317).
- `ResearcherId.scholarchain` (:243-256) and `provisional` (:264-266) are still public. Their code is unchanged; only the doc text changed, to mark them LEGACY.
- `scr:v3:` is rejected (ResearcherAnchorSpec.scala:224).

**7. Component, community and path IDs, compared with Spark's current scheme (Udfs.scala:121-129).**
- All three use the shared validation helpers `GraphIds` (:863-873):
  - The window must be non-null with start ≤ end.
  - Versions must be `IdSyntax.isVersionToken`.
  - Researcher inputs must pass `ResearcherId.isValid`.
- `ComponentId` (:882-918):
  - Prefix `cmp:v1:`, domain `"scholarchain/component/v1"`.
  - Fields: `startYear, endYear, graphPolicyVersion, seedResearcherId`.
  - `ofMembers` computes the seed as the smallest member by `CanonicalOrder`.
  - Compared with Spark: the domain was `scholarchain/spark/component/v1`, and the window was one `windowKey` string where core now has two year fields.
- `CommunityId` (:929-955):
  - Prefix `cmty:v1:`, domain `"scholarchain/community/v1"`.
  - Fields: `startYear, endYear, graphPolicyVersion, metricVersion, labelResearcherId`.
  - Compared with Spark: different domain, split window, and **metricVersion is new**.
- `PathId` (:968-994):
  - Prefix `pth:v1:`, domain `"scholarchain/path/v1"`.
  - Fields: `startYear, endYear, graphPolicyVersion, nodeCount` followed by the node IDs in path order.
  - It needs at least 1 node, and the nodes must be distinct (a simple path).
  - Compared with Spark: different domain, split window, **queryId removed**, node count added.
- Validators: each object has `isValid(id)` = `IdSyntax.hashed(prefix)` match, which checks `^<prefix>:v1:[0-9a-f]{32}$`.
- Frozen vectors are in ResearcherAnchorSpec.scala:29-42.

**8. Validation.scala and Records.scala, and the consumers affected.**
- Validation.scala:329-349: the UNRESOLVED rule now accepts `provisional` (v1) or `unlinked` (v2) for the same policy and mention. On a mismatch, the expected value it reports is the v2 `unlinked` ID. Tests: ValidationSpec diff, 2 new tests.
- Records.scala:148-154: doc comment only. No field or wire change.
- No public signature was removed or changed. Everything else is additive.
- Consumers found by grep:
  - modules/spark/src/main/scala/scholarchain/spark/common/Udfs.scala:57-65 `researcherIdOf` calls `ResearcherId.scholarchain` (v1). **spark-engineer**
  - Udfs.scala:104-129 `localId` and `SparkIds`, used at Analytics.scala:183-188 and 225-228 and PathStage.scala:83, 101-105. **spark-engineer**
  - Identity.scala:19-24 has a doc rule that says v1, and "external IDs are not promoted". **spark-engineer**
  - modules/spark/src/test/scala/scholarchain/spark/PipelineSpec.scala:92 (`provisional`) and testkit/Fixture.scala:416 (`scholarchain`). **spark-engineer**
  - tests/integration/scholarchain/tests/support/SparkPipelineFixture.scala:46 (`scholarchain`) and tests/integration/scholarchain/tests/integration/SparkPipelineAdversarialSpec.scala:332 (`provisional`). **test-engineer**
  - No hadoop, entity-resolution, storage, rag or services code references the changed symbols.

## API SUMMARY (for spark-engineer)

```scala
// scholarchain.core.ids
enum AnchorKind(val wire: String):            // wire is hashed into the ID
  case PersonKey extends AnchorKind("person-key")
  case Mention   extends AnchorKind("mention")
final case class AnchorMention(mentionId: String, sourceDataset: SourceType, sourceAuthorId: Option[String])
final case class ResearcherAnchor(kind: AnchorKind, key: String)

object ResearcherAnchor:
  val Precedence: Vector[SourceAuthorNamespace]  // DblpPerson, OpenAlex, SemanticScholar
  def mention(mentionId: String): ResearcherAnchor
  def namespaceOf(source: SourceType): Option[SourceAuthorNamespace]
  def normalizeId(ns: SourceAuthorNamespace, raw: String): Either[String, String]
  def personKey(source: SourceType, sourceAuthorId: String): Either[String, String]
  def personKeyOrNone(sourceDatasetWire: String, sourceAuthorId: String): Option[String] // null-safe, for UDFs
  def isPersonKey(key: String): Boolean
  def rank(key: String): Int
  def isValid(a: ResearcherAnchor): Boolean
  def choose(uncontestedPersonKeys: Iterable[String], mentionIds: Iterable[String]): Either[String, ResearcherAnchor]
  def contestedKeys(clusters: Iterable[Iterable[AnchorMention]]): Set[String]
  def assign(clusters: Vector[Vector[AnchorMention]]): Either[String, Vector[ResearcherAnchor]] // reference impl; Spark must match it

object ResearcherId:
  val AnchoredDomain: String = "scholarchain/researcher/v2"
  def anchored(identityPolicyVersion: String, anchor: ResearcherAnchor): Either[String, String]
  def ofCluster(identityPolicyVersion: String, uncontestedPersonKeys: Iterable[String], mentionIds: Iterable[String]): Either[String, String]
  def unlinked(identityPolicyVersion: String, mentionId: String): Either[String, String]
  def isOwnSingleton(identityPolicyVersion: String, mentionId: String, id: String): Boolean
  def isAnchored(id: String): Boolean
  // legacy, unchanged: scholarchain(policy, anchorKeys), provisional(policy, mentionId)

object ComponentId:
  val Domain = "scholarchain/component/v1"
  def of(window: YearWindow, graphPolicyVersion: String, seedResearcherId: String): Either[String, String]
  def ofMembers(window: YearWindow, graphPolicyVersion: String, members: Iterable[String]): Either[String, String]
  def isValid(id: String): Boolean
object CommunityId:
  val Domain = "scholarchain/community/v1"
  def of(window: YearWindow, graphPolicyVersion: String, metricVersion: String, labelResearcherId: String): Either[String, String]
  def isValid(id: String): Boolean
object PathId:
  val Domain = "scholarchain/path/v1"
  def of(window: YearWindow, graphPolicyVersion: String, nodeResearcherIds: Vector[String]): Either[String, String]
  def isValid(id: String): Boolean
```

ID formulas. `D(domain, fields)` is `Digest.fields`: the first 32 hex characters of SHA-256 over a length-prefixed encoding.
- `scr:v2:` + D("scholarchain/researcher/v2", [identityPolicy, kind.wire, key])
- `cmp:v1:` + D("scholarchain/component/v1", [startYear, endYear, graphPolicy, smallestMemberId])
- `cmty:v1:` + D("scholarchain/community/v1", [startYear, endYear, graphPolicy, metricVersion, labelId])
- `pth:v1:` + D("scholarchain/path/v1", [startYear, endYear, graphPolicy, nodeCount, node1..nodeN])

Frozen vectors (ResearcherAnchorSpec.scala:29-42):
- `anchored("id-v1", PersonKey "dblp-person:Pell Ruskin 0002")` = `scr:v2:3e64980c1ba152bf738d5f0b79e88f91`
- `unlinked("id-v1", mnt:v1:f163e9519457fd977d28d46900bd0f29)` = `scr:v2:f9a9801363849e14a4f5beac82933bfd`

Rules for Spark:
- **Person keys:** compute with `personKeyOrNone(work provenance.sourceDataset wire, m.sourceAuthorId)`. Only `dblp` (`dblp-person`), `openalex` (`openalex-author`) and `semantic_scholar` (`s2-author`) produce one. Precedence is dblp-person, then openalex-author, then s2-author. Ties within a namespace go to the smallest key by CanonicalOrder.
- **Contested keys:** compute them over the **whole run**. Count only clusters with at least 2 distinct mentions. A key that appears in 2 or more such clusters is removed from every cluster.
- **Researcher ID:** for each cluster, use `ofCluster(identityPolicy, clusterKeys -- contested, clusterMentionIds)`.
- **Singletons and UNRESOLVED mentions:** use `unlinked(policy, mentionId)`.

What Spark must change:
- Replace `Udfs.researcherIdOf` (v1 over all mention IDs) with a v2 path that uses `personKeyOrNone`, a run-wide contested-key aggregation, and `ofCluster` or `unlinked`.
- Update Identity.scala:19-24. The rule "external IDs are never promoted" now has an explicit exception for anchoring: the source-native `sourceAuthorId` is the anchor. `orcid` and `externalIds` stay evidence.
- Delete `SparkIds` and `localId` for cmp, cmty and pth (Udfs.scala:104-129). Its doc also mentions "reject IDs", which stay Spark-local unless needed elsewhere. Call `ComponentId.of` or `ofMembers`, `CommunityId.of` and `PathId.of` instead.
- Pass `startYear` and `endYear` (ints from CoauthorGraph.scala:152) instead of the `gk` window-key string.
- Add a configured metric version for communities. It must come from configuration, not a literal.
- Drop `queryId` from the path ID inputs. Keep the query link on the result row.
- Check that the component `label` is the smallest member by binary UTF-8 order, so the seed matches `ofMembers`.
- Update the v1 test fixtures: PipelineSpec.scala:92 and Fixture.scala:416.
- Make Spark's anchors equal to `ResearcherAnchor.assign` on a known-graph test.

test-engineer must update SparkPipelineFixture.scala:46 and SparkPipelineAdversarialSpec.scala:332.

## ASSUMPTIONS
- The working tree on disk is the complete output of the crashed session. As the work order states, I did not look for any of its artifacts.
- "Vouching" is implemented only as cluster membership (doc, :470-472). No explicit ER validated-key record is consumed. I am inferring that this matches the human decision's intent. The code does not prove it.

## RISKS (reported, not fixed)
1. **No schema-version bump for a widened value domain.** `researcherId` fields now accept `scr:v2:` (:321), but no `RecordKind` version changed (SchemaVersions.scala:40-48). Readers built before this change reject v2 IDs. Law 5 may require bumping the record schemas that carry researcher IDs. **Human or code-review decision.**
2. **Reused prefixes.** `cmp:v1:`, `cmty:v1:` and `pth:v1:` keep the version token Spark used, but the formulas differ (domains, split window, metricVersion, no queryId). Two different formulas now share the same prefix and version token. This is acceptable only because the Spark output has never been committed (`modules/spark/` is untracked). Any existing Spark artifact with these prefixes is incompatible.
3. **Validators do not check the new ID syntax.** `componentId` and `communityId` on the metric record are checked only for non-blank values (Validation.scala:619-620), not with `ComponentId.isValid`/`CommunityId.isValid`. No record validator uses `PathId.isValid`.
4. **Mixed schemes are not prevented.** Nothing stops one run from mixing `scr:v1` and `scr:v2` researcher IDs, and `isOwnSingleton` accepts both.
5. **`ofCluster` trusts its caller.** It does not verify that its keys are uncontested (:286-288). A Spark bug that passes contested keys would silently break the no-collision guarantee. Only `assign` enforces the whole rule.
6. **ER and core normalize DBLP keys differently.** ER's `ErNormalize.dblpPerson` uses `trim` and ASCII `\s+`, with no NFC (ErNormalize.scala:241-244). Core uses NFC and Unicode whitespace. Keys that ER treated as distinct may become one core key. That key can then be contested, and those clusters fall back to mention anchors. This is safe, but it is a source of instability.
7. **Anchors can change, by design.** A cluster's anchor can change when another cluster's membership changes (contested status), and in the other documented cases (:490-494).
8. **Community labels.** `CommunityId` assumes that the labels within one window are distinct per community (:923-924). That depends on Spark's algorithm. Core cannot check it.
9. **Unverified ER behaviour.** ER may put two different DBLP homonym keys (`... 0001` and `... 0002`) in one cluster. If it does, the anchor silently picks the smallest. That is a policy question for entity-resolution-engineer, and this read did not verify it.

## BLOCKED-ON OWNER
none

## BLOCKED-ON EVIDENCE
none

## NEXT GATE
- code-reviewer reviews the `modules/core/**` diff, including risks 1-5. The human decides whether the `scr:v2` value-domain change needs a record schema-version bump.
- Optional targeted rerun, not run here: `sbt "core/testOnly scholarchain.core.ResearcherAnchorSpec scholarchain.core.ValidationSpec"`. The orchestrator already holds the full `sbt check` evidence (core 250 tests, 0 failed, marker FRESH, confirmed above).
- Then route to spark-engineer (M2/m10 repair using the API summary) and to test-engineer (the two `tests/integration` fixtures above).
- I do not approve my own work.
