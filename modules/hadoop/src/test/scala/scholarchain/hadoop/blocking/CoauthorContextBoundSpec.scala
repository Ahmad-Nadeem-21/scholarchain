package scholarchain.hadoop.blocking

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.json.WireCodec
import scholarchain.core.model.MatchCandidate
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.common.*
import scholarchain.hadoop.matching.MatchCandidateJob
import scholarchain.hadoop.testkit.{LocalHadoop, PipelineFixture, Works}

/** Phase 4 repair-05, finding #1: the per-mention coauthor context of blocking is bounded by
  * `pairs.max-team-size`. Above it the context is omitted (feature `coauthor.shared_names` absent)
  * and counted, so a big team's map output is linear in its size, not quadratic.
  */
class CoauthorContextBoundSpec extends AnyFunSuite:
  LocalHadoop.init()

  private val families = BlockingFamily.values.toVector
  private def names(n: Int, tag: String) = (1 to n).map(i => s"Author$i $tag Surname$i")

  test("a 5000-author work: mention members carry no coauthor context and stay linear in size") {
    val n = 5000
    val w = Works.work("huge", Some(2020), names(n, "Huge")*)
    val keys = BlockingKeys.of(w, families, 50)
    val mentions = keys.filter(_._3.ref.memberType == "mention")
    assert(mentions.nonEmpty && mentions.forall(_._3.context.coauthorNames.isEmpty))
    // The work member keeps its (linear) author list.
    assert(keys.filter(_._3.ref.memberType == "work")
      .forall(_._3.context.coauthorNames.exists(_.size == n)))
    // Map output bytes of all emitted members: linear. Uncapped it would hold n * (n - 1) names
    // per mention family (about 25 million names here).
    val bytes = keys.map((_, _, m) => upickle.default.write(m).length.toLong).sum
    assert(bytes < 15L * 1000 * 1000, s"blocking output for one work is $bytes bytes")
    assert(!BlockingKeys.carriesCoauthorContext(w, 50))
  }

  test("at or below the bound, every mention member carries its complete coauthor context") {
    val w = Works.work("small", Some(2020), "A B", "C D", "E F")
    assert(BlockingKeys.carriesCoauthorContext(w, 3))
    val ms = BlockingKeys.of(w, Vector(BlockingFamily.MentionNormalizedName), 3)
    assert(ms.map(_._3.context.coauthorNames) == Vector(
      Some(Vector("c d", "e f")),
      Some(Vector("a b", "e f")),
      Some(Vector("a b", "c d"))
    ))
    // One author above the bound: context omitted for all of them.
    assert(BlockingKeys.of(w, Vector(BlockingFamily.MentionNormalizedName), 2)
      .forall(_._3.context.coauthorNames.isEmpty))
  }

  test("blocking MR on a 1000-author work bounds and counts the omitted context") {
    val root = PipelineFixture.tempDir("coauthor-bound")
    val big = Works.work("big", Some(2020), names(1000, "Big")*)
    // Shares two names with the big team, so they form 2-member mention blocks.
    val small =
      Works.work("small", Some(2021), "Author1 Big Surname1", "Author2 Big Surname2", "Q R")
    val in = root.resolve(s"works/dataset=dblp/snapshot=${PipelineFixture.Snapshot}")
    Files.createDirectories(in)
    Files.writeString(
      in.resolve("part-r-00000"),
      Vector(big, small).map(WireCodec.encode(_)).mkString("", "\n", "\n"),
      UTF_8
    )
    val conf = LocalHadoop.conf()
    PipelineFixture.settings(maxTeam = 50, maxBlock = 50).foreach((k, v) => conf.set(k, v))
    conf.set(SettingKeys.RunIdKey, Works.runId)
    conf.set(SettingKeys.OutputRoot, root.resolve("out").toUri.toString)
    conf.set(SettingKeys.input("curated-works"), root.resolve("works").toUri.toString)
    val r = BlockingJob.run(conf)
    assert(r.counters("COAUTHOR_CONTEXT_OMITTED_WORKS") == 1)
    assert(r.counters("COAUTHOR_CONTEXT_OMITTED_MENTIONS") == 1000)
    val out = root.resolve("out").resolve(JobSupport.runSegment(Works.runId))
    val blockLines = PipelineFixture.lines(out.resolve(JobNames.Blocking), "blocks")
    // Every written block line is small: no member repeats the 999 other names.
    assert(blockLines.forall(_.length < 4000), blockLines.map(_.length).max)
    val blocks = blockLines.map(upickle.default.read[Block](_))
    val shared = blocks.filter(b =>
      b.family == "mention-normalized-name" && b.key == "author1 big surname1"
    )
    assert(shared.size == 1)
    val byWork = shared.head.members.map(m => m.ref.workId -> m.context.coauthorNames).toMap
    assert(byWork(big.workId).isEmpty)
    assert(byWork(small.workId).contains(Vector("author2 big surname2", "q r")))
    // Features: coauthor.shared_names is absent ("not comparable") for these candidates.
    conf.set(
      SettingKeys.input(MatchCandidateJob.InputKind),
      out.resolve(JobNames.Blocking).resolve("blocks").toUri.toString
    )
    MatchCandidateJob.run(conf)
    val mc = PipelineFixture.lines(out.resolve(JobNames.MatchCandidates), "match-candidates")
      .map(l => WireCodec.decode[MatchCandidate](l).fold(es => fail(es.mkString("; ")), identity))
    val mentionMc = mc.filter(c => c.leftId.startsWith("mnt:"))
    assert(mentionMc.nonEmpty)
    assert(mentionMc.forall(!_.features.contains("coauthor.shared_names")))
    assert(mentionMc.forall(_.features.contains("name.normalized.equal")))
  }
