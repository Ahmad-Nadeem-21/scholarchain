package scholarchain.spark.io

import scala.util.control.NonFatal

import org.apache.spark.sql.Row
import org.apache.spark.sql.api.java.{UDF2}
import org.apache.spark.sql.expressions.UserDefinedFunction
import org.apache.spark.sql.functions.udf
import org.apache.spark.sql.types.*

import scholarchain.core.ids.{CanonicalOrder, MentionId, WorkId}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.*
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.Validators.given

/** Input kinds and how each line is decoded. Every core record goes through `WireCodec.decode`
  * (strict decoding, provenance required, full core validation). A line that fails is rejected with
  * its reason; nothing is defaulted. Hadoop and entity-resolution outputs are read as DATA: this
  * module does not link either module (CLAUDE.md boundary rule 2), so the two module-local formats
  * (`hadoop-oversize-team-v1`, `er-decision-v2`) are read field by field here.
  */
object Decoders:
  val Works = "works"
  val Teams = "teams"
  val Pairs = "pairs"
  val OversizeTeams = "oversize-teams"
  val Venues = "venues"
  val Institutions = "institutions"
  val Topics = "topics"
  val ErDecisions = "er-decisions"

  /** Upstream format versions this build reads. */
  val OversizeTeamVersion = "hadoop-oversize-team-v1"
  val ErDecisionVersion = "er-decision-v2"

  /** The `er-decision-v2` envelope field `matchPath`: entity resolution's `MatchPath` wire values,
    * read as DATA from `modules/entity-resolution/src/main/scala/scholarchain/er/model/
    * ErDecision.scala:23-36` (`EXACT_ID` :25, `DETERMINISTIC_BIBLIOGRAPHIC` :28, `PROBABILISTIC`
    * :31, `LLM_ADJUDICATED` :36). That module is not linked (CLAUDE.md boundary rule 2), and core
    * has no such type yet (a shared core enum is a domain-engineer follow-up). The field is
    * required for every outcome (`matchPath: MatchPath`, not an Option, ErDecision.scala:100) and
    * the ER codec matches wire values exactly (core WireEnum), so a null, absent, blank,
    * differently cased, padded, or other value is rejected as `decode_failed`. This is the only
    * copy of the set in this module; it also bounds the per-path counters
    * (`identity.internal_disagreements.<outcome>.<path>`).
    */
  val ErMatchPaths: Vector[String] =
    Vector("EXACT_ID", "DETERMINISTIC_BIBLIOGRAPHIC", "PROBABILISTIC", "LLM_ADJUDICATED")

  /** The identifier and deterministic-rule paths (subset of ErMatchPaths): a REJECTED decision on
    * one of them must never end up inside one cluster.
    */
  val ErRulePaths: Vector[String] = Vector("EXACT_ID", "DETERMINISTIC_BIBLIOGRAPHIC")

  private val MaxEchoedValue = 200

  private def matchPath(o: ujson.Obj): Either[String, String] =
    o.value.get("matchPath") match
      case Some(ujson.Str(v)) if ErMatchPaths.contains(v) => Right(v)
      case Some(ujson.Str(v)) =>
        val shown = if v.length > MaxEchoedValue then v.take(MaxEchoedValue) + "..." else v
        Left(s"unknown matchPath '$shown' (allowed: ${ErMatchPaths.mkString(", ")})")
      case Some(ujson.Null) | None => Left("missing matchPath (required for every outcome)")
      case Some(_) => Left("matchPath must be a string")

  def schemaOf(kind: String): StructType = kind match
    case Works => Schemas.WorkRecord
    case Teams => Schemas.PublicationMentionTeam
    case Pairs => Schemas.CoauthorPairCandidate
    case OversizeTeams => Schemas.OversizeTeam
    case Venues => Schemas.Venue
    case Institutions => Schemas.Institution
    case Topics => Schemas.Topic
    case ErDecisions => Schemas.ErDecisionView
    case other => throw new IllegalArgumentException(s"unknown input kind '$other'")

  private def errs(es: Vector[ValidationError]): String = es.map(_.toString).mkString("; ")

  private def core[A: upickle.default.ReadWriter](line: String, key: A => String)(using
      v: scholarchain.core.validation.Validator[A]
  ): Either[String, (String, String)] =
    WireCodec.decode[A](line).left.map(errs).map(a => (key(a), WireCodec.encode(a)))

  /** Decodes one line. Right((record key, normalized JSON matching schemaOf(kind))) or Left(why).
    */
  def decode(kind: String, line: String): Either[String, (String, String)] =
    try
      kind match
        case Works => core[WorkRecord](line, _.workId)
        case Teams => core[PublicationMentionTeam](line, _.workId)
        case Pairs =>
          core[CoauthorPairCandidate](line, p => s"${p.workId}|${p.mentionA}|${p.mentionB}")
        case Venues => core[Venue](line, _.venueId)
        case Institutions => core[Institution](line, _.institutionId)
        case Topics => core[Topic](line, _.topicId)
        case OversizeTeams => oversize(line)
        case ErDecisions => erDecision(line)
        case other => Left(s"unknown input kind '$other'")
    catch case NonFatal(e) => Left(s"decode failure: ${Option(e.getMessage).getOrElse("error")}")

  private def str(o: ujson.Obj, k: String): Either[String, String] =
    o.value.get(k) match
      case Some(ujson.Str(v)) if v.trim.nonEmpty => Right(v)
      case _ => Left(s"missing or blank string field '$k'")

  private def obj(o: ujson.Obj, k: String): Either[String, ujson.Obj] =
    o.value.get(k) match
      case Some(x: ujson.Obj) => Right(x)
      case _ => Left(s"missing object field '$k'")

  private def memberCheck(ctype: String): Either[String, String => Boolean] =
    ctype match
      case "MENTION_MENTION" => Right(MentionId.isValid)
      case "WORK_WORK" => Right(WorkId.isValid)
      case _ => Left(s"unknown candidate type '$ctype'")

  private def asObj(line: String): Either[String, ujson.Obj] =
    ujson.read(line) match
      case x: ujson.Obj => Right(x)
      case _ => Left("not a JSON object")

  private def relationOf(
      o: ujson.Obj,
      left: String,
      right: String
  ): Either[String, Option[(String, String, String)]] =
    o.value.get("relation") match
      case None | Some(ujson.Null) => Right(None)
      case Some(r: ujson.Obj) =>
        for
          t <- str(r, "relationType")
          f <- str(r, "fromId")
          to <- str(r, "toId")
          _ <- Either.cond(Set(f, to) == Set(left, right), (), "relation names another record")
        yield Some((t, f, to))
      case Some(_) => Left("relation must be an object or null")

  private def num(o: ujson.Obj, k: String): Either[String, Double] =
    o.value.get(k) match
      case Some(ujson.Num(v)) => Right(v)
      case _ => Left(s"missing number field '$k'")

  /** `hadoop-oversize-team-v1`: the report's own source, record ID, snapshot, and run ID are its
    * provenance; a report without them is rejected.
    */
  private def oversize(line: String): Either[String, (String, String)] =
    for
      o <- asObj(line)
      v <- str(o, "reportSchemaVersion")
      _ <- Either.cond(v == OversizeTeamVersion, (), s"unsupported report version '$v'")
      workId <- str(o, "workId")
      _ <- Either.cond(WorkId.isValid(workId), (), s"malformed work ID '$workId'")
      source <- str(o, "source").flatMap(SourceType.parse)
      recordId <- str(o, "sourceRecordId")
      snapshot <- str(o, "snapshot")
      runId <- str(o, "runId")
      team <- num(o, "teamSize")
      max <- num(o, "maxTeamSize")
      notExpanded <- num(o, "pairsNotExpanded")
    yield
      val out = ujson.Obj(
        "workId" -> workId,
        "teamSize" -> ujson.Num(team),
        "maxTeamSize" -> ujson.Num(max),
        "pairsNotExpanded" -> ujson.Num(notExpanded),
        "provenance" -> ujson.Obj(
          "sourceDataset" -> source.wire,
          "sourceRecordId" -> recordId,
          "snapshot" -> snapshot,
          "runId" -> runId,
          "schemaVersion" -> OversizeTeamVersion,
          "policyVersion" -> ujson.Null,
          "promptVersion" -> ujson.Null,
          "modelVersion" -> ujson.Null,
          "contentHash" -> ujson.Null
        )
      )
      (workId, ujson.write(out))

  /** `er-decision-v2`: the nested core MatchDecision is decoded and validated by the core codec
    * (provenance required). The pair must be canonically ordered, its members must be IDs of the
    * declared candidate type, the entity kind must agree with the candidate type, and `matchPath`
    * must be one of ErMatchPaths (an unknown value is a decode failure; the raw line, which holds
    * the value, goes to the rejects table, never into a counter name).
    */
  private def erDecision(line: String): Either[String, (String, String)] =
    for
      o <- asObj(line)
      v <- str(o, "schemaVersion")
      _ <- Either.cond(v == ErDecisionVersion, (), s"unsupported decision version '$v'")
      pairId <- str(o, "pairId")
      pair <- obj(o, "pair")
      ctype <- str(pair, "candidateType")
      left <- str(pair, "leftId")
      right <- str(pair, "rightId")
      kind <- str(o, "entityKind")
      path <- matchPath(o)
      check <- memberCheck(ctype)
      _ <- Either.cond(check(left) && check(right), (), s"malformed $ctype member IDs")
      _ <- Either.cond(CanonicalOrder.isCanonical(left, right), (), "pair is not canonical")
      _ <- Either.cond(
        (ctype == "MENTION_MENTION" && kind == "RESEARCHER") ||
          (ctype == "WORK_WORK" && kind == "WORK"),
        (),
        s"entity kind '$kind' does not match candidate type '$ctype'"
      )
      decisionJson <- obj(o, "decision")
      d <- WireCodec.decodeValue[MatchDecision](decisionJson).left.map(errs)
      relation <- relationOf(o, left, right)
    yield
      val p = d.provenance
      def opt(x: Option[String]): ujson.Value = x.fold(ujson.Null)(ujson.Str(_))
      val out = ujson.Obj(
        "pairId" -> pairId,
        "candidateType" -> ctype,
        "leftId" -> left,
        "rightId" -> right,
        "entityKind" -> kind,
        "matchPath" -> path,
        "outcome" -> d.decision.wire,
        "confidence" -> ujson.Num(d.confidence),
        "policyVersion" -> d.policyVersion,
        "reasonCodes" -> ujson.Arr.from(d.reasonCodes.map(ujson.Str(_))),
        "relationType" -> opt(relation.map(_._1)),
        "relationFrom" -> opt(relation.map(_._2)),
        "relationTo" -> opt(relation.map(_._3)),
        "provenance" -> upickle.default.writeJs(p)
      )
      (s"$ctype|$left|$right", ujson.write(out))

  val DecodeResult: StructType = StructType(Seq(
    StructField("key", StringType, true),
    StructField("json", StringType, true),
    StructField("error", StringType, true)
  ))

  /** Column function: decode(kind, line) as struct(key, json, error). */
  val decodeUdf: UserDefinedFunction = udf(
    new UDF2[String, String, Row] {
      def call(kind: String, line: String): Row =
        if line == null then Row(null, null, "null line")
        else
          decode(kind, line) match
            case Right((k, j)) => Row(k, j, null)
            case Left(e) => Row(null, null, e)
    },
    DecodeResult
  )

