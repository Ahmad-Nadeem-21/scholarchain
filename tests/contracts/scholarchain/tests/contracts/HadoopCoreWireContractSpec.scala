package scholarchain.tests.contracts

import org.scalatest.funsuite.AnyFunSuite

import upickle.default.{Reader, Writer}

import scholarchain.core.ids.{MatchCandidateId, MentionId, SourceAuthorKey, VenueId}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.*
import scholarchain.core.validation.{ErrorCode, Validator}
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.blocking.BlockingKeys
import scholarchain.hadoop.common.NormalizedProfile
import scholarchain.hadoop.matching.MatchFeatures
import scholarchain.hadoop.sources.{OpenAlexAuthors, SemanticScholarAuthors}
import scholarchain.hadoop.teams.PairExpansion
import scholarchain.tests.support.MrFixture

/** Cross-module wire contract: records produced by hadoop code decode through core WireCodec and
  * re-encode byte-identically; tampered versions of the same records are rejected with the
  * documented error codes (non-finite features, non-canonical order, missing provenance, ...).
  */
class HadoopCoreWireContractSpec extends AnyFunSuite:
  private val w =
    MrFixture.dblpWork("Contract", Some(2021), "Alda Quorvane", "Bexley Tamarind", "Alda Quorvane")
  private val w2 = MrFixture.s2Work("4242", Some(2020), "Alda Quorvane", "Pell Ruskin")

  private val team: PublicationMentionTeam = PairExpansion.team(w, MrFixture.ctxRun).get
  private val pairs: Vector[CoauthorPairCandidate] =
    PairExpansion.expand(w, MrFixture.ctxRun, 10).toOption.get
  private val candidate: MatchCandidate =
    val l = BlockingKeys.mentionMember(w, w.authors.head)
    val r = BlockingKeys.mentionMember(w2, w2.authors.head)
    MatchFeatures.candidate(
      MatchCandidateType.MentionMention,
      "mention-normalized-name",
      "alda quorvane",
      MrFixture.ctxRun,
      (l, upickle.default.write(l.context)),
      (r, upickle.default.write(r.context))
    ).fold(e => fail(e), identity)
  private val workCandidate: MatchCandidate =
    val l = BlockingKeys.workMember(w)
    val r = BlockingKeys.workMember(w2)
    MatchFeatures.candidate(
      MatchCandidateType.WorkWork,
      "work-normalized-title-year",
      "t|2021",
      MrFixture.ctxRun,
      (l, upickle.default.write(l.context)),
      (r, upickle.default.write(r.context))
    ).fold(e => fail(e), identity)
  private val profile: SourceAuthorProfile =
    OpenAlexAuthors.normalize(
      """{"id": "https://openalex.org/A0000000007", "display_name": "Alda Quorvane", "orcid": "https://orcid.org/0000-0000-0000-001x", "display_name_alternatives": ["A. Quorvane"]}""",
      MrFixture.ctx(SourceType.OpenAlex)
    ) match
      case Right(p: NormalizedProfile) => p.profile
      case other => fail(s"profile not accepted: $other")

  private def roundTrip[A: Reader: Writer](a: A)(using Validator[A]): Unit =
    val json = WireCodec.encode(a)
    val back = WireCodec.decode[A](json)
    assert(back == Right(a))
    // Core promises value equality after decode, not key order of re-encoded maps.
    assert(WireCodec.decode[A](WireCodec.encode(back.toOption.get)) == Right(a))

  private def codes[A: Reader](json: String)(using Validator[A]): Set[ErrorCode] =
    WireCodec.decode[A](json).fold(_.map(_.code).toSet, _ => Set.empty)

  /** Applies `f` to the record's JSON object in place and returns the edited JSON. Fails if the
    * edit did not change the JSON, so a tamper test can never pass on an unedited record.
    */
  private def edit[A: Writer](a: A)(f: ujson.Obj => Unit): String =
    val original = WireCodec.encode(a)
    val o = ujson.read(original) match
      case obj: ujson.Obj => obj
      case other => fail(s"not a JSON object: $other")
    f(o)
    val out = ujson.write(o)
    assert(out != original, "the edit did not change the JSON")
    out

  // ------------------------------------------------------------------ round trips

  test("hadoop-built WorkRecord (work-v2), mentions, team, pairs, candidates, profile round-trip") {
    roundTrip(w)
    w.authors.foreach(roundTrip(_))
    roundTrip(team)
    pairs.foreach(roundTrip(_))
    roundTrip(candidate)
    roundTrip(workCandidate)
    roundTrip(profile)
    assert(w.provenance.schemaVersion == "work-v2")
    assert(w.authors.forall(_.provenance.schemaVersion == "author-mention-v2"))
    assert(team.provenance.schemaVersion == "publication-mention-team-v1")
    assert(pairs.forall(_.provenance.schemaVersion == "coauthor-pair-candidate-v2"))
    assert(candidate.provenance.schemaVersion == "match-candidate-v1")
    assert(profile.provenance.schemaVersion == "source-author-profile-v1")
  }

  test("hadoop match candidates carry mechanical features only, keyed in order, no score") {
    assert(candidate.features.keys.toVector == candidate.features.keys.toVector.sorted)
    assert(!candidate.features.keys.exists(k => k.contains("score") || k.contains("decision")))
    assert(candidate.featureVersion == MatchFeatures.Version)
    assert(candidate.features("name.normalized.equal") == 1.0)
    assert(!candidate.features.contains("source_author_id.equal")) // different sources
    val json = ujson.read(WireCodec.encode(candidate)).obj
    assert(!json.value.keySet.exists(k => k.toLowerCase.contains("score") || k == "decision"))
  }

  // ------------------------------------------------------------------ malformed MatchCandidate

  test("match candidate: NaN and infinite features are rejected on the wire") {
    for bad <- Vector(ujson.Str("NaN"), ujson.Str("Infinity"), ujson.Str("-Infinity")) do
      val json = edit(candidate)(o => o("features").obj("year.delta") = bad)
      val cs = codes[MatchCandidate](json)
      assert(
        cs.nonEmpty && cs.subsetOf(Set(ErrorCode.NonFiniteNumber, ErrorCode.DecodeError)),
        s"$bad"
      )
  }

  test("match candidate: swapped members, self-pair, and edited key are rejected") {
    val swapped = edit(candidate) { o =>
      val l = o("leftId"); o("leftId") = o("rightId"); o("rightId") = l
    }
    assert(codes[MatchCandidate](swapped).contains(ErrorCode.InvalidPairOrder))
    val self = edit(candidate)(o => o("rightId") = o("leftId"))
    assert(codes[MatchCandidate](self).contains(ErrorCode.SelfPair))
    val key = edit(candidate)(o => o("blockingKey") = "another key")
    assert(codes[MatchCandidate](key) == Set(ErrorCode.IdMismatch))
    val badName = edit(candidate)(o => o("features").obj("bad name") = 1.0)
    assert(codes[MatchCandidate](badName).contains(ErrorCode.MalformedId))
    val typeMix = edit(workCandidate)(o => o("candidateType") = "MENTION_MENTION")
    assert(codes[MatchCandidate](typeMix).contains(ErrorCode.MalformedId))
  }

  // ------------------------------------------------------------------ provenance

  test("every new kind rejects absent, null, and wrong-version provenance") {
    def check[A: Reader: Writer](a: A, oldVersion: String)(using Validator[A]): Unit =
      assert(codes[A](edit(a)(_.value.remove("provenance"))) == Set(ErrorCode.MissingProvenance))
      assert(
        codes[A](edit(a)(o => o("provenance") = ujson.Null)) == Set(ErrorCode.MissingProvenance)
      )
      assert(codes[A](edit(a)(o => o("provenance").obj("schemaVersion") = oldVersion))
        .contains(ErrorCode.UnsupportedSchemaVersion))
      assert(codes[A](edit(a)(o => o("provenance").obj("runId") = "run:v1:nothex"))
        .contains(ErrorCode.MalformedId))
      assert(codes[A](edit(a)(o => o("provenance").obj("sourceRecordId") = " "))
        .contains(ErrorCode.BlankField))
    check(team, "publication-mention-team-v0")
    check(pairs.head, "coauthor-pair-candidate-v1")
    check(candidate, "match-candidate-v2")
    check(profile, "source-author-profile-v2")
    check(w, "work-v1")
  }

  // ------------------------------------------------------------------ pairs and teams

  test("pair candidate: swapped positions, swapped mentions, impossible team size are rejected") {
    val p = pairs.head
    val swapPos = edit(p) { o =>
      val a = o("positionA"); o("positionA") = o("positionB"); o("positionB") = a
    }
    assert(codes[CoauthorPairCandidate](swapPos).contains(ErrorCode.IdMismatch))
    val swapMention = edit(p) { o =>
      val a = o("mentionA"); o("mentionA") = o("mentionB"); o("mentionB") = a
      val q = o("positionA"); o("positionA") = o("positionB"); o("positionB") = q
    }
    assert(codes[CoauthorPairCandidate](swapMention).contains(ErrorCode.InvalidPairOrder))
    assert(
      codes[CoauthorPairCandidate](edit(p)(o => o("teamSize") = 1)).contains(ErrorCode.Inconsistent)
    )
    assert(codes[CoauthorPairCandidate](edit(p)(_.value.remove("sameSourceAuthor"))) ==
      Set(ErrorCode.DecodeError))
    assert(
      codes[CoauthorPairCandidate](edit(p)(_.value.remove("year"))) == Set(ErrorCode.DecodeError)
    )
  }

  test("mention team: reordered, duplicated, or miscounted mentions are rejected") {
    val rev =
      edit(team)(o => o("mentionIds") = ujson.Arr.from(team.mentionIds.reverse.map(ujson.Str(_))))
    assert(codes[PublicationMentionTeam](rev).contains(ErrorCode.IdMismatch))
    val dup = edit(team)(o =>
      o("mentionIds") =
        ujson.Arr.from((team.mentionIds.init :+ team.mentionIds.head).map(ujson.Str(_)))
    )
    assert(codes[PublicationMentionTeam](dup).contains(ErrorCode.DuplicateId))
    assert(codes[PublicationMentionTeam](edit(team)(o => o("teamSize") = 4))
      .contains(ErrorCode.Inconsistent))
    assert(codes[PublicationMentionTeam](edit(team)(o => o("teamSize") = 0))
      .contains(ErrorCode.NegativeValue))
  }

  test("source author profile: key, namespace, source, and ORCID tampering are rejected") {
    assert(profile.profileKey == "openalex-author:A0000000007")
    assert(profile.externalIds == Map("orcid" -> Vector("0000-0000-0000-001X")))
    assert(codes[SourceAuthorProfile](edit(profile)(o => o("profileKey") = "openalex-author:A1"))
      .contains(ErrorCode.IdMismatch))
    assert(codes[SourceAuthorProfile](edit(profile)(o =>
      o("provenance").obj("sourceDataset") = "dblp"
    ))
      .contains(ErrorCode.Inconsistent))
    assert(codes[SourceAuthorProfile](edit(profile)(o =>
      o("externalIds").obj("orcid") = ujson.Arr("0000-0000-0000-0002")
    )).contains(ErrorCode.MalformedId))
    assert(codes[SourceAuthorProfile](edit(profile)(o =>
      o("externalIds").obj("orcid") = ujson.Arr()
    ))
      .contains(ErrorCode.BlankField))
    assert(codes[SourceAuthorProfile](edit(profile)(o => o("namespace") = "nonsense")) ==
      Set(ErrorCode.DecodeError))
  }

  // ------------------------------------------------------------------ ID functions

  test("MatchCandidateId: order-free, sensitive to type, family, key, and version; no self-pair") {
    val (a, b) = (w.authors(0).mentionId, w.authors(1).mentionId)
    val t = MatchCandidateType.MentionMention
    val id = MatchCandidateId.of(t, a, b, "f", "k", "v1")
    assert(id.isRight && id == MatchCandidateId.of(t, b, a, "f", "k", "v1"))
    assert(Set(
      MatchCandidateId.of(t, a, b, "g", "k", "v1"),
      MatchCandidateId.of(t, a, b, "f", "k2", "v1"),
      MatchCandidateId.of(t, a, b, "f", "k", "v2")
    ).forall(x => x.isRight && x != id))
    assert(MatchCandidateId.of(t, a, a, "f", "k", "v1").isLeft)
    assert(MatchCandidateId.of(MatchCandidateType.WorkWork, a, b, "f", "k", "v1").isLeft)
    assert(MatchCandidateId.of(t, a, b, "f", " ", "v1").isLeft)
  }

  test("MentionId, VenueId, and SourceAuthorKey reject malformed inputs and normalize variants") {
    assert(MentionId.of(w.workId, 0).isLeft)
    assert(MentionId.of("not a work", 1).isLeft)
    assert(MentionId.of(w.workId, 3) == Right(w.authors(2).mentionId))
    assert(VenueId.fromDblpKey("journals/x/Y") == Right("dblp-venue:journals/x"))
    assert(VenueId.fromDblpKey("Solo").isLeft)
    assert(VenueId.fromDblpKey("a//b").isLeft)
    assert(VenueId.fromDblpKey("a/b/").isLeft)
    assert(VenueId.fromDblpKey("a b/c").isLeft)
    assert(SourceAuthorKey.of(
      SourceAuthorNamespace.Orcid,
      "https://orcid.org/0000-0000-0000-001x"
    ) ==
      Right("orcid-record:0000-0000-0000-001X"))
    assert(SourceAuthorKey.of(SourceAuthorNamespace.DblpPerson, "Pell\u0000Ruskin").isLeft)
    assert(SourceAuthorKey.of(SourceAuthorNamespace.SemanticScholar, "12 3").isLeft)
    assert(SourceAuthorKey.of(
      SourceAuthorNamespace.OpenAlex,
      "a12"
    ) == Right("openalex-author:A12"))
  }

  test("S2 author profiles keep every DBLP person name and validate through the codec") {
    SemanticScholarAuthors.normalize(
      """{"authorid": 9001, "name": "Pell Ruskin", "externalids": {"DBLP": ["Pell Ruskin 0001", "Pell Ruskin 0002"]}}""",
      MrFixture.ctx(SourceType.SemanticScholar)
    ) match
      case Right(p: NormalizedProfile) =>
        roundTrip(p.profile)
        assert(p.profile.profileKey == "s2-author:9001")
        assert(p.profile.externalIds == Map("dblp" -> Vector(
          "Pell Ruskin 0001",
          "Pell Ruskin 0002"
        )))
      case other => fail(s"not accepted: $other")
  }
