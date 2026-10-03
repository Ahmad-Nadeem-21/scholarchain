package scholarchain.hadoop.teams

import upickle.default.ReadWriter

import scholarchain.core.ids.CanonicalOrder
import scholarchain.core.model.{
  AuthorMention,
  CoauthorPairCandidate,
  Provenance,
  PublicationMentionTeam,
  RecordKind,
  SourceType,
  WorkRecord
}
import scholarchain.core.validation.Validation
import scholarchain.core.validation.Validators.given

/** Report record for a work whose team exceeds the configured maximum. Its pairs are counted and
  * reported, not expanded. Format owned by hadoop-engineer (`hadoop-oversize-team-v1`).
  */
final case class OversizeTeam(
    reportSchemaVersion: String,
    workId: String,
    source: SourceType,
    sourceRecordId: String,
    snapshot: String,
    runId: String,
    year: Option[Int],
    teamSize: Int,
    maxTeamSize: Int,
    pairsNotExpanded: Long,
    mentionIds: Vector[String]
) derives ReadWriter

object OversizeTeam:
  val SchemaVersion = "hadoop-oversize-team-v1"

object PairExpansion:
  /** n * (n - 1) / 2, in Long so large teams cannot overflow. */
  def pairCount(n: Int): Long = if n < 2 then 0L else n.toLong * (n - 1) / 2

  /** The work's source provenance (dataset, record ID, snapshot, content hash, normalization
    * version) re-stamped with this run's ID and the derived record's schema version.
    */
  private def derivedProvenance(w: WorkRecord, runId: String, kind: RecordKind): Provenance =
    Provenance(
      sourceDataset = w.provenance.sourceDataset,
      sourceRecordId = w.provenance.sourceRecordId,
      snapshot = w.provenance.snapshot,
      runId = runId,
      schemaVersion = kind.current,
      policyVersion = w.provenance.policyVersion,
      promptVersion = None,
      modelVersion = None,
      contentHash = w.provenance.contentHash
    )

  private def valid[A](a: A)(using scholarchain.core.validation.Validator[A]): A =
    Validation.validate(a).fold(
      es => throw new IllegalStateException(s"generated an invalid record: ${es.mkString("; ")}"),
      identity
    )

  /** The ordered author-mention team of a work (PublicationMentionTeam), or None for a work with no
    * author mention (core requires teamSize >= 1). Oversize teams get a team record too: it is
    * linear in the team size, and Spark needs the team size for M_r.
    */
  def team(w: WorkRecord, runId: String): Option[PublicationMentionTeam] =
    Option.when(w.authors.nonEmpty)(valid(PublicationMentionTeam(
      w.workId,
      w.year,
      w.authors.map(_.mentionId),
      w.authors.size,
      derivedProvenance(w, runId, RecordKind.PublicationMentionTeam)
    )))

  /** Both mentions carry the same non-empty source author key (exact string equality). */
  def sameSourceAuthor(a: AuthorMention, b: AuthorMention): Boolean =
    a.sourceAuthorId.exists(_.nonEmpty) && a.sourceAuthorId == b.sourceAuthorId

  /** Expands a work's ordered author mentions into every unordered mention pair, or reports the
    * work as oversize when it has more than `maxTeamSize` authors.
    *
    * A team of n mentions yields exactly n(n-1)/2 pairs, one per position pair i < j, before any
    * consolidation. Each pair keeps the work ID, year, team size, both positions (following the
    * canonically ordered mention IDs), and the work's source provenance; `runId` is this run's ID.
    * Mentions are distinct by construction (one mention ID per position), so no pair is a
    * self-pair. A pair whose two mentions repeat the same source author key is kept and marked
    * `sameSourceAuthor = true` (Human-approved decision (Phase 4, repair-01)); deciding whether the
    * two mentions are one person is entity resolution's job.
    */
  def expand(
      w: WorkRecord,
      runId: String,
      maxTeamSize: Int
  ): Either[OversizeTeam, Vector[CoauthorPairCandidate]] =
    val n = w.authors.size
    if n > maxTeamSize then
      Left(OversizeTeam(
        OversizeTeam.SchemaVersion,
        w.workId,
        w.source,
        w.sourceRecordId,
        w.provenance.snapshot,
        runId,
        w.year,
        n,
        maxTeamSize,
        pairCount(n),
        w.authors.map(_.mentionId)
      ))
    else
      val prov = derivedProvenance(w, runId, RecordKind.CoauthorPairCandidate)
      val ms = w.authors
      val out = Vector.newBuilder[CoauthorPairCandidate]
      var i = 0
      while i < n do
        var j = i + 1
        while j < n do
          val (a, b) = (ms(i), ms(j))
          val (first, second) =
            if CanonicalOrder.compare(a.mentionId, b.mentionId) < 0 then (a, b) else (b, a)
          out += valid(CoauthorPairCandidate(
            workId = w.workId,
            year = w.year,
            mentionA = first.mentionId,
            mentionB = second.mentionId,
            positionA = first.position,
            positionB = second.position,
            teamSize = n,
            sameSourceAuthor = sameSourceAuthor(a, b),
            provenance = prov
          ))
          j += 1
        i += 1
      Right(out.result())