/** Core validation of output records: the record is projected to its core JSON wire form and
  * decoded with `WireCodec.decode`, which runs the core validator. A record that fails is not
  * written; it goes to the rejects table with the validation messages.
  */
object CoreValidation:
  val CanonicalResearcherKind = "canonical-researcher"
  val AuthorshipKind = "authorship"
  val PublicationTeamKind = "publication-team"
  val CoauthorEdgeKind = "coauthor-edge"
  val ResearcherMetricsKind = "researcher-metrics"

  private def errs(es: Vector[ValidationError]): String = es.map(_.toString).mkString("; ")

  /** NULL when the JSON is a valid core record of the kind, otherwise the errors. */
  def check(kind: String, json: String): String =
    try
      val r: Either[Vector[ValidationError], Any] = kind match
        case CanonicalResearcherKind => WireCodec.decode[CanonicalResearcher](json)
        case AuthorshipKind => WireCodec.decode[AuthorshipRecord](json)
        case PublicationTeamKind => WireCodec.decode[PublicationTeam](json)
        case CoauthorEdgeKind => WireCodec.decode[CoauthorEdge](json)
        case ResearcherMetricsKind => WireCodec.decode[ResearcherMetrics](json)
        case other => Left(Vector(ValidationError(
            "$",
            scholarchain.core.validation.ErrorCode.DecodeError,
            s"unknown kind $other"
          )))
      r.fold(errs, _ => null)
    catch case NonFatal(e) => s"validation failure: ${Option(e.getMessage).getOrElse("error")}"

  val checkUdf: UserDefinedFunction = udf(
    new UDF2[String, String, String] {
      def call(kind: String, json: String): String = check(kind, json)
    },
    StringType
  )
