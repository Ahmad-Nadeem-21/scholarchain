package scholarchain.er.model

import upickle.default.ReadWriter
import upickle.implicits.allowUnknownKeys

import scholarchain.core.ids.Digest
import scholarchain.core.model.{MatchCandidateType, MatchDecision, SourceType, WireEnum}

/** Which resolution an entity pair belongs to. Metrics are always reported per kind. */
enum EntityKind(val wire: String):
  case Researcher extends EntityKind("RESEARCHER")
  case Work extends EntityKind("WORK")

object EntityKind:
  given ReadWriter[EntityKind] = WireEnum.readWriter("EntityKind", values, _.wire)
  def of(t: MatchCandidateType): EntityKind = t match
    case MatchCandidateType.MentionMention => Researcher
    case MatchCandidateType.WorkWork => Work

/** How a decision was reached. Recorded on every decision (envelope field and the core
  * MatchDecision `rulesFired` entry `path:<wire>`).
  */
enum MatchPath(val wire: String):
  /** Authoritative identifiers decided (agreement, disagreement, or their conflict). */
  case ExactId extends MatchPath("EXACT_ID")

  /** A deterministic bibliographic rule decided. */
  case DeterministicBibliographic extends MatchPath("DETERMINISTIC_BIBLIOGRAPHIC")

  /** The logistic score and the three thresholds decided. */
  case Probabilistic extends MatchPath("PROBABILISTIC")

  /** The pair was in the bounded LLM band and the adjudicator was consulted (accept, reject,
    * abstain, invalid output, or budget exhaustion).
    */
  case LlmAdjudicated extends MatchPath("LLM_ADJUDICATED")

object MatchPath:
  given ReadWriter[MatchPath] = WireEnum.readWriter("MatchPath", values, _.wire)

/** A canonically ordered pair of records of one kind (`leftId` sorts before `rightId`). */
@allowUnknownKeys(false)
final case class PairKey(candidateType: MatchCandidateType, leftId: String, rightId: String)
    derives ReadWriter:
  /** Module-local stable pair ID `erp:v1:<hex>`. Not a core ID: it names an ER output row. */
  def id: String =
    "erp:v1:" + Digest.fields("scholarchain/er-pair/v1", Seq(candidateType.wire, leftId, rightId))

/** Where one side of a decision came from: the source record and the run that produced it. */
@allowUnknownKeys(false)
final case class MemberProvenance(
    recordId: String,
    sourceDataset: SourceType,
    sourceRecordId: String,
    snapshot: String,
    runId: String,
    workId: String,
    position: Option[Int]
) derives ReadWriter

/** Typed relation between two records that are not the same entity. Module-local until core has a
  * type for it (follow-up request to domain-engineer).
  */
enum RelationType(val wire: String):
  /** `fromId` is a preprint of the work whose version of record is `toId`. */
  case VersionOf extends RelationType("VERSION_OF")

object RelationType:
  given ReadWriter[RelationType] = WireEnum.readWriter("RelationType", values, _.wire)

/** A typed relation carried on a decision: `fromId` <relationType> `toId`. Both IDs are the pair's
  * own members; the relation never names any other record.
  */
@allowUnknownKeys(false)
final case class ErRelation(relationType: RelationType, fromId: String, toId: String)
    derives ReadWriter

/** One resolution output row (`er-decision-v2`): the core MatchDecision plus what the core contract
  * does not carry. Module-local; consumers that need only the decision read `decision`.
  *
  * v2 adds `relation`. A preprint and its version of record are distinct works: the core decision
  * is REJECTED (not the same work; reason `version-of`), never ACCEPTED and never CONFLICT, and
  * `relation` = VERSION_OF (preprint -> version of record) tells downstream stages to link them.
  *
  * @param candidateIds
  *   every Hadoop MatchCandidate ID consolidated into this pair (empty for a pair the ER run scored
  *   without a candidate, for example a review-queue recall probe)
  * @param blockingFamilies
  *   distinct blocking families of those candidates, sorted
  * @param score
  *   the probabilistic match score in [0, 1] when it was computed (always, except when a member
  *   record is unusable)
  */
@allowUnknownKeys(false)
final case class ErDecision(
    schemaVersion: String,
    pairId: String,
    pair: PairKey,
    entityKind: EntityKind,
    matchPath: MatchPath,
    candidateIds: Vector[String],
    blockingFamilies: Vector[String],
    left: MemberProvenance,
    right: MemberProvenance,
    score: Option[Double],
    decision: MatchDecision,
    relation: Option[ErRelation] = None
) derives ReadWriter
