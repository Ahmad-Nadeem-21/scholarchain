package scholarchain.tests.adversarial

import java.nio.file.Path

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.json.WireCodec
import scholarchain.core.model.{MatchCandidate, SourceType, WorkRecord}
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.blocking.{Block, BlockingJob}
import scholarchain.hadoop.common.{JobResult, SettingKeys}
import scholarchain.hadoop.matching.MatchCandidateJob
import scholarchain.tests.support.{LocalMr, MrFixture}

/** Phase 4 repair-05, hadoop #1: the per-mention coauthor context in blocking is bounded by
  * `pairs.max-team-size`. With max-team-size = 4: a team of exactly 4 keeps the context, a team of
  * 5 (max + 1) and larger teams omit it (`coauthorNames: null`), the feature
  * `coauthor.shared_names` is then absent, and COAUTHOR_CONTEXT_OMITTED_WORKS / _MENTIONS count it.
  * Several giant teams sit in one input split. Work members keep their full author list.
  */
class CoauthorContextBoundAdversarialSpec extends AnyFunSuite:
  LocalMr.init()

  private val MaxTeam = 4

  private def work(id: String, title: String, names: Seq[String]): WorkRecord =
    MrFixture.work(
      SourceType.Dblp,
      s"dblp:adv/$id",
      s"adv/$id",
      title,
      Some(2020),
      names.map(n => n -> Some(n))
    )

  private def giant(id: String, n: Int) =
    work(id, "Giant", "Alda Quorvane" +: (2 to n).map(i => s"Member$i Of$id"))

  private val works = Vector(
    work("S2", "Small", Seq("Alda Quorvane", "Pell Ruskin")),
    work("S4", "Small Max", Seq("Alda Quorvane", "Pell Ruskin", "Kim One", "Kim Two")),
    giant("G05", 5),
    giant("G06", 6),
    giant("G40", 40),
    giant("G41", 41)
  )

  private def run(tag: String, families: String, ws: Vector[WorkRecord] = works)
      : (Path, JobResult, JobResult) =
    val root = MrFixture.tempDir(tag)
    val dir = MrFixture.writeCurated(root.resolve("curated"), SourceType.Dblp, ws)
    val c = MrFixture.conf(
      root,
      tag,
      MrFixture.settings(reducers = 2, maxTeam = MaxTeam, maxBlock = 10) +
        (SettingKeys.BlockingFamilies -> families)
    )
    c.set(SettingKeys.input("curated-works"), dir.toUri.toString)
    val b = BlockingJob.run(c)
    c.set(
      SettingKeys.input(MatchCandidateJob.InputKind),
      MrFixture.jobDir(root, tag, "blocking").resolve("blocks").toUri.toString
    )
    val m = MatchCandidateJob.run(c)
    (root, b, m)

  private lazy val main = run("ctx-bound", "mention-normalized-name,work-normalized-title")
  private def blocking = MrFixture.jobDir(main._1, "ctx-bound", "blocking")
  private def matching = MrFixture.jobDir(main._1, "ctx-bound", "match-candidates")

  private def nameBlock(key: String): (String, Block) =
    val line = MrFixture.lines(blocking, "blocks/family=mention-normalized-name")
      .find(l => upickle.default.read[Block](l).key == key)
      .getOrElse(fail(s"no block $key"))
    (line, upickle.default.read[Block](line))

  test("counters: four giant teams in one split (5, 6, 40, 41 authors above max 4) are counted") {
    val c = main._2.counters
    assert(c.get("COAUTHOR_CONTEXT_OMITTED_WORKS").contains(4L))
    assert(c.get("COAUTHOR_CONTEXT_OMITTED_MENTIONS").contains((5 + 6 + 40 + 41).toLong))
  }

  test("a team of exactly max-team-size keeps its context; max + 1 and larger omit it (null)") {
    val (line, b) = nameBlock("alda quorvane")
    val byWork = b.members.map(m => m.ref.workId -> m.context.coauthorNames).toMap
    assert(byWork("dblp:adv/S2").contains(Vector("pell ruskin")))
    assert(byWork("dblp:adv/S4").contains(Vector("kim one", "kim two", "pell ruskin")))
    Seq("G05", "G06", "G40", "G41").foreach(g => assert(byWork(s"dblp:adv/$g").isEmpty, g))
    // The wire form of an omitted context is an explicit null (hadoop-block-v3).
    val members = ujson.read(line)("members").arr
    val nulls = members.count(_("context")("coauthorNames").isNull)
    assert(nulls == 4)
  }

  test("an omitted-context member has the same size whatever the team size (bounded line size)") {
    val (_, b) = nameBlock("alda quorvane")
    def size(w: String) =
      upickle.default.write(b.members.find(_.ref.workId == s"dblp:adv/$w").get).length
    // G05 and G40 differ only in team size (IDs and titles have equal length).
    assert(size("G05") == size("G40"))
    assert(size("G40") == size("G41"))
  }

  test("work members of giant teams keep their full, linear author list") {
    val wb = MrFixture.lines(blocking, "blocks/family=work-normalized-title")
      .map(upickle.default.read[Block](_)).find(_.key == "giant").get
    val sizes = wb.members.map(m => m.ref.workId -> m.context.coauthorNames.map(_.size)).toMap
    assert(sizes == Map(
      "dblp:adv/G05" -> Some(5),
      "dblp:adv/G06" -> Some(6),
      "dblp:adv/G40" -> Some(40),
      "dblp:adv/G41" -> Some(41)
    ))
  }

  test("coauthor.shared_names is present only when both sides carry context") {
    val cands = MrFixture.lines(matching, "match-candidates")
      .map(l => WireCodec.decode[MatchCandidate](l).fold(e => fail(e.toString), identity))
      .filter(c =>
        c.blockingFamily == "mention-normalized-name" && c.blockingKey == "alda quorvane"
      )
    assert(cands.size == 6 * 5 / 2)
    val (_, b) = nameBlock("alda quorvane")
    val small = b.members.filter(_.context.coauthorNames.isDefined).map(_.ref.id).toSet
    cands.foreach { c =>
      val both = small.contains(c.leftId) && small.contains(c.rightId)
      if both then assert(c.features.get("coauthor.shared_names").contains(1.0), c)
      else assert(!c.features.contains("coauthor.shared_names"), c)
      // The other mention features stay, whatever the context.
      assert(c.features.get("name.normalized.equal").contains(1.0), c)
    }
    assert(cands.count(c => small.contains(c.leftId) && small.contains(c.rightId)) == 1)
  }

  test("no mention family configured: no context is omitted, so the counters stay zero") {
    val (_, b, _) = run("ctx-bound-works", "work-normalized-title")
    assert(b.counters.getOrElse("COAUTHOR_CONTEXT_OMITTED_WORKS", 0L) == 0L)
    assert(b.counters.getOrElse("COAUTHOR_CONTEXT_OMITTED_MENTIONS", 0L) == 0L)
  }

  test("only teams at or below the bound: nothing omitted and every mention member has context") {
    val (root, b, _) = run("ctx-bound-small", "mention-normalized-name", works.take(2))
    assert(b.counters.getOrElse("COAUTHOR_CONTEXT_OMITTED_WORKS", 0L) == 0L)
    val bs = MrFixture.lines(MrFixture.jobDir(root, "ctx-bound-small", "blocking"), "blocks")
      .map(upickle.default.read[Block](_))
    assert(bs.nonEmpty)
    assert(bs.flatMap(_.members).forall(_.context.coauthorNames.isDefined))
  }
