package scholarchain.rag.plan

import scholarchain.core.model.{
  CollaborationMetric,
  OperationTarget,
  Provenance,
  QueryOperation,
  QueryPlan,
  RecordKind,
  SchemaVersions,
  SourceType,
  YearWindow
}
import scholarchain.core.text.NameNormalization
import scholarchain.core.validation.{Validation, Validators}
import scholarchain.rag.json.SchemaCheck
import scholarchain.rag.pipeline.{RunContext, RuntimeLimits}

/** Why a model reply was not accepted. The wire value is the only thing that ever goes back into a
  * retry prompt: a fixed code, never model text.
  */
enum RejectionCode(val wire: String):
  case NotJson extends RejectionCode("NOT_JSON")
  case Truncated extends RejectionCode("TRUNCATED")
  case DuplicateKey extends RejectionCode("DUPLICATE_KEY")
  case UnknownProperty extends RejectionCode("UNKNOWN_PROPERTY")
  case OperationNotAllowed extends RejectionCode("OPERATION_NOT_ALLOWED")
  case SchemaViolation extends RejectionCode("SCHEMA_VIOLATION")
  case PlanInvalid extends RejectionCode("PLAN_INVALID")
  case TargetMissing extends RejectionCode("TARGET_MISSING")
  case NameNotInQuestion extends RejectionCode("NAME_NOT_IN_QUESTION")
  case YearNotInQuestion extends RejectionCode("YEAR_NOT_IN_QUESTION")
  case TopicNotInQuestion extends RejectionCode("TOPIC_NOT_IN_QUESTION")
  case VenueNotInQuestion extends RejectionCode("VENUE_NOT_IN_QUESTION")
  case InstitutionNotInQuestion extends RejectionCode("INSTITUTION_NOT_IN_QUESTION")
  case QuerySyntaxInValue extends RejectionCode("QUERY_SYNTAX_IN_VALUE")

/** One reason a reply was refused. `detail` is for logs and tests (escaped and cut); it is never
  * placed in a prompt.
  */
final case class Rejection(code: RejectionCode, detail: String)

/** The parameters of one operation, as [[PlannerOutput.decode]] derives them from the flat reply
  * (the core plan's `targets` entry).
  */
final case class PlannerTarget(
    operation: QueryOperation,
    researcherNames: Vector[String],
    rankingMetric: Option[CollaborationMetric],
    resultLimit: Option[Int]
)

/** A reply that passed the schema check, as typed values. It is not a plan: [[QueryPlanMapper]]
  * turns it into the core record. `targets` is derived by [[PlannerOutput.decode]] and is not a
  * field of the model's reply (query-planner-output-v2 is flat).
  */
final case class PlannerOutput(
    operations: Vector[QueryOperation],
    targets: Vector[PlannerTarget],
    researcherNames: Vector[String],
    rankingMetric: Option[CollaborationMetric],
    resultLimit: Option[Int],
    windows: Vector[YearWindow],
    topics: Vector[String],
    institutions: Vector[String],
    venues: Vector[String]
)

