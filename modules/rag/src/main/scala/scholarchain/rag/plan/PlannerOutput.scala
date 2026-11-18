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

/** The closed set of reasons behind a PLAN_INVALID refusal (and the refusal of an open window). One
  * wire value per rule, fixed in code: it never carries model text. Together with the JSON path of
  * the field the rule is about, it says exactly which rule rejected a schema-valid reply (rag-r8:
  * spike 7 refused 10 of 15 questions with a bare PLAN_INVALID).
  */
enum PlanRule(val wire: String):
  /** `rankingMetric` is set but the plan has no ranking operation that takes it. */
  case RankingMetricNotForOperations extends PlanRule("RANKING_METRIC_NOT_FOR_OPERATIONS")

  /** `resultLimit` is set but no operation in the plan takes a result limit. */
  case ResultLimitNoLimitOperation extends PlanRule("RESULT_LIMIT_NO_LIMIT_OPERATION")

  /** `resultLimit` would have to serve DIRECT_COAUTHORS and a ranking operation at once. */
  case ResultLimitDirectAndRanking extends PlanRule("RESULT_LIMIT_DIRECT_AND_RANKING")

  /** One `researcherNames` list for several operations that need different name sets. */
  case NameListSharedByOperations extends PlanRule("NAME_LIST_SHARED_BY_OPERATIONS")

  /** Institutions are listed without INSTITUTION_FILTER. */
  case InstitutionsWithoutFilter extends PlanRule("INSTITUTIONS_WITHOUT_FILTER")

  /** An open period ("since Y") has no served window that ends in or after Y. */
  case OpenWindowNotServed extends PlanRule("OPEN_WINDOW_NOT_SERVED")

  /** The core plan validator refused the plan; the core error code is in `Rejection.errorCode`. */
  case CoreValidation extends PlanRule("CORE_VALIDATION")

  /** A runtime bound (graph limit, vector limit, path depth, windows) is exceeded. */
  case BoundsViolation extends PlanRule("BOUNDS_VIOLATION")

  /** The caller's input to the plan check is unusable (blank question or query ID, no run). */
  case InvalidInput extends PlanRule("INVALID_INPUT")

/** One reason a reply was refused. `detail` is for logs and tests (escaped and cut); it is never
  * placed in a prompt.
  *
  * `path` is the JSON path of the field the rule is about (`$.rankingMetric`,
  * `$.researcherNames[1]`, ...), always built by code and checked by [[Rejection.safePath]], never
  * copied from the model. `rule` names the PLAN_INVALID rule (closed set [[PlanRule]]); it is empty
  * for the other codes, whose `code` is already specific. `errorCode` is the core `ErrorCode` case
  * name when `rule` is CORE_VALIDATION and empty otherwise. `pathCode` is the stable "path / CODE"
  * key a harness can count.
  */
final case class Rejection(
    code: RejectionCode,
    detail: String,
    path: String = "$",
    rule: Option[PlanRule] = None,
    errorCode: String = ""
):
  /** The specific closed code: the rule's wire for a PLAN_INVALID, otherwise the code's wire. */
  def specificCode: String = rule.fold(code.wire)(_.wire)

  /** `path / SPECIFIC_CODE`, or `path / SPECIFIC_CODE / ErrorCode` for a core validation error. */
  def pathCode: String =
    s"$path / $specificCode" + (if errorCode.nonEmpty then s" / $errorCode" else "")

