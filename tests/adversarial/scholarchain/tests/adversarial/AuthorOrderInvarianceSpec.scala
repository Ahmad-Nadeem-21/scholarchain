package scholarchain.tests.adversarial

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{CanonicalOrder, MentionId}
import scholarchain.core.model.{CoauthorPairCandidate, WorkRecord}
import scholarchain.hadoop.blocking.{BlockingFamily, BlockingKeys}
import scholarchain.hadoop.teams.PairExpansion
import scholarchain.tests.support.MrFixture

/** Phase 11 batch A, categories 4 and 9: the same author list in a different order, and teams built
  * from common names. Mention IDs derive from the position, so a reordered list has other mention
  * IDs; what must NOT change is the set of coauthor pairs between the people named.
  */
class AuthorOrderInvarianceSpec extends AnyFunSuite:

  private def work(names: Seq[String]): WorkRecord =
    MrFixture.dblpWork("order", Some(2020), names*)

  private def nameOf(w: WorkRecord, mention: String): String =
    w.authors.find(_.mentionId == mention).getOrElse(fail(s"unknown mention $mention")).rawName

  private def pairs(w: WorkRecord, max: Int = 100): Vector[CoauthorPairCandidate] =
    PairExpansion.expand(w, MrFixture.ctxRun, max).fold(o => fail(s"oversize $o"), identity)

  /** Unordered name pairs, as a sorted multiset (a repeated name gives repeated pairs). */
  private def namePairs(
      w: WorkRecord,
      ps: Vector[CoauthorPairCandidate]
  ): Vector[(String, String)] =
    ps.map { p =>
      val a = nameOf(w, p.mentionA)
      val b = nameOf(w, p.mentionB)
      if a <= b then (a, b) else (b, a)
    }.sorted

  private val team = Vector("Ada Lovelace", "Bo Chen", "Cy Dunn", "Di Evans", "Eli Frost")

  private val orders: Vector[Vector[String]] = Vector(
    team,
    team.reverse,
    team.sorted,
    Vector(team(2), team(0), team(4), team(1), team(3)),
    team.drop(2) ++ team.take(2)
  )

  test("five orderings of one author list give the same unordered name pairs") {
    val base = namePairs(work(orders.head), pairs(work(orders.head)))
    assert(base.size == 10 && base.distinct.size == 10)
    orders.tail.foreach { o =>
      val w = work(o)
      assert(namePairs(w, pairs(w)) == base, s"order $o")
    }
  }

  test("in every ordering each pair is canonically oriented and its positions match its mentions") {
    orders.foreach { o =>
      val w = work(o)
      pairs(w).foreach { p =>
        assert(CanonicalOrder.compare(p.mentionA, p.mentionB) < 0, s"order $o")
        assert(MentionId.of(w.workId, p.positionA) == Right(p.mentionA))
        assert(MentionId.of(w.workId, p.positionB) == Right(p.mentionB))
        assert(p.teamSize == 5)
      }
    }
  }

  test("reordering a list does not change the pair count or the set of mention IDs used") {
    val a = work(team)
    val b = work(team.reverse)
    assert(pairs(a).size == pairs(b).size)
    // Mention IDs depend only on (work ID, position), so the same five IDs are used.
    assert(a.authors.map(_.mentionId).toSet == b.authors.map(_.mentionId).toSet)
  }

  test("a repeated common name keeps one pair per slot pair in every ordering") {
    val common = "Wei Wang"
    val base = Vector(common, "Li Na", common, "Jo Kim", common)
    val expected = namePairs(work(base), pairs(work(base)))
    assert(expected.size == 10)
    assert(expected.count(_ == (common, common)) == 3)
    Vector(base.reverse, base.sorted, base.drop(1) ++ base.take(1)).foreach { o =>
      val w = work(o)
      assert(namePairs(w, pairs(w)) == expected, s"order $o")
    }
  }

  test("sameSourceAuthor flags the same name pairs in every ordering") {
    val base = Vector("Wei Wang", "Li Na", "Wei Wang", "Jo Kim", "Wei Wang")
    def flagged(o: Vector[String]) =
      val w = work(o)
      namePairs(w, pairs(w).filter(_.sameSourceAuthor))
    val expected = flagged(base)
    assert(expected == Vector.fill(3)(("Wei Wang", "Wei Wang")))
    Vector(base.reverse, base.sorted).foreach(o => assert(flagged(o) == expected, s"order $o"))
  }

  test("mention blocking keys of a work are the same set whatever the author order") {
    val fams = Vector(BlockingFamily.MentionNormalizedName, BlockingFamily.MentionSurnameInitial)
    def keys(o: Vector[String]) = BlockingKeys.of(work(o), fams).map(x => (x._1, x._2)).toSet
    val base = keys(team)
    assert(base.nonEmpty)
    orders.tail.foreach(o => assert(keys(o) == base, s"order $o"))
  }

  test("a team of max + 1 is oversize in every ordering, at max it expands in every ordering") {
    val names = (1 to 11).map(i => s"Author$i Surname$i").toVector
    Vector(names, names.reverse, names.sorted).foreach { o =>
      val w = work(o)
      PairExpansion.expand(w, MrFixture.ctxRun, 10) match
        case Right(ps) => fail(s"expanded ${ps.size} pairs above the threshold")
        case Left(over) => assert(over.teamSize == 11 && over.pairsNotExpanded == 55L)
      assert(PairExpansion.expand(w, MrFixture.ctxRun, 11).map(_.size) == Right(55))
    }
  }
