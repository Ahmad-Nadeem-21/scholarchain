package scholarchain.storage.neptune.read

import scala.collection.mutable.ArrayBuffer

import scholarchain.core.ids.{IdSyntax, ResearcherId}
import scholarchain.core.model.MatchOutcome
import scholarchain.storage.StorageError
import scholarchain.storage.manifest.JsonFields
import scholarchain.storage.neptune.GraphColumnContract
import scholarchain.storage.s3.ObjectStoreRules

/** Strict decoding of the two Phase 9 read templates (`mentions-by-normalized-name-v1` and
  * `rank-by-metric-v1`). Like [[ResultDecoder]]: a missing, null, mistyped or unknown column, an ID
  * that fails its core validator, a value outside its closed set, a duplicate row, or rows that are
  * not in the template's order refuse the whole result. At most [[ResultDecoder.MaxProblems]]
  * problems are reported. Nothing is defaulted.
  */
private[storage] object NameRankDecoder:

  private def fail[A](template: GraphTemplate, problems: Iterable[String]): Left[StorageError, A] =
    val shown = problems.toVector.take(ResultDecoder.MaxProblems)
    val more = problems.size - shown.size
    Left(
      StorageError.Invalid(
        s"graph query result ${template.id}",
        shown ++ (if more > 0 then Vector(s"... and $more more problem(s)") else Vector.empty)
      )
    )

  private def objects(
      rows: Vector[ujson.Value],
      path: String,
      problems: ArrayBuffer[String]
  ): Vector[(ujson.Obj, String)] =
    rows.zipWithIndex.flatMap {
      case (o: ujson.Obj, i) => Some((o, s"$path[$i]"))
      case (_, i) => problems += s"$path[$i]: row must be an object"; None
    }

  private def duplicates(xs: Vector[String]): Vector[String] =
    xs.groupBy(identity).collect { case (k, v) if v.size > 1 => k }.toVector.sorted

  // ------------------------------------------------------------------ candidates by name

  private val CandidateKeys = Set(
    "researcherId",
    "displayName",
    "identityStatus",
    "identityPolicyVersion",
    "researcherMentionCount",
    "nameMentionCount",
    "sourceAuthorIds",
    "orcids",
    "resolutionStatuses",
    "matchOutcomes",
    "resolutionPolicyVersions",
    "minConfidence",
    "maxConfidence",
    "affiliationIds"
  )

  private val OutcomeWires: Set[String] = MatchOutcome.values.map(_.wire).toSet

  /** The list as `BoundedIds`: sorted, cut to [[GraphQueryLimits.MaxListedIds]], with the number of
    * distinct values the store returned. A repeated value is a problem (`collect(DISTINCT)`).
    */
  private def bounded(
      name: String,
      path: String,
      xs: Vector[String],
      problems: ArrayBuffer[String]
  ): BoundedIds =
    duplicates(xs).headOption.foreach(d =>
      problems += s"$path.$name: ${ObjectStoreRules.show(d)} appears more than once"
    )
    val sorted = xs.distinct.sorted
    BoundedIds(sorted.take(GraphQueryLimits.MaxListedIds), sorted.size)

  def candidates(
      q: MentionsByNormalizedNameQuery,
      rows: Vector[ujson.Value]
  ): Either[StorageError, NameCandidates] =
    val template = GraphTemplate.MentionsByNormalizedName
    val problems = ArrayBuffer.empty[String]
    if rows.size > q.limit + 1 then
      problems += s"${template.id}: ${rows.size} rows for a limit of ${q.limit}"
    val views = objects(rows, template.id, problems).flatMap((row, path) =>
      candidateRow(row, path, problems)
    )
    duplicates(views.map(_.researcherId)).foreach(d =>
      problems += s"researcher ${ObjectStoreRules.show(d)} appears more than once"
    )
    views.zip(views.drop(1)).foreach { (a, b) =>
      val inOrder = a.nameMentionCount > b.nameMentionCount ||
        (a.nameMentionCount == b.nameMentionCount && a.researcherId < b.researcherId)
      if !inOrder then
        problems += s"rows are not ordered by nameMentionCount descending, then researcherId"
    }
    if problems.nonEmpty then fail(template, problems)
    else
      // the one extra row the query asked for only tells that the list was cut
      Right(NameCandidates(q.normalizedName, q.limit, views.take(q.limit), views.size > q.limit))

  private def candidateRow(
      row: ujson.Obj,
      path: String,
      problems: ArrayBuffer[String]
  ): Option[NameCandidate] =
    val start = problems.size
    val f = new JsonFields(row, path)
    val id = f.str("researcherId")
    val name = f.str("displayName")
    val status = f.str("identityStatus")
    val policy = f.str("identityPolicyVersion")
    val total = f.nonNegativeLong("researcherMentionCount")
    val named = f.nonNegativeLong("nameMentionCount")
    val authors = f.strings("sourceAuthorIds")
    val orcids = f.strings("orcids")
    val statuses = f.strings("resolutionStatuses")
    val outcomes = f.strings("matchOutcomes")
    val policies = f.strings("resolutionPolicyVersions")
    val minC = f.finiteDouble("minConfidence")
    val maxC = f.finiteDouble("maxConfidence")
    val affiliations = f.strings("affiliationIds")
    f.noOtherKeys(CandidateKeys)
    val clean = f.problems.isEmpty
    problems ++= f.problems
    if clean then
      if !ResearcherId.isAnchored(id) then
        problems += s"$path.researcherId: ${ObjectStoreRules.show(id)} is not a scr:v2 researcher ID"
      if !GraphColumnContract.IdentityStatuses.contains(status) then
        problems += s"$path.identityStatus: unknown status ${ObjectStoreRules.show(status)}"
      if total < 1 then problems += s"$path.researcherMentionCount: must be at least 1"
      if named < 1 then problems += s"$path.nameMentionCount: must be at least 1"
      if named > total then
        problems += s"$path.nameMentionCount: $named is over researcherMentionCount $total"
      if statuses.isEmpty then problems += s"$path.resolutionStatuses: must not be empty"
      statuses.filterNot(GraphColumnContract.ResolutionStatuses.contains).foreach(s =>
        problems += s"$path.resolutionStatuses: unknown status ${ObjectStoreRules.show(s)}"
      )
      if outcomes.isEmpty then problems += s"$path.matchOutcomes: must not be empty"
      outcomes.filterNot(OutcomeWires.contains).foreach(o =>
        problems += s"$path.matchOutcomes: unknown outcome ${ObjectStoreRules.show(o)}"
      )
      if statuses.distinct.size.toLong > named || outcomes.distinct.size.toLong > named then
        problems += s"$path: more distinct statuses or outcomes than mentions of the name"
      if minC < 0.0 || maxC > 1.0 || minC > maxC then
        problems += s"$path.minConfidence: $minC to $maxC is not a range inside [0, 1]"
      affiliations.filterNot(IdSyntax.isNamespaced).foreach(a =>
        problems += s"$path.affiliationIds: malformed institution ID ${ObjectStoreRules.show(a)}"
      )
    val authorIds = bounded("sourceAuthorIds", path, authors, problems)
    val orcidIds = bounded("orcids", path, orcids, problems)
    val affiliationIds = bounded("affiliationIds", path, affiliations, problems)
    val statusList = bounded("resolutionStatuses", path, statuses, problems).values
    val outcomeList = bounded("matchOutcomes", path, outcomes, problems).values
    val policyList = bounded("resolutionPolicyVersions", path, policies, problems).values
    if problems.size == start then
      Some(
        NameCandidate(
          id,
          name,
          status,
          policy,
          total,
          named,
          ResolutionSummary(statusList, outcomeList, policyList, minC, maxC),
          authorIds,
          orcidIds,
          affiliationIds
        )
      )
    else None

  // ------------------------------------------------------------------ ranking

  private val RankBaseKeys = Set("researcherId", "displayName", "metricValue", "metricVersion")

  def ranking(
      q: RankByMetricQuery,
      rows: Vector[ujson.Value]
  ): Either[StorageError, RankedResearchers] =
    GraphTemplate.rankingOf(q.metric).flatMap(t => t.rank.map(t -> _)) match
      case None =>
        Left(StorageError.InvalidArgument(s"metric ${q.metric} is not rankable"))
      case Some((template, spec)) =>
        val problems = ArrayBuffer.empty[String]
        if rows.size > q.limit + 1 then
          problems += s"${template.id}: ${rows.size} rows for a limit of ${q.limit}"
        val keys = RankBaseKeys ++ spec.companion
        val views = objects(rows, template.id, problems).flatMap { (row, path) =>
          val f = new JsonFields(row, path)
          val id = f.str("researcherId")
          val name = f.str("displayName")
          val value = spec.value match
            case RankValue.Count => f.nonNegativeLong("metricValue").toDouble
            case RankValue.Ratio => f.finiteDouble("metricValue")
          val version = f.str("metricVersion")
          val method = spec.companion.flatMap(c => f.optStr(c))
          f.noOtherKeys(keys)
          if id.nonEmpty && !ResearcherId.isAnchored(id) then
            f.problems +=
              s"$path.researcherId: ${ObjectStoreRules.show(id)} is not a scr:v2 researcher ID"
          problems ++= f.problems
          if f.problems.isEmpty then Some((id, name, value, version, method)) else None
        }
        duplicates(views.map(_._1)).foreach(d =>
          problems += s"researcher ${ObjectStoreRules.show(d)} appears more than once"
        )
        views.zip(views.drop(1)).foreach { (a, b) =>
          val inOrder = a._3 > b._3 || (a._3 == b._3 && a._1 < b._1)
          if !inOrder then
            problems += "rows are not ordered by metricValue descending, then researcherId"
        }
        if problems.nonEmpty then fail(template, problems)
        else
          val shown = views.take(q.limit).zipWithIndex.map {
            case ((id, name, value, version, method), i) =>
              RankedResearcher(i + 1, id, name, value, version, method)
          }
          Right(RankedResearchers(q.metric, q.window, q.limit, shown, views.size > q.limit))
