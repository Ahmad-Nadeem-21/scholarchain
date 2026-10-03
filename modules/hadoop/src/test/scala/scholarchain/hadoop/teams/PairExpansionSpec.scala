package scholarchain.hadoop.teams

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{CanonicalOrder, MentionId}
import scholarchain.core.model.{RecordKind, SourceType}
import scholarchain.core.validation.Validation
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.common.MentionInput
import scholarchain.hadoop.testkit.Works

class PairExpansionSpec extends AnyFunSuite:
  private def positions(key: String, year: Option[Int], names: String*) =
    val w = Works.work(key, year, names*)
    val ps = PairExpansion.expand(w, Works.runId, maxTeamSize = 10).toOption.get
    (w, ps, ps.map(p => (p.positionA min p.positionB, p.positionA max p.positionB)).toSet)

  test("n(n-1)/2 for n = 0..6 and large n without overflow") {
    assert((0 to 6).map(PairExpansion.pairCount) == Seq(0L, 0L, 1L, 3L, 6L, 10L, 15L))
    assert(PairExpansion.pairCount(100000) == 4999950000L)
  }

  test("a single-author paper yields no pair") {
    val (_, ps, _) = positions("one", Some(2020), "A")
    assert(ps.isEmpty)
  }

  test("a paper with no author yields no pair and no team") {
    val (w, ps, _) = positions("none", Some(2020))
    assert(ps.isEmpty)
    assert(PairExpansion.team(w, Works.runId).isEmpty)
  }

  test("two authors: exactly the pair (1,2)") {
    val (w, ps, pos) = positions("two", Some(2021), "A", "B")
    assert(pos == Set((1, 2)))
    assert(ps.size == 1)
    assert(Set(ps.head.mentionA, ps.head.mentionB) == w.authors.map(_.mentionId).toSet)
  }

  test("three authors: exactly (1,2), (1,3), (2,3)") {
    val (_, ps, pos) = positions("three", Some(2022), "A", "B", "C")
    assert(ps.size == 3)
    assert(pos == Set((1, 2), (1, 3), (2, 3)))
  }

  test("five authors: all ten position pairs, each once") {
    val (_, ps, pos) = positions("five", Some(2023), "A", "B", "C", "D", "E")
    assert(ps.size == 10)
    assert(pos == (for i <- 1 to 5; j <- i + 1 to 5 yield (i, j)).toSet)
    assert(ps.map(p => (p.mentionA, p.mentionB)).distinct.size == 10)
  }

  test("every pair is canonical, valid, and carries positions that follow its mentions") {
    val (w, ps, _) = positions("prov", Some(2019), "A", "B", "C", "D")
    ps.foreach { p =>
      assert(Validation.isValid(p))
      assert(CanonicalOrder.isCanonical(p.mentionA, p.mentionB))
      assert(p.workId == w.workId && p.year == Some(2019) && p.teamSize == 4)
      assert(MentionId.of(w.workId, p.positionA).toOption.contains(p.mentionA))
      assert(MentionId.of(w.workId, p.positionB).toOption.contains(p.mentionB))
      assert(!p.sameSourceAuthor)
      assert(p.provenance.sourceDataset == SourceType.Dblp)
      assert(p.provenance.sourceRecordId == w.sourceRecordId)
      assert(p.provenance.snapshot == w.provenance.snapshot)
      assert(p.provenance.contentHash == w.provenance.contentHash)
      assert(p.provenance.schemaVersion == RecordKind.CoauthorPairCandidate.current)
      assert(p.provenance.runId == Works.runId)
    }
  }

  test("a missing year stays None on the pairs and the team") {
    val (w, ps, _) = positions("undated", None, "A", "B")
    assert(ps.map(_.year) == Vector(None))
    assert(PairExpansion.team(w, Works.runId).get.year.isEmpty)
  }

  test("a repeated source author is emitted as a pair with sameSourceAuthor = true") {
    val (_, ps, _) =
      positions("rep", Some(2022), "Bexley Tamarind", "Bexley Tamarind", "Alda Quorvane")
    assert(ps.size == 3)
    assert(ps.filter(_.sameSourceAuthor).map(p =>
      (p.positionA min p.positionB, p.positionA max p.positionB)
    ) ==
      Vector((1, 2)))
    assert(ps.forall(p => p.mentionA != p.mentionB && Validation.isValid(p)))
  }

  test("sameSourceAuthor needs a non-empty, exactly equal source author key") {
    def m(n: String, sid: Option[String]) =
      MentionInput(n, n.toLowerCase, sid, None, Vector.empty, Vector.empty)
    val w = Works.build(Works.input(
      "keys",
      Some(2020),
      Vector(m("A", None), m("A", None), m("B", Some("x")), m("B", Some("X")))
    ))
    val ps = PairExpansion.expand(w, Works.runId, 10).toOption.get
    // No key on 1 and 2; keys differ in case on 3 and 4.
    assert(ps.forall(!_.sameSourceAuthor))
  }

  test("the mention team lists every mention in position order and validates") {
    val w = Works.work("team", Some(2020), "A", "B", "A")
    val t = PairExpansion.team(w, Works.runId).get
    assert(Validation.isValid(t))
    assert(t.mentionIds == w.authors.map(_.mentionId) && t.teamSize == 3)
    assert(t.provenance.schemaVersion == RecordKind.PublicationMentionTeam.current)
    assert(t.provenance.sourceRecordId == w.sourceRecordId && t.provenance.runId == Works.runId)
  }

  test("a team above the maximum is reported with its pair count, not expanded; it keeps a team") {
    val w = Works.work("big", Some(2020), (1 to 7).map(i => s"Author $i")*)
    val o = PairExpansion.expand(w, Works.runId, maxTeamSize = 6).left.toOption.get
    assert(o.teamSize == 7 && o.maxTeamSize == 6 && o.pairsNotExpanded == 21L)
    assert(o.mentionIds == w.authors.map(_.mentionId))
    assert(PairExpansion.team(w, Works.runId).get.teamSize == 7)
    assert(PairExpansion.expand(w, Works.runId, maxTeamSize = 7).toOption.get.size == 21)
  }