object PlannerOutput:
  /** The metrics a ranking may use: the ones the storage rank templates serve. The schema's metric
    * enum must be a subset of the metrics outside this exclusion list.
    */
  val NotRankable: Set[CollaborationMetric] = Set(
    CollaborationMetric.ConnectedComponent,
    CollaborationMetric.ShortestPath,
    CollaborationMetric.Community
  )

  val SchemaVersion: String = "query-planner-output-v2"

  /** Operations that take the reply's `researcherNames`: each gets one target holding the whole
    * list.
    */
  val NameTaking: Set[QueryOperation] = Set(
    QueryOperation.ShortestPath,
    QueryOperation.CommunityComparison,
    QueryOperation.DirectCoauthors,
    QueryOperation.ComponentLookup,
    QueryOperation.MaximumTeamSize,
    QueryOperation.TemporalComparison
  )

  /** Name-taking operations that are about the name list as a whole (a pair, or a group), so they
    * can share one list without any guess.
    */
  val WholeListOperations: Set[QueryOperation] =
    Set(QueryOperation.ShortestPath, QueryOperation.CommunityComparison)

  /** Operations that take the reply's `resultLimit`. */
  val LimitTaking: Set[QueryOperation] = Set(
    QueryOperation.ResearcherRanking,
    QueryOperation.BridgeRanking,
    QueryOperation.DirectCoauthors
  )

  private val WindowPattern = "^([0-9]{4})-([0-9]{4})$".r

  private def window(s: String): YearWindow = s match
    case WindowPattern(a, b) => YearWindow(a.toInt, b.toInt)
    case _ => throw new NoSuchElementException("window")

  private def invalid(m: String) = Rejection(RejectionCode.PlanInvalid, m)

  /** Builds the core targets from the flat reply, or refuses it. Rules, each a refusal and never a
    * guess:
    *   - a name-taking operation gets one target with the whole `researcherNames` list;
    *   - RESEARCHER_RANKING gets `rankingMetric` and the limit; BRIDGE_RANKING gets BRIDGE and the
    *     limit; DIRECT_COAUTHORS gets the limit;
    *   - `rankingMetric` must belong to RESEARCHER_RANKING, or be BRIDGE with BRIDGE_RANKING;
    *   - `resultLimit` needs exactly one limit-taking operation in the plan (none, or several, is
    *     ambiguous);
    *   - two or more name-taking operations share a list of two or more names only when all of them
    *     are about the list as a whole (SHORTEST_PATH, COMMUNITY_COMPARISON); otherwise the
    *     question would need different name sets, which a flat plan cannot say.
    */
  def deriveTargets(
      ops: Vector[QueryOperation],
      names: Vector[String],
      metric: Option[CollaborationMetric],
      limit: Option[Int]
  ): Either[Vector[Rejection], Vector[PlannerTarget]] =
    val metricOk = metric.forall(m =>
      ops.contains(QueryOperation.ResearcherRanking) ||
        (ops.contains(QueryOperation.BridgeRanking) && m == CollaborationMetric.Bridge)
    )
    val limitOps = ops.filter(LimitTaking.contains)
    val nameOps = ops.filter(NameTaking.contains)
    val problems = Vector(
      Option.unless(metricOk)(
        "rankingMetric does not belong to RESEARCHER_RANKING or BRIDGE_RANKING"
      ),
      Option.when(limit.isDefined && limitOps.isEmpty)(
        "resultLimit is given but no operation takes a result limit"
      ),
      Option.when(limit.isDefined && limitOps.size > 1)(
        "resultLimit is ambiguous between " + limitOps.map(_.wire).mkString(" and ")
      ),
      Option.when(
        nameOps.size >= 2 && names.size >= 2 && !nameOps.forall(WholeListOperations.contains)
      )(
        "researcherNames cannot serve " + nameOps.map(_.wire).mkString(" and ") +
          " (one name list for several operations)"
      )
    ).flatten.map(invalid)
    if problems.nonEmpty then Left(problems)
    else
      val limitOp = limitOps.headOption.filter(_ => limit.isDefined)
      def lim(op: QueryOperation): Option[Int] = limit.filter(_ => limitOp.contains(op))
      Right(ops.flatMap { op =>
        if NameTaking.contains(op) then Some(PlannerTarget(op, names, None, lim(op)))
        else if op == QueryOperation.ResearcherRanking then
          Some(PlannerTarget(op, Vector.empty, metric, lim(op)))
        else if op == QueryOperation.BridgeRanking then
          Some(PlannerTarget(op, Vector.empty, Some(CollaborationMetric.Bridge), lim(op)))
        else None
      })

  /** Decodes a value that already passed [[SchemaCheck]]. Any mismatch that still shows up (a wire
    * value the build does not know) is a refusal, not a default.
    */
  def decode(json: ujson.Value): Either[Vector[Rejection], PlannerOutput] =
    def bad(m: String) = Vector(Rejection(RejectionCode.SchemaViolation, m))
    try
      val o = json.obj
      def strings(k: String): Vector[String] = o(k).arr.map(_.str).toVector
      val ops = o("operations").arr.toVector.map(v =>
        QueryOperation.values.find(
          _.wire == v.str
        ).getOrElse(throw new NoSuchElementException("op"))
      )
      val names = strings("researcherNames")
      val metric = o("rankingMetric") match
        case ujson.Null => None
        case v =>
          Some(
            CollaborationMetric.values.find(_.wire == v.str)
              .getOrElse(throw new NoSuchElementException("metric"))
          )
      val limit = o("resultLimit") match
        case ujson.Null => None
        case v => Some(v.num.toInt)
      val windows = strings("windows").map(window)
      deriveTargets(ops, names, metric, limit).map { targets =>
        PlannerOutput(
          ops,
          targets,
          names,
          metric,
          limit,
          windows,
          strings("topics"),
          strings("institutions"),
          strings("venues")
        )
      }
    catch
      case _: NoSuchElementException => Left(bad("a wire value this build does not know"))
      case _: ujson.Value.InvalidData => Left(bad("a value of the wrong JSON type"))