object Rejection:
  private val SafePath = """^\$(\.[A-Za-z][A-Za-z0-9]{0,40}|\[[0-9]{1,3}\]){0,12}$""".r

  /** A path only if it is plain `$`, `.name` and `[index]` segments; anything else (a model-chosen
    * key, an odd character) becomes `$`. So a path can never carry model text.
    */
  def safePath(p: String): String =
    if p != null && SafePath.matches(p) then p else "$"

  private val SafeCode = "^[A-Za-z][A-Za-z0-9]{0,40}$".r

  def of(
      code: RejectionCode,
      detail: String,
      path: String,
      rule: Option[PlanRule] = None,
      errorCode: String = ""
  ): Rejection =
    Rejection(
      code,
      detail,
      safePath(path),
      rule,
      if errorCode != null && SafeCode.matches(errorCode) then errorCode else ""
    )

  /** A PLAN_INVALID with its rule and path. */
  def plan(rule: PlanRule, detail: String, path: String, errorCode: String = ""): Rejection =
    of(RejectionCode.PlanInvalid, detail, path, Some(rule), errorCode)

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
    venues: Vector[String],
    normalizations: Vector[Normalization] = Vector.empty
)

/** A closed code for a value the decoder ignored on purpose (rag-r10). It is a normalization, not a
  * rejection: the reply is accepted, the value is dropped from the plan, and the call and the
  * planned query record the code and the path.
  */
enum NormalizationCode(val wire: String):
  /** `rankingMetric` was set on a plan with no ranking operation (RESEARCHER_RANKING or
    * BRIDGE_RANKING). The schema requires the key, so a model fills it; it is dropped.
    */
  case RankingMetricIgnored extends NormalizationCode("RANKING_METRIC_IGNORED")

/** One normalization: its closed code and the JSON path of the ignored field (built by code). */
final case class Normalization(code: NormalizationCode, path: String):
  def pathCode: String = s"$path / ${code.wire}"

/** An open-ended period the question gave as a start year only ("since 2015"): the planner wrote
  * `Y-9999`, and CODE replaced the end by the end of the latest served window. `resolved` is the
  * window in the plan; `servedWindows` are the served window keys the end was taken from. The
  * answer states this (a system statement), so the end year is never presented as the user's.
  */
final case class OpenWindow(startYear: Int, resolved: YearWindow, servedWindows: Vector[String])

