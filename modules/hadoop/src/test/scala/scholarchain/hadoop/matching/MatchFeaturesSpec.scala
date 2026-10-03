package scholarchain.hadoop.matching

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{CanonicalOrder, MatchCandidateId}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{MatchCandidate, MatchCandidateType, SourceType}
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.blocking.{BlockingFamily, BlockingKeys, BlockMember}
import scholarchain.hadoop.common.{MentionInput, TextNorm, WorkInput}
import scholarchain.hadoop.testkit.Works

class MatchFeaturesSpec extends AnyFunSuite:
  private def mention(n: String, sid: Option[String] = None, orcid: Option[String] = None) =
    MentionInput(n, TextNorm.normalize(n), sid, orcid, Vector.empty, Vector.empty)

  private def work(key: String, f: WorkInput => WorkInput, ms: MentionInput*) =
    Works.build(f(Works.input(key, Some(2020), ms.toVector)))

  private def json(m: BlockMember) = (m, upickle.default.write(m.context))

  test("initials compatibility is token-wise equality or a single-letter initial") {
    assert(MatchFeatures.initialsCompatible("alda quorvane", "a quorvane"))
    assert(MatchFeatures.initialsCompatible("b tamarind", "bexley tamarind"))
    assert(MatchFeatures.initialsCompatible("zoe angstrom voel", "z angstrom voel"))
    assert(!MatchFeatures.initialsCompatible("pell ruskin", "p r ruskin"))
    assert(!MatchFeatures.initialsCompatible("pell ruskin", "q ruskin"))
    assert(!MatchFeatures.initialsCompatible("pe ruskin", "pell ruskin"))
    assert(!MatchFeatures.initialsCompatible("", ""))
  }

  test("surname-initial blocking key: last token and first letter; one token gives none") {
    assert(BlockingKeys.surnameInitial("bexley tamarind").contains("tamarind|b"))
    assert(BlockingKeys.surnameInitial("b tamarind").contains("tamarind|b"))
    assert(BlockingKeys.surnameInitial("zoe angstrom voel").contains("voel|z"))
    assert(BlockingKeys.surnameInitial("plato").isEmpty)
  }

  test("blocking keys per family, including DOI and ORCID exact keys") {
    val w = work(
      "k",
      _.copy(doi = Some("10.1234/x")),
      mention("Alda Quorvane", orcid = Some("0000-0000-0000-001X")),
      mention("Plato")
    )
    val keys = BlockingKeys.of(w, BlockingFamily.values.toVector).map((f, k, m) =>
      (f.wire, k, m.ref.position)
    )
    assert(keys.toSet == Set(
      ("mention-normalized-name", "alda quorvane", Some(1)),
      ("mention-normalized-name", "plato", Some(2)),
      ("mention-surname-initial", "quorvane|a", Some(1)),
      ("mention-orcid", "0000-0000-0000-001X", Some(1)),
      ("work-normalized-title", "title k", None),
      ("work-normalized-title-year", "title k|2020", None),
      ("work-doi", "10.1234/x", None)
    ))
  }

  test("work-work features: identifiers, title, year delta, venue, shared coauthor names") {
    val a = work(
      "a",
      _.copy(doi = Some("10.1234/x"), venueId = Some("dblp-venue:j/x"), venueName = Some("J")),
      mention("Alda Quorvane"),
      mention("Bexley Tamarind")
    )
    val b =
      Works.build(Works.input("b", Some(2023), Vector(mention("Alda Quorvane"), mention("C D")))
        .copy(
          workId = "s2:123",
          doi = Some("10.1234/x"),
          title = "Title a",
          externalIds = Map("dblp" -> "fixture/a")
        ))
    val f = MatchFeatures.features(
      MatchCandidateType.WorkWork,
      BlockingKeys.workMember(a),
      BlockingKeys.workMember(b)
    )
    assert(f == Map(
      "doi.equal" -> 1.0,
      "dblp_key.equal" -> 1.0,
      "title.normalized.equal" -> 1.0,
      "year.delta" -> 3.0,
      "coauthor.shared_names" -> 1.0
    ))
    // arxiv and venue are absent on one side: not comparable, so not present.
    assert(!f.contains("arxiv.equal") && !f.contains("venue.id.equal"))
  }

  test("mention-mention features on a repeated author of one paper") {
    val w = work(
      "rep",
      identity,
      mention("Bexley Tamarind", Some("Bexley Tamarind")),
      mention("Bexley Tamarind", Some("Bexley Tamarind")),
      mention("Alda Quorvane", Some("Alda Quorvane"))
    )
    val f = MatchFeatures.features(
      MatchCandidateType.MentionMention,
      BlockingKeys.mentionMember(w, w.authors(0)),
      BlockingKeys.mentionMember(w, w.authors(1))
    )
    assert(f == Map(
      "name.normalized.equal" -> 1.0,
      "initials.compatible" -> 1.0,
      "source_author_id.equal" -> 1.0,
      "work.same" -> 1.0,
      "title.normalized.equal" -> 1.0,
      "year.delta" -> 0.0,
      // Coauthors of position 1: {bexley tamarind, alda quorvane}; of position 2: the same.
      "coauthor.shared_names" -> 2.0
    ))
  }

  test("source author IDs from different sources are not compared") {
    val a = work("a", identity, mention("B Tamarind", Some("x")))
    val b = Works.build(Works.input("b", None, Vector(mention("Bexley Tamarind", Some("x"))))
      .copy(workId = "s2:9"))
    val mb = BlockingKeys.mentionMember(b, b.authors.head)
    val other = mb.copy(ref = mb.ref.copy(source = SourceType.SemanticScholar))
    val f = MatchFeatures.features(
      MatchCandidateType.MentionMention,
      BlockingKeys.mentionMember(a, a.authors.head),
      other
    )
    assert(!f.contains("source_author_id.equal") && !f.contains("year.delta"))
    assert(f("initials.compatible") == 1.0 && f("name.normalized.equal") == 0.0)
    assert(f("work.same") == 0.0)
  }

  test("a candidate is canonical, valid, carries no score, and its JSON is byte-deterministic") {
    val w = work(
      "c",
      identity,
      mention("Alda Quorvane", Some("Alda Quorvane"), Some("0000-0000-0000-001X")),
      mention("Alda Quorvane", Some("Alda Quorvane"), Some("0000-0000-0000-001X"))
    )
    val m1 = json(BlockingKeys.mentionMember(w, w.authors(0)))
    val m2 = json(BlockingKeys.mentionMember(w, w.authors(1)))
    val c1 = MatchFeatures.candidate(
      MatchCandidateType.MentionMention,
      "mention-normalized-name",
      "alda quorvane",
      Works.runId,
      m1,
      m2
    ).toOption.get
    val c2 = MatchFeatures.candidate(
      MatchCandidateType.MentionMention,
      "mention-normalized-name",
      "alda quorvane",
      Works.runId,
      m2,
      m1
    ).toOption.get
    assert(c1 == c2)
    assert(CanonicalOrder.isCanonical(c1.leftId, c1.rightId))
    assert(MatchCandidateId.of(
      c1.candidateType,
      c1.leftId,
      c1.rightId,
      c1.blockingFamily,
      c1.blockingKey,
      MatchFeatures.Version
    ) == Right(c1.candidateId))
    assert(c1.features.size > 4) // more than 4 entries: uPickle would use hash order for a HashMap
    val encoded = WireCodec.encode(c1)
    assert(encoded == WireCodec.encode(c2))
    val featureNames = ujson.read(encoded)("features").obj.keys.toVector
    assert(featureNames == featureNames.sorted)
    assert(WireCodec.decode[MatchCandidate](encoded) == Right(c1))
    assert(c1.provenance.sourceDataset == SourceType.Scholarchain)
    assert(c1.provenance.sourceRecordId == c1.leftId)
    assert(c1.provenance.snapshot == w.provenance.snapshot && c1.provenance.contentHash.isDefined)
    assert(!encoded.contains("score") && !encoded.contains("decision"))
  }

  test("a self-pair is refused") {
    val w = work("s", identity, mention("A B"))
    val m = json(BlockingKeys.mentionMember(w, w.authors.head))
    assert(MatchFeatures.candidate(
      MatchCandidateType.MentionMention,
      "mention-normalized-name",
      "a b",
      Works.runId,
      m,
      m
    ).isLeft)
  }