end PlannerOutput

/** Maps a validated [[PlannerOutput]] to the core `query-plan-v2` record and checks everything the
  * schema cannot say. Deterministic: no model, no store.
  *
  * Mapping:
  *   - `queryId`: supplied by the caller (the incarnation ID `qi:v1:...`, D-05 item 1), never by
  *     the model;
  *   - `question`: the user's text, stored as data;
  *   - `operations`, `researcherNames`, `windows`, `topics`, `institutions`, `venues`: the model's
  *     values, unchanged (no trimming, no reordering, no default); `targets`: derived from the flat
  *     reply by [[PlannerOutput.deriveTargets]];
  *   - `limits`: from configuration ([[RuntimeLimits.planLimits]]), never from the model;
  *   - `planVersion`: [[SchemaVersions.QueryPlanVersion]];
  *   - `provenance`: source `scholarchain`, the query ID as record ID, the caller's run and
  *     snapshot, the prompt version and the model version of the planner.
  *
  * Checks, each a refusal and never a repair:
  *   1. the core validator (`Validators` for `QueryPlan`) and `Validators.withinBounds` with the
  *      configured bounds;
  *   2. institutions are listed only together with INSTITUTION_FILTER (so a user filter is never
  *      dropped silently); every operation that needs parameters has a target (ranking, direct
  *      coauthors, shortest path, component lookup, community comparison);
  *   3. every researcher name occurs in the question (compared by `NameNormalization.lookupKey`, at
  *      word boundaries), so the model cannot invent a name;
  *   4. every window year occurs in the question as a number, so the model cannot invent a period;
  *   5. every topic, venue and institution is grounded in the question exactly like a name (lookup
  *      key at word boundaries), and none has query-syntax characters (`{ } ; \` backtick, `\`,
  *      angle brackets, control characters), even when the question itself contains them. These
  *      values are data and never reach a query as text; the rules stop an obedient or injected
  *      model from putting content into a plan that the question never named.
  */