object PlannerOutput:
  /** The end year the planner writes for "no end year" ("since 2015" is `2015-9999`). It is never
    * stored: the mapper replaces it with the end of the latest served window, or refuses the reply.
    */
  val OpenEndYear: Int = 9999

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

  /** The operations whose rows are ranked researchers of the whole graph: one `resultLimit` serves
    * all of them at once ("the top ten researchers by C and by bridge importance").
    */
  val RankingOperations: Set[QueryOperation] =
    Set(QueryOperation.ResearcherRanking, QueryOperation.BridgeRanking)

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

  private def invalid(rule: PlanRule, m: String, path: String) = Rejection.plan(rule, m, path)

  /** Builds the core targets from the flat reply, or refuses it. Rules, each a refusal and never a
    * guess:
    *   - a name-taking operation gets one target with the whole `researcherNames` list;
    *   - RESEARCHER_RANKING gets `rankingMetric` and the limit; BRIDGE_RANKING gets BRIDGE and the
    *     limit; DIRECT_COAUTHORS gets the limit;
    *   - `rankingMetric` must belong to RESEARCHER_RANKING, or be BRIDGE with BRIDGE_RANKING;
    *   - `resultLimit` needs at least one limit-taking operation in the plan. One limit applies to
    *     every ranking operation (RESEARCHER_RANKING, BRIDGE_RANKING) jointly: each gets the same
    *     limit. It is refused only when no operation takes a limit, or when DIRECT_COAUTHORS (a
    *     list of one researcher's coauthors) is planned together with a ranking operation, because
    *     one number cannot count both kinds of rows;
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
        invalid(
          PlanRule.RankingMetricNotForOperations,
          "rankingMetric does not belong to RESEARCHER_RANKING or BRIDGE_RANKING",
          "$.rankingMetric"
        )
      ),
      Option.when(limit.isDefined && limitOps.isEmpty)(
        invalid(
          PlanRule.ResultLimitNoLimitOperation,
          "resultLimit is given but no operation takes a result limit",
          "$.resultLimit"
        )
      ),
      Option.when(
        limit.isDefined && limitOps.contains(QueryOperation.DirectCoauthors) &&
          limitOps.exists(RankingOperations.contains)
      )(
        invalid(
          PlanRule.ResultLimitDirectAndRanking,
          "resultLimit cannot serve DIRECT_COAUTHORS together with " +
            limitOps.filter(RankingOperations.contains).map(_.wire).mkString(" and ") +
            " (coauthors of a researcher and ranked researchers are counted separately)",
          "$.resultLimit"
        )
      ),
      Option.when(
        nameOps.size >= 2 && names.size >= 2 && !nameOps.forall(WholeListOperations.contains)
      )(
        invalid(
          PlanRule.NameListSharedByOperations,
          "researcherNames cannot serve " + nameOps.map(_.wire).mkString(" and ") +
            " (one name list for several operations)",
          "$.researcherNames"
        )
      )
    ).flatten
    if problems.nonEmpty then Left(problems)
    else
      def lim(op: QueryOperation): Option[Int] = limit.filter(_ => limitOps.contains(op))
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
    // the field being decoded: a fixed path, so a refusal says which field it was about
    var at = "$"
    def bad(m: String) = Vector(Rejection.of(RejectionCode.SchemaViolation, m, at))
    try
      val o = json.obj
      def strings(k: String): Vector[String] =
        at = s"$$.$k"
        o(k).arr.map(_.str).toVector
      at = "$.operations"
      val ops = o("operations").arr.toVector.map(v =>
        QueryOperation.values.find(
          _.wire == v.str
        ).getOrElse(throw new NoSuchElementException("op"))
      )
      val names = strings("researcherNames")
      at = "$.rankingMetric"
      val rawMetric = o("rankingMetric") match
        case ujson.Null => None
        case v =>
          Some(
            CollaborationMetric.values.find(_.wire == v.str)
              .getOrElse(throw new NoSuchElementException("metric"))
          )
      // The schema requires the key, so a model fills it even for a plan with no ranking. A metric
      // on such a plan is ignored (dropped, with a closed code); a plan WITH a ranking operation
      // keeps the strict rule in deriveTargets (a wrong metric is still a refusal).
      val hasRanking = ops.exists(RankingOperations.contains)
      val (metric, normalizations) =
        if rawMetric.isDefined && !hasRanking then
          (None, Vector(Normalization(NormalizationCode.RankingMetricIgnored, "$.rankingMetric")))
        else (rawMetric, Vector.empty[Normalization])
      at = "$.resultLimit"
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
          strings("venues"),
          normalizations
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
      modelVersion: String,
      servedWindows: Vector[String] = Vector.empty
  ): Either[Vector[Rejection], QueryPlan] =
    mapResolved(out, question, queryId, run, limits, promptVersion, modelVersion, servedWindows)
      .map(_._1)

  /** True when the question gives `year` as the START of an open period: "since 2015", "from 2015",
    * "starting (in) 2015", "beginning (in) 2015", "2015 onwards", "2015 and later". Any end the
    * user states makes it not open: another year anywhere in the question ("from 2015 to 2019",
    * "since 2015, ending 2019"), or an end word (until, till, ending, ends, up to, before). The
    * reply's own claim is never enough.
    */
  def hasOpenStartCue(question: String, year: Int): Boolean =
    val y = s"(?<![0-9])$year(?![0-9])"
    val noEnd = "(?!\\s*(?:to|until|till|through|thru|-|\\u2013|\\u2014)\\s*[0-9]{4})"
    val before = java.util.regex.Pattern.compile(
      "(?i)\\b(?:since|from|starting|beginning)\\s+(?:in\\s+|from\\s+)?(?:the\\s+year\\s+|year\\s+)?" +
        y + noEnd
    )
    val after = java.util.regex.Pattern.compile(
      "(?i)" + y + "\\s*(?:onwards?|and\\s+(?:later|after|beyond)|or\\s+(?:later|after))\\b"
    )
    // An end the user stated contradicts an open period: any other year in the question, or an end
    // word ("until", "ending", "before", ...), refuses the open-start reading (fail closed).
    val otherYear = java.util.regex.Pattern.compile("(?<![0-9])[0-9]{4}(?![0-9])").matcher(question)
    val hasOtherYear = Iterator.continually(otherYear.find()).takeWhile(identity)
      .exists(_ => otherYear.group() != year.toString)
    val endWord = java.util.regex.Pattern.compile(
      "(?i)\\b(?:until|till|ending|ends?|up\\s+to|before)\\b"
    ).matcher(question).find()
    !hasOtherYear && !endWord &&
    (before.matcher(question).find() || after.matcher(question).find())

  /** Replaces each open end (`Y-9999`) by the end of the latest served window, or refuses it. The
    * start year must be in the question as an open-start phrase; the end is accepted only because
    * code took it from `servedWindows`. A window that is not open is returned unchanged.
    */
  private def resolveOpen(
      windows: Vector[YearWindow],
      question: String,
      servedWindows: Vector[String]
  ): (Vector[YearWindow], Vector[OpenWindow], Vector[Rejection]) =
    val served = servedWindows.flatMap(k => scholarchain.rag.graph.WindowExpansion.parse(k))
    val resolved = windows.zipWithIndex.map[Either[Rejection, (YearWindow, Option[OpenWindow])]] {
      case (w, i) =>
        val at = s"$$.windows[$i]"
        if w.endYear != PlannerOutput.OpenEndYear || w.startYear == PlannerOutput.OpenEndYear then
          Right((w, None))
        else if !yearIn(question, w.startYear) then
          Left(Rejection.of(
            RejectionCode.YearNotInQuestion,
            s"year ${w.startYear} is not in the question",
            at
          ))
        else if !hasOpenStartCue(question, w.startYear) then
          Left(
            Rejection.of(
              RejectionCode.YearNotInQuestion,
              s"an open end is allowed only for a question that starts a period at ${w.startYear} " +
                "(since, from, starting, onwards) and gives no end year",
              at
            )
          )
        else
          served.map(_.endYear).filter(_ >= w.startYear).maxOption match
            case None =>
              Left(
                Rejection.plan(
                  PlanRule.OpenWindowNotServed,
                  s"no served window ends in or after ${w.startYear}, so an open period cannot be resolved",
                  at
                )
              )
            case Some(end) =>
              val r = YearWindow(w.startYear, end)
              Right((r, Some(OpenWindow(w.startYear, r, servedWindows.distinct.sorted))))
    }
    (
      resolved.zip(windows).map {
        case (Right((r, _)), _) => r
        case (Left(_), original) => original
      },
      resolved.collect { case Right((_, Some(o))) => o },
      resolved.collect { case Left(r) => r }
    )

  /** [[map]] plus the open windows that were resolved (for the answer's system statement). */
  def mapResolved(
      out: PlannerOutput,
      question: String,
      queryId: String,
      run: RunContext,
      limits: RuntimeLimits,
      promptVersion: String,
      modelVersion: String,
      servedWindows: Vector[String] = Vector.empty
  ): Either[Vector[Rejection], (QueryPlan, Vector[OpenWindow])] =
    val (planWindows, opens, openRejections) = resolveOpen(out.windows, question, servedWindows)
    val plan = QueryPlan(
      queryId = queryId,
      question = question,
      operations = out.operations,
      targets = out.targets.map(t =>
        OperationTarget(t.operation, t.researcherNames, t.rankingMetric, t.resultLimit)
      ),
      researcherNames = out.researcherNames,
      windows = planWindows,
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
    // one refusal per core error, each with its path and its core ErrorCode (no free text)
    val core = Validation.validate(plan).left.map(es =>
      es.take(5).map(e =>
        Rejection.plan(
          PlanRule.CoreValidation,
          SchemaCheck.show(e.toString, 120),
          e.path,
          e.code.toString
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
      Rejection.plan(
        PlanRule.BoundsViolation,
        SchemaCheck.show(e.toString, 120),
        e.path,
        e.code.toString
      )
    )
    val targetOps = out.targets.map(_.operation).toSet
    val missing = (out.operations.toSet.intersect(NeedsTarget) -- targetOps).toVector
      .sortBy(_.wire).map(op =>
        Rejection.of(
          RejectionCode.TargetMissing,
          s"${op.wire} needs a target entry",
          s"$$.operations[${out.operations.indexOf(op)}]"
        )
      )
    val qKey = NameNormalization.lookupKey(question)
    val ungroundedNames = out.researcherNames.zipWithIndex.filterNot((n, _) =>
      contains(qKey, NameNormalization.lookupKey(n))
    ).map((n, i) =>
      Rejection.of(
        RejectionCode.NameNotInQuestion,
        s"'${SchemaCheck.show(n)}' is not in the question",
        s"$$.researcherNames[$i]"
      )
    )
    // an open window's end was taken from the served windows by code: only its start is grounded
    val openOriginals = out.windows.filter(w =>
      w.endYear == PlannerOutput.OpenEndYear && w.startYear != PlannerOutput.OpenEndYear
    )
    val ungroundedYears = out.windows.zipWithIndex.flatMap((w, i) =>
      (if openOriginals.contains(w) then Vector(w.startYear) else Vector(w.startYear, w.endYear))
        .map(y => (y, i))
    ).distinctBy(_._1).filterNot((y, _) => yearIn(question, y)).map((y, i) =>
      Rejection.of(
        RejectionCode.YearNotInQuestion,
        s"year $y is not in the question",
        s"$$.windows[$i]"
      )
    )
    // topics, venues and institutions are grounded in the question exactly like names (T1 defect):
    // a model, obedient or injected, cannot put a string into the plan that the question never
    // names; and a value with query-syntax characters is refused even when the question has it
    val ungroundedValues =
      ungrounded(qKey, out.topics, RejectionCode.TopicNotInQuestion, "topic", "$.topics") ++
        ungrounded(qKey, out.venues, RejectionCode.VenueNotInQuestion, "venue", "$.venues") ++
        ungrounded(
          qKey,
          out.institutions,
          RejectionCode.InstitutionNotInQuestion,
          "institution",
          "$.institutions"
        )
    val syntax = Vector(
      "$.topics" -> out.topics,
      "$.venues" -> out.venues,
      "$.institutions" -> out.institutions
    ).flatMap((field, vs) =>
      vs.zipWithIndex.filter((v, _) => hasQuerySyntax(v)).map((v, i) =>
        Rejection.of(
          RejectionCode.QuerySyntaxInValue,
          s"'${SchemaCheck.show(v)}' has characters a topic, venue or institution name never needs",
          s"$field[$i]"
        )
      )
    )
    val institutionsWithoutOp =
      if out.institutions.nonEmpty && !out.operations.contains(QueryOperation.InstitutionFilter)
      then
        Vector(
          Rejection.plan(
            PlanRule.InstitutionsWithoutFilter,
            "institutions are listed without the INSTITUTION_FILTER operation",
            "$.institutions"
          )
        )
      else Vector.empty
    val all =
      openRejections ++ core ++ bounds ++ missing ++ institutionsWithoutOp ++ ungroundedNames ++
        ungroundedYears ++ ungroundedValues ++ syntax
    if all.isEmpty then Right((plan, opens)) else Left(all)

  private def ungrounded(
      qKey: String,
      values: Vector[String],
      code: RejectionCode,
      what: String,
      field: String
  ): Vector[Rejection] =
    values.zipWithIndex.filterNot((v, _) => contains(qKey, NameNormalization.lookupKey(v))).map(
      (v, i) =>
        Rejection.of(code, s"$what '${SchemaCheck.show(v)}' is not in the question", s"$field[$i]")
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
