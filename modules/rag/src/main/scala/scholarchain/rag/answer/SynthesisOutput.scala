package scholarchain.rag.answer

import scholarchain.core.model.{CollaborationMetric, YearWindow}
import scholarchain.rag.plan.{Rejection, RejectionCode}

/** The kind of statement a claim makes. It decides which evidence can support the claim (see
  * `ClaimVerifier`). LIMITATION states uncertainty or missing evidence and needs no evidence.
  */
enum ClaimType(val wire: String):
  case Metric extends ClaimType("METRIC")
  case Ranking extends ClaimType("RANKING")
  case Path extends ClaimType("PATH")
  case NoPathWithinBounds extends ClaimType("NO_PATH_WITHIN_BOUNDS")
  case NoPathExists extends ClaimType("NO_PATH_EXISTS")
  case Community extends ClaimType("COMMUNITY")
  case Bridge extends ClaimType("BRIDGE")
  case KCore extends ClaimType("KCORE")
  case Component extends ClaimType("COMPONENT")
  case Identity extends ClaimType("IDENTITY")
  case TeamSize extends ClaimType("TEAM_SIZE")
  case Coauthor extends ClaimType("COAUTHOR")
  case Temporal extends ClaimType("TEMPORAL")
  case Context extends ClaimType("CONTEXT")
  case Limitation extends ClaimType("LIMITATION")

object ClaimType:
  def parse(wire: String): Option[ClaimType] = values.find(_.wire == wire)

/** A closed choice of limitation. A LIMITATION claim carries one of these instead of a sentence, so
  * the model has no way to write words into a limitation (decision D-05, free text slot-based by
  * construction). The displayed phrase is fixed in [[ClaimDisplay]].
  */
enum LimitationCode(val wire: String):
  /** "the evidence covers the window W": needs a declared window the bundle is about. */
  case WindowCoverage extends LimitationCode("WINDOW_COVERAGE")

  /** The question's time window is not covered by the stored evidence. */
  case WindowNotServed extends LimitationCode("WINDOW_NOT_SERVED")

  /** A value was not computed for this run: needs a cited item that says so. */
  case ValueNotComputed extends LimitationCode("VALUE_NOT_COMPUTED")

  /** A path search stopped at its bounds: needs a cited search-bounds item. */
  case SearchHitBound extends LimitationCode("SEARCH_HIT_BOUND")

  /** The evidence does not cover everything the question asks. */
  case EvidenceIncomplete extends LimitationCode("EVIDENCE_INCOMPLETE")

  /** Descriptive context is not a stored fact. */
  case ContextNotFact extends LimitationCode("CONTEXT_NOT_FACT")

object LimitationCode:
  def parse(wire: String): Option[LimitationCode] = values.find(_.wire == wire)

/** What an IDENTITY claim says about how sure the identity is. The answer states the real
  * confidence itself, from the bundle; this slot only lets the verifier refuse a claim of certainty
  * for a low-confidence identity (decision D-03 item 3).
  */
enum IdentityStance(val wire: String):
  case Certain extends IdentityStance("CERTAIN")
  case LowConfidence extends IdentityStance("LOW_CONFIDENCE")

object IdentityStance:
  def parse(wire: String): Option[IdentityStance] = values.find(_.wire == wire)

/** One claim of a model reply, as typed values only: there is no sentence field (decision D-05).
  * Nothing here is verified: it is what the model said, and the verifier decides what stands. The
  * displayed answer is composed by code from the verified fields ([[ClaimDisplay]]).
  *
  * Which slots a claim type may use is fixed in `ClaimVerifier` (a slot outside the type's set is a
  * DECLARATION_INCONSISTENT finding).
  *
  * @param value
  *   the declared number as text (or a component / community ID), exactly as the model wrote it
  * @param window
  *   the window of the evidence (for TEMPORAL, the later window)
  * @param baseWindow
  *   TEMPORAL only: the earlier window of the comparison pair
  * @param pathNodes
  *   the researcher IDs of a declared path in order, or the two endpoints of a no-path claim
  * @param rankPositions
  *   RANKING only: the 1-based rank position of each researcher of `researcherIds`, same order;
  *   empty means 1..n in order
  * @param hopCount
  *   PATH only: the number of hops
  * @param jointCount
  *   COAUTHOR only: the joint publication count
  * @param shortest
  *   PATH only: true when the claim says the path is a shortest one
  */
