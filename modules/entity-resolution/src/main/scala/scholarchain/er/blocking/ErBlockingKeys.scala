package scholarchain.er.blocking

import scholarchain.core.model.WorkRecord
import scholarchain.er.ids.{ExactIdentifiers, IdNamespace, IdRules}
import scholarchain.er.model.{ErContext, MentionRef}
import scholarchain.er.normalize.ErNormalize

/** ER blocking-key families `er-block-keys-v2` (= the v1 families below, with work keys computed
  * under er-normalize-v2, so a `10.48550/arXiv.<id>` DOI keys as `arxiv:<id>`).
  *
  * These are the entity-resolution blocking policy: the recommended specification for the Hadoop
  * blocking job (which hadoop-engineer owns and implements) and the key set ER uses to build recall
  * probes for the review queue. Mention external-ID keys deliberately include profile-asserted
  * identifiers: blocking is for recall, and an asserted identifier is a good reason to compare.
  *
  * Phase 5 decision against the six Phase 4 families (evidence: the 251 Phase 4 candidates are 133
  * distinct pairs; every `mention-normalized-name` pair is also a `mention-surname-initial` pair,
  * and every `work-normalized-title-year` pair is also a `work-normalized-title` pair):
  *   - `mention-surname-initial`: CONFIRM (`<family>|<first initial>`), now on the er-normalize
  *     name (comma order fixed, homonym suffix dropped). Oversize blocks sub-block by
  *     `mention-surname-initial-coauthor` instead of being only capped.
  *   - `mention-normalized-name`: DROP for names with two or more tokens (strict subset of
  *     surname-initial, 81 + 6 of 87 Phase 4 candidates duplicated); REPLACE by `mention-mononym`
  *     for one-token names, which surname-initial cannot key.
  *   - `mention-orcid`: CONFIRM and WIDEN to `mention-external-id` (ORCID, DBLP person, OpenAlex
  *     author, S2 author), including identifiers asserted by the mention's source author profile.
  *     In Phase 4 no DBLP mention carried an ORCID; the links come from profiles.
  *   - `work-normalized-title`: CONFIRM, on the markup-free er-normalize title. Oversize blocks
  *     sub-block by year (`work-title-year`) instead of being only capped.
  *   - `work-normalized-title-year`: DROP as a standalone family (strict subset of title, 13 of 13
  *     Phase 4 candidates duplicated); keep only as the oversize sub-key.
  *   - `work-doi`: CONFIRM and WIDEN to `work-external-id` (DOI, arXiv, DBLP key, OpenAlex, S2), so
  *     DBLP-key and arXiv links block without a shared DOI.
  *   - ADD `mention-sorted-name-tokens` (sorted name tokens; catches family-first order variants).
  */
enum ErBlockFamily(val wire: String, val forMentions: Boolean):
  case MentionSurnameInitial extends ErBlockFamily("mention-surname-initial", true)
  case MentionSurnameInitialCoauthor
      extends ErBlockFamily("mention-surname-initial-coauthor", true)
  case MentionMononym extends ErBlockFamily("mention-mononym", true)
  case MentionSortedNameTokens extends ErBlockFamily("mention-sorted-name-tokens", true)
  case MentionExternalId extends ErBlockFamily("mention-external-id", true)
  case WorkTitle extends ErBlockFamily("work-title", false)
  case WorkTitleYear extends ErBlockFamily("work-title-year", false)
  case WorkExternalId extends ErBlockFamily("work-external-id", false)

object ErBlockingKeys:
  private val MentionIdNs =
    Vector(
      IdNamespace.Orcid,
      IdNamespace.DblpPerson,
      IdNamespace.OpenAlexAuthor,
      IdNamespace.S2Author
    )
  private val WorkIdNs =
    Vector(
      IdNamespace.Doi,
      IdNamespace.Arxiv,
      IdNamespace.DblpKey,
      IdNamespace.OpenAlexWork,
      IdNamespace.S2Paper
    )

  /** Block keys of one mention. */
  def mention(ctx: ErContext, r: MentionRef): Vector[(ErBlockFamily, String)] =
    val n = ErNormalize.name(r.mention.rawName)
    val si = n.surnameInitialKey
    val coauthorSurnames = r.work.authors.filter(_.position != r.mention.position)
      .flatMap(m => ErNormalize.name(m.rawName).surname).distinct.sorted
    val ids = ExactIdentifiers.ofMention(r, ctx)
    Vector(
      si.map(ErBlockFamily.MentionSurnameInitial -> _).toVector,
      si.toVector.flatMap(k =>
        coauthorSurnames.map(c => ErBlockFamily.MentionSurnameInitialCoauthor -> s"$k|$c")
      ),
      Option.when(n.tokens.size == 1)(ErBlockFamily.MentionMononym -> n.full).toVector,
      Option.when(n.tokens.size >= 2)(
        ErBlockFamily.MentionSortedNameTokens -> n.tokens.sorted.mkString(" ")
      ).toVector,
      MentionIdNs.flatMap(ns =>
        ids.get(ns).toVector.sorted.map(v => ErBlockFamily.MentionExternalId -> s"${ns.wire}:$v")
      )
    ).flatten.distinct

  /** Block keys of one work. */
  def work(w: WorkRecord, rules: IdRules): Vector[(ErBlockFamily, String)] =
    val t = ErNormalize.title(w.title)
    val ids = ExactIdentifiers.ofWork(w, rules)
    Vector(
      Option.when(t.nonEmpty)(ErBlockFamily.WorkTitle -> t).toVector,
      (for y <- w.year if t.nonEmpty yield ErBlockFamily.WorkTitleYear -> s"$t|$y").toVector,
      WorkIdNs.flatMap(ns =>
        ids.get(ns).toVector.sorted.map(v => ErBlockFamily.WorkExternalId -> s"${ns.wire}:$v")
      )
    ).flatten.distinct

  /** Pairs (canonical order not applied) that share at least one key of the given families. */
  def sharedKeyPairs[A](
      items: Vector[(String, Vector[(ErBlockFamily, String)])]
  ): Map[(String, String), Vector[ErBlockFamily]] =
    val byKey = items.flatMap((id, ks) => ks.map(k => k -> id)).groupMap(_._1)(_._2)
    byKey.toVector.flatMap { case ((fam, _), ids) =>
      val ds = ids.distinct.sorted
      for
        i <- ds.indices
        j <- (i + 1) until ds.size
      yield (ds(i), ds(j)) -> fam
    }.groupMap(_._1)(_._2).view.mapValues(_.distinct.sortBy(_.wire)).toMap