object QueryPlanMapper:

  /** Operations that are meaningless without a target entry. */
  val NeedsTarget: Set[QueryOperation] = Set(
    QueryOperation.ResearcherRanking,
    QueryOperation.DirectCoauthors,
    QueryOperation.ShortestPath,
    QueryOperation.ComponentLookup,
    QueryOperation.CommunityComparison
  )

  private def contains(haystackKey: String, needleKey: String): Boolean =
    needleKey.nonEmpty && s" $haystackKey ".contains(s" $needleKey ")

  private def yearIn(question: String, year: Int): Boolean =
    java.util.regex.Pattern.compile(s"(?<![0-9])$year(?![0-9])").matcher(question).find()

  def map(
      out: PlannerOutput,
      question: String,
      queryId: String,
      run: RunContext,
      limits: RuntimeLimits,
      promptVersion: String,
      modelVersion: String
  ): Either[Vector[Rejection], QueryPlan] =
    val plan = QueryPlan(
      queryId = queryId,
      question = question,
      operations = out.operations,
      targets = out.targets.map(t =>
        OperationTarget(t.operation, t.researcherNames, t.rankingMetric, t.resultLimit)
      ),
      researcherNames = out.researcherNames,
      windows = out.windows,
      topics = out.topics,
      institutions = out.institutions,
      venues = out.venues,
      limits = limits.planLimits,
      planVersion = SchemaVersions.QueryPlanVersion,
      provenance = Provenance(
        SourceType.Scholarchain,
        queryId,
        run.snapshot,
        run.runId,
        RecordKind.QueryPlan.current,
        None,
        Some(promptVersion),
        Some(modelVersion),
        None
      )
    )
    import Validators.given
    val core = Validation.validate(plan).left.map(es =>
      Vector(
        Rejection(
          RejectionCode.PlanInvalid,
          es.take(5).map(e => SchemaCheck.show(e.toString, 120)).mkString("; ")
        )
      )
    ).fold(identity, _ => Vector.empty)
    val bounds = Validators.withinBounds(
      plan,
      limits.query.maxGraphLimit,
      limits.query.maxVectorLimit,
      limits.query.maxPathDepth,
      limits.maxWindows
    ).take(5).map(e =>
      Rejection(RejectionCode.PlanInvalid, SchemaCheck.show(e.toString, 120))
    )
    val targetOps = out.targets.map(_.operation).toSet
    val missing = (out.operations.toSet.intersect(NeedsTarget) -- targetOps).toVector
      .sortBy(_.wire).map(op =>
        Rejection(RejectionCode.TargetMissing, s"${op.wire} needs a target entry")
      )
    val qKey = NameNormalization.lookupKey(question)
    val ungroundedNames = out.researcherNames.filterNot(n =>
      contains(qKey, NameNormalization.lookupKey(n))
    ).map(n =>
      Rejection(RejectionCode.NameNotInQuestion, s"'${SchemaCheck.show(n)}' is not in the question")
    )
    val ungroundedYears = out.windows.flatMap(w => Vector(w.startYear, w.endYear)).distinct
      .filterNot(yearIn(question, _)).map(y =>
        Rejection(RejectionCode.YearNotInQuestion, s"year $y is not in the question")
      )
    // topics, venues and institutions are grounded in the question exactly like names (T1 defect):
    // a model, obedient or injected, cannot put a string into the plan that the question never
    // names; and a value with query-syntax characters is refused even when the question has it
    val ungroundedValues =
      ungrounded(qKey, out.topics, RejectionCode.TopicNotInQuestion, "topic") ++
        ungrounded(qKey, out.venues, RejectionCode.VenueNotInQuestion, "venue") ++
        ungrounded(qKey, out.institutions, RejectionCode.InstitutionNotInQuestion, "institution")
    val syntax = (out.topics ++ out.venues ++ out.institutions).filter(hasQuerySyntax).distinct.map(
      v =>
        Rejection(
          RejectionCode.QuerySyntaxInValue,
          s"'${SchemaCheck.show(v)}' has characters a topic, venue or institution name never needs"
        )
    )
    val institutionsWithoutOp =
      if out.institutions.nonEmpty && !out.operations.contains(QueryOperation.InstitutionFilter)
      then
        Vector(
          Rejection(
            RejectionCode.PlanInvalid,
            "institutions are listed without the INSTITUTION_FILTER operation"
          )
        )
      else Vector.empty
    val all =
      core ++ bounds ++ missing ++ institutionsWithoutOp ++ ungroundedNames ++ ungroundedYears ++
        ungroundedValues ++ syntax
    if all.isEmpty then Right(plan) else Left(all)

  private def ungrounded(
      qKey: String,
      values: Vector[String],
      code: RejectionCode,
      what: String
  ): Vector[Rejection] =
    values.filterNot(v => contains(qKey, NameNormalization.lookupKey(v))).map(v =>
      Rejection(code, s"$what '${SchemaCheck.show(v)}' is not in the question")
    )

  /** Characters that belong to query or markup syntax and to no topic, venue or institution name:
    * braces, semicolon, backtick, backslash, angle brackets and control characters. (Parentheses,
    * apostrophes, hyphens and `+` stay allowed: "AI (agents)", "C++", "Jean-Luc's lab".) The values
    * are data and never reach a query as text, so this is defence in depth on top of the grounding
    * rule.
    */
  def hasQuerySyntax(v: String): Boolean =
    v.exists(c => "{};`\\<>".indexOf(c) >= 0 || c < ' ' || (c >= 0x7f && c <= 0x9f))
end QueryPlanMapper