final case class SynthClaim(
    claimType: ClaimType,
    evidenceIds: Vector[String],
    metric: Option[CollaborationMetric],
    metricVersion: Option[String],
    value: Option[String],
    window: Option[YearWindow],
    baseWindow: Option[YearWindow],
    researcherIds: Vector[String],
    pathNodes: Vector[String],
    rankPositions: Vector[Int],
    hopCount: Option[Int],
    jointCount: Option[Int],
    shortest: Option[Boolean],
    limitationCode: Option[LimitationCode],
    identityStance: Option[IdentityStance]
)

object SynthClaim:
  /** A claim with only a type and its evidence IDs; the caller sets the slots the type uses. */
  def of(claimType: ClaimType, evidenceIds: Vector[String]): SynthClaim =
    SynthClaim(
      claimType,
      evidenceIds,
      None,
      None,
      None,
      None,
      None,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      None,
      None,
      None,
      None,
      None
    )

/** A reply that passed the schema check. */
final case class SynthesisOutput(claims: Vector[SynthClaim])

object SynthesisOutput:
  val SchemaVersion: String = "answer-synthesis-output-v2"

  /** Decodes a value that already passed `SchemaCheck`. A wire value the build does not know is a
    * refusal, never a default.
    */
  def decode(json: ujson.Value): Either[Vector[Rejection], SynthesisOutput] =
    def bad(m: String) = Vector(Rejection(RejectionCode.SchemaViolation, m))
    try
      val claims = json.obj("claims").arr.toVector.map { c =>
        val f = c.obj
        def strOpt(k: String): Option[String] = f(k) match
          case ujson.Null => None
          case v => Some(v.str)
        def intOpt(k: String): Option[Int] = f(k) match
          case ujson.Null => None
          case v => Some(v.num.toInt)
        def windowOf(k: String): Option[YearWindow] = f(k) match
          case ujson.Null => None
          case w => Some(YearWindow(w.obj("startYear").num.toInt, w.obj("endYear").num.toInt))
        def unknown(what: String) = new NoSuchElementException(what)
        SynthClaim(
          ClaimType.parse(f("claimType").str).getOrElse(throw unknown("type")),
          f("evidenceIds").arr.map(_.str).toVector,
          strOpt("metric").map(w =>
            CollaborationMetric.values.find(_.wire == w).getOrElse(throw unknown("metric"))
          ),
          strOpt("metricVersion"),
          strOpt("value"),
          windowOf("window"),
          windowOf("baseWindow"),
          f("researcherIds").arr.map(_.str).toVector,
          f("pathNodes").arr.map(_.str).toVector,
          f("rankPositions").arr.map(_.num.toInt).toVector,
          intOpt("hopCount"),
          intOpt("jointCount"),
          f("shortest") match
            case ujson.Null => None
            case b => Some(b.bool)
          ,
          strOpt("limitationCode").map(w =>
            LimitationCode.parse(w).getOrElse(throw unknown("limitationCode"))
          ),
          strOpt("identityStance").map(w =>
            IdentityStance.parse(w).getOrElse(throw unknown("identityStance"))
          )
        )
      }
      Right(SynthesisOutput(claims))
    catch
      case _: NoSuchElementException => Left(bad("a wire value this build does not know"))
      case _: ujson.Value.InvalidData => Left(bad("a value of the wrong JSON type"))
end SynthesisOutput
