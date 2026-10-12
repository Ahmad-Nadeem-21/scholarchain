package scholarchain.er.model

import scholarchain.core.model.{
  AuthorMention,
  SourceAuthorNamespace,
  SourceAuthorProfile,
  SourceType,
  WorkRecord
}
import scholarchain.core.validation.Validation
import scholarchain.core.validation.Validators.given
import scholarchain.er.normalize.ErNormalize

/** One author mention together with the work it appears on. */
final case class MentionRef(mention: AuthorMention, work: WorkRecord):
  def id: String = mention.mentionId

/** Read-only index of the source records entity resolution reads. Records are untrusted data: they
  * are validated with the core validators (provenance required) and never modified.
  *
  * @param citations
  *   cited work IDs per work, when a source supplies references. The core `work-v2` contract
  *   carries no reference list, so this is empty today and the citation feature is absent ("not
  *   comparable"), never negative.
  */
final case class ErContext(
    works: Map[String, WorkRecord],
    mentions: Map[String, MentionRef],
    profiles: Map[String, SourceAuthorProfile],
    citations: Map[String, Set[String]]
):
  /** DBLP person keys known in this snapshot: the source author IDs of DBLP mentions and of DBLP
    * person profiles (er-normalize dblpPerson form).
    */
  lazy val dblpPersonKeys: Set[String] =
    (mentions.values.filter(_.work.source == SourceType.Dblp).flatMap(_.mention.sourceAuthorId) ++
      profiles.values.filter(_.namespace == SourceAuthorNamespace.DblpPerson)
        .map(_.sourceAuthorId)).flatMap(ErNormalize.dblpPerson).toSet

  /** DBLP person keys per DBLP name: DBLP person profile display names and name variants, and the
    * printed names of DBLP mentions that carry a key. A name may map to several keys (homonyms).
    */
  lazy val dblpNameKeys: Map[String, Set[String]] =
    val fromMentions =
      for
        r <- mentions.values.toVector if r.work.source == SourceType.Dblp
        k <- r.mention.sourceAuthorId.flatMap(ErNormalize.dblpPerson).toVector
        n <- ErNormalize.dblpPerson(r.mention.rawName).toVector
      yield n -> k
    val fromProfiles =
      for
        p <- profiles.values.toVector if p.namespace == SourceAuthorNamespace.DblpPerson
        k <- ErNormalize.dblpPerson(p.sourceAuthorId).toVector
        n <- (p.displayName +: p.nameVariants).flatMap(ErNormalize.dblpPerson)
      yield n -> k
    (fromMentions ++ fromProfiles).groupMap(_._1)(_._2).view.mapValues(_.toSet).toMap

object ErContext:
  /** Builds the index. Records failing core validation, and duplicate IDs whose content differs,
    * are returned as errors (never defaulted, never silently dropped).
    */
  def build(
      works: Vector[WorkRecord],
      profiles: Vector[SourceAuthorProfile],
      citations: Map[String, Set[String]] = Map.empty
  ): Either[Vector[String], ErContext] =
    val workErrs = works.flatMap(w =>
      Validation.validate(w).left.toOption.toVector.flatten
        .map(e => s"work ${Option(w.workId).getOrElse("?")}: $e")
    )
    val profileErrs = profiles.flatMap(p =>
      Validation.validate(p).left.toOption.toVector.flatten
        .map(e => s"profile ${Option(p.profileKey).getOrElse("?")}: $e")
    )
    val dupWorks = works.groupBy(_.workId).collect {
      case (id, ws) if ws.distinct.size > 1 => s"work $id: duplicate ID with differing content"
    }
    val dupProfiles = profiles.groupBy(_.profileKey).collect {
      case (k, ps) if ps.distinct.size > 1 => s"profile $k: duplicate key with differing content"
    }
    val errs = workErrs ++ profileErrs ++ dupWorks.toVector.sorted ++ dupProfiles.toVector.sorted
    if errs.nonEmpty then Left(errs)
    else
      val ws = works.map(w => w.workId -> w).toMap
      val ms = ws.values.flatMap(w => w.authors.map(m => m.mentionId -> MentionRef(m, w))).toMap
      Right(ErContext(ws, ms, profiles.map(p => p.profileKey -> p).toMap, citations))
