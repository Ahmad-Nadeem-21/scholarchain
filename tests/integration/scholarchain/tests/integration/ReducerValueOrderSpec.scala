package scholarchain.tests.integration

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path

import scala.util.Random

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.{Mapper, Reducer}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.json.WireCodec
import scholarchain.core.model.{SourceType, WorkRecord}
import scholarchain.hadoop.blocking.{BlockingMapper, BlockingReducer}
import scholarchain.hadoop.common.{EntityReducer, JobNames, RejectRecord, ReasonCode}
import scholarchain.hadoop.dblp.DblpExtractMapper
import scholarchain.hadoop.ids.{IdentifierKeysMapper, IdentifierKeysReducer}
import scholarchain.hadoop.matching.{MatchCandidateMapper, MatchCandidateReducer}
import scholarchain.hadoop.sources.{OpenAlexAuthorsMapper, OpenAlexWorksMapper}
import scholarchain.hadoop.teams.{TeamPairMapper, TeamPairReducer}
import scholarchain.tests.support.{LocalMr, MrFixture, TaskHarness}
import scholarchain.tests.support.TaskHarness.{MapOutput, ReduceOutput}

/** Phase 4 repair-05, review finding #7. DeterminismSpec reruns whole jobs on LocalJobRunner, which
  * merges the values of a key in a fixed order, so it cannot see a reducer whose output depends on
  * value order. Here every reducer (EntityReducer on the work, profile, and derived-entity paths;
  * the KeyedRecords rule through the team-pairs and match-candidates reducers; BlockingReducer and
  * IdentifierKeysReducer, which keep bounded samples) gets the real mapper output of an adversarial
  * fixture with the values of every key permuted, many times. Output files must be byte-identical
  * and the counters equal for every permutation.
  */
class ReducerValueOrderSpec extends AnyFunSuite:
  LocalMr.init()

  private val Permutations = 30
  private val tag = "reducer-order"
  private lazy val root: Path = MrFixture.tempDir("reducer-order")
  private lazy val conf: Configuration =
    MrFixture.conf(root, tag, MrFixture.settings(maxTeam = 4, maxBlock = 4, maxGroup = 3))

  private var runs = 0
  private def freshOut(): Path =
    runs += 1
    root.resolve(s"r$runs")

  private def mapWith(
      m: => Mapper[LongWritable, Text, Text, Text],
      job: String,
      file: Path,
      records: Vector[(Long, Array[Byte])]
  ): MapOutput =
    val c = TaskHarness.jobConf(conf, job, root.resolve(s"map-$job-${file.getFileName}"))
    TaskHarness.map(m, c, file, records)

  /** The value orders tried: emission order, reversed, sorted, reverse-sorted, and seeded shuffles.
    */
  private def orders(groups: Vector[(String, Vector[String])])
      : Vector[(String, Vector[(String, Vector[String])])] =
    Vector(
      "emitted" -> groups,
      "reversed" -> groups.map((k, vs) => k -> vs.reverse),
      "sorted" -> groups.map((k, vs) => k -> vs.sorted),
      "reverse-sorted" -> groups.map((k, vs) => k -> vs.sorted.reverse)
    ) ++ (1 to Permutations).map(seed =>
      s"shuffle-$seed" -> groups.map((k, vs) =>
        k -> new Random(seed * 7919L + k.hashCode).shuffle(vs)
      )
    )

  /** Runs the reducer once per value order; returns the first output and every order whose output
    * differs from it.
    */
  private def acrossOrders(
      r: => Reducer[Text, Text, NullWritable, Text],
      job: String,
      groups: Vector[(String, Vector[String])]
  ): (ReduceOutput, Vector[String]) =
    val jc = TaskHarness.jobConf(conf, job, root.resolve(s"job-$job"))
    val all = orders(groups).map((name, g) => name -> TaskHarness.reduce(r, jc, g, freshOut()))
    val base = all.head._2
    (base, all.tail.collect { case (n, o) if !base.sameAs(o) => s"$n: ${base.describeDiff(o)}" })

  /** Asserts the fixture really gives the reducer something to order: some key has two or more
    * distinct values.
    */
  private def assertOrderMatters(groups: Vector[(String, Vector[String])]): Unit =
    assert(groups.exists(_._2.distinct.size >= 2), "fixture has no key with two distinct values")

  // ------------------------------------------------------------------ dblp-extract (EntityReducer)

  private def dblpRecord(key: String, title: String, journal: Option[String], extra: String = "") =
    s"""<article key="$key"><author>Alda Quorvane</author><author>Pell Ruskin</author>$extra""" +
      s"""<title>$title</title><year>2020</year>${journal.fold("")(j =>
          s"<journal>$j</journal>"
        )}</article>"""

  private lazy val dblpFile: Path =
    val hot = (1 to 9).map { i =>
      val j = if i <= 6 then "Hot Venue" else if i <= 8 then "Hot Venue Alt" else "Hot Venue Three"
      dblpRecord(s"journals/hv/H$i", s"Hot $i.", Some(j))
    }
    val rest = Vector(
      dblpRecord("journals/dp/D1", "Dup.", None),
      dblpRecord("journals/dp/D1", "Dup.", None),
      dblpRecord("journals/cf/C1", "One.", None),
      dblpRecord("journals/cf/C1", "Two.", None),
      dblpRecord("journals/cf/C3", "A.", None),
      dblpRecord("journals/cf/C3", "B.", None),
      dblpRecord("journals/cf/C3", "A.", None),
      """<article key="journals/nt/N"><author>No Title</author></article>""",
      s"""<article key="journals/oc/O"><author orcid="0000-0000-0000-0002">Bad Orcid</author><title>Orcid.</title></article>"""
    )
    MrFixture.write(
      root.resolve("in/dblp.xml"),
      "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n" + (hot ++ rest).mkString("\n") +
        "\n</dblp>\n"
    )

  private lazy val dblpMap: MapOutput =
    mapWith(
      new DblpExtractMapper,
      JobNames.DblpExtract,
      dblpFile,
      TaskHarness.dblpRecords(dblpFile, MrFixture.elements.split(",").toSet, 65536)
    )

  test(
    "dblp-extract EntityReducer: work, derived-venue, reject, and flag keys are value-order free"
  ) {
    val groups = dblpMap.grouped
    assertOrderMatters(groups)
    val (base, bad) = acrossOrders(new EntityReducer, JobNames.DblpExtract, groups)
    assert(bad.isEmpty, bad.mkString("\n"))
    // The fixture's expected outcome (so the comparison is not vacuous):
    // 9 hot-venue works, D1, and O accepted; C1 (2 versions) and C3 (3 values, 2 versions)
    // rejected.
    assert(base.counters("ACCEPTED_RECORDS") == 11)
    assert(base.counters("DUPLICATE_RECORDS") == 2) // D1 twice, C3 "A." twice
    assert(base.counters("CONFLICT_RECORDS") == 3) // C1, C3, venue journals/hv
    assert(base.counters("DERIVED_ENTITIES_WRITTEN") == 1)
    assert(base.counters("DERIVED_ENTITY_DUPLICATES_MERGED") == 8)
    assert(base.counters("REJECTED_RECORDS") == 5) // 2 + 2 conflicting versions, N (no title)
    assert(base.counters("FLAGGED_RECORDS") == 2) // venue conflict, bad ORCID check character
    val venues = base.lines("venues/")
    assert(venues.size == 1)
    // The kept version is the smallest JSON: `Hot Venue Alt"` sorts before `Hot Venue"` because
    // a space (0x20) sorts before a quote (0x22).
    assert(venues.head.contains("\"name\":\"Hot Venue Alt\""), venues.head)
  }

  // --------------------------------------------------------- source-normalize (EntityReducer)

  private def oaAuthor(id: String, name: String, inst: Option[String]) =
    val insts = inst.fold("[]")(n =>
      s"""[{"id": "https://openalex.org/I0000000501", "display_name": "$n", "ror": null}]"""
    )
    s"""{"id": "https://openalex.org/$id", "orcid": null, "display_name": "$name", "display_name_alternatives": [], "last_known_institutions": $insts}"""

  private def oaWork(id: String, topic: String, inst: Option[String]) =
    val insts = inst.fold("[]")(n =>
      s"""[{"id": "https://openalex.org/I0000000501", "display_name": "$n", "ror": null}]"""
    )
    s"""{"id": "https://openalex.org/$id", "doi": null, "title": "Work $id", "publication_year": 2020, "type": "article", "primary_location": {"source": {"id": "https://openalex.org/S0000000501", "display_name": "Src"}}, "authorships": [{"author": {"id": "https://openalex.org/A0000000101", "display_name": "Alda Quorvane", "orcid": null}, "raw_author_name": "Alda Quorvane", "institutions": $insts}], "topics": [{"id": "https://openalex.org/T0000000501", "display_name": "$topic"}]}"""

  private lazy val sourceMap: MapOutput =
    val authors = MrFixture.write(
      root.resolve("in/oa-authors.jsonl"),
      Vector(
        oaAuthor("A0000000101", "Alda Quorvane", Some("Inst One")),
        oaAuthor("A0000000101", "Alda Quorvane", Some("Inst One")),
        oaAuthor("A0000000102", "Bexley Tamarind", Some("Inst One")),
        oaAuthor("A0000000102", "Bexley Tamarind-Other", None),
        oaAuthor("A0000000103", "Pell Ruskin", Some("Inst One")),
        oaAuthor("A0000000104", "Zoe Angstrom", Some("Inst One Alt"))
      ).mkString("", "\n", "\n")
    )
    val works = MrFixture.write(
      root.resolve("in/oa-works.jsonl"),
      Vector(
        oaWork("W0000000101", "Topic", Some("Inst One")),
        oaWork("W0000000102", "Topic Alt", None),
        oaWork("W0000000103", "Topic", None)
      ).mkString("", "\n", "\n")
    )
    val a = mapWith(
      new OpenAlexAuthorsMapper,
      JobNames.SourceNormalize,
      authors,
      TaskHarness.textLines(authors)
    )
    val w =
      mapWith(
        new OpenAlexWorksMapper,
        JobNames.SourceNormalize,
        works,
        TaskHarness.textLines(works)
      )
    MapOutput(a.pairs ++ w.pairs, Map.empty)

  test(
    "source-normalize EntityReducer: profile, institution, topic, and venue keys are order free"
  ) {
    val groups = sourceMap.grouped
    assertOrderMatters(groups)
    val (base, bad) = acrossOrders(new EntityReducer, JobNames.SourceNormalize, groups)
    assert(bad.isEmpty, bad.mkString("\n"))
    assert(base.counters("ACCEPTED_RECORDS") == 6) // profiles A101, A103, A104; works W101-W103
    assert(base.counters("PROFILES_WRITTEN") == 3)
    assert(base.counters("DUPLICATE_RECORDS") == 1) // A101 twice
    assert(base.counters("CONFLICT_RECORDS") == 3) // A102 versions, institution I501, topic T501
    assert(base.counters("DERIVED_ENTITIES_WRITTEN") == 3) // I501, T501, S501
    // I501: 6 values (A101 x2, A102 v1, A103, A104, W101); T501: 3; S501: 3.
    assert(base.counters("DERIVED_ENTITY_DUPLICATES_MERGED") == 5 + 2 + 2)
    val conflicts = base.lines("flags/").map(RejectRecord.decode)
      .filter(_.reasonCode == ReasonCode.DERIVED_ENTITY_CONFLICT)
    assert(conflicts.flatMap(_.sourceRecordId).sorted ==
      Vector("openalex:I0000000501", "openalex:T0000000501"))
  }

  // ------------------------------------------------------- curated works for downstream reducers

  private def w(id: String, title: String, year: Int, names: String*): WorkRecord =
    MrFixture.work(
      SourceType.Dblp,
      s"dblp:adv/$id",
      s"adv/$id",
      title,
      Some(year),
      names.map(n => n -> Some(n)),
      doi = Some(s"10.7777/shared-${id.take(1).toLowerCase}")
    )

  private lazy val curated: Path =
    val works = Vector(
      w("A1", "Shared", 2020, "Wei Zhang", "Alda Quorvane"),
      w("A1", "Shared", 2020, "Wei Zhang", "Alda Quorvane"), // identical copy
      w("A2", "Shared", 2020, "Wei Zhang", "Pell Ruskin"),
      w("A2", "Shared", 2021, "Wei Zhang", "Pell Ruskin", "Zoe Angstrom"), // conflicting version
      w("A3", "Shared", 2020, "Wei Zhang", "Bexley Tamarind"),
      w("A4", "Shared", 2020, "Wei Zhang", "Alda Quorvane"),
      w("A5", "Other", 2019, "Wei Zhang"),
      w("A6", "Other", 2019, "Wei Zhang", "W Zhang"),
      w("B1", "Giant", 2018, (1 to 7).map(i => s"Giant Member$i")*),
      w("B2", "Pair", 2018, "Alda Quorvane", "Pell Ruskin")
    )
    val dir = root.resolve("curated/works")
    MrFixture.writeCurated(dir, SourceType.Dblp, works)
    dir.resolve(s"dataset=dblp/snapshot=${MrFixture.Snapshot}/part-r-00000")

  private def curatedMap(m: => Mapper[LongWritable, Text, Text, Text], job: String): MapOutput =
    mapWith(m, job, curated, TaskHarness.textLines(curated))

  test("team-pairs TeamPairReducer: teams, pairs, and oversize keys are value-order free") {
    val groups = curatedMap(new TeamPairMapper, JobNames.TeamPairs).grouped
    assertOrderMatters(groups)
    val (base, bad) = acrossOrders(new TeamPairReducer, JobNames.TeamPairs, groups)
    assert(bad.isEmpty, bad.mkString("\n"))
    assert(base.counters("DUPLICATE_RECORDS") > 0)
    assert(base.counters("CONFLICT_RECORDS") > 0)
    assert(base.lines("oversize-teams/").size == 1)
  }

  test(
    "identifier-keys IdentifierKeysReducer: groups, oversize samples, collisions are order free"
  ) {
    val groups = curatedMap(new IdentifierKeysMapper, JobNames.IdentifierKeys).grouped
    assertOrderMatters(groups)
    val (base, bad) = acrossOrders(new IdentifierKeysReducer, JobNames.IdentifierKeys, groups)
    assert(bad.isEmpty, bad.mkString("\n"))
    // DOI 10.7777/shared-a is carried by A1 (x2), A2 (x2 versions), A3..A6: above the cap of 3.
    assert(base.counters("OVERSIZE_BLOCKS") >= 1)
    assert(base.lines("oversize-identifier-groups/").nonEmpty)
  }

  private lazy val blockingRun: ReduceOutput =
    val groups = curatedMap(new BlockingMapper, JobNames.Blocking).grouped
    acrossOrders(new BlockingReducer, JobNames.Blocking, groups)._1

  test("blocking BlockingReducer: blocks and oversize samples are value-order free") {
    val groups = curatedMap(new BlockingMapper, JobNames.Blocking).grouped
    assertOrderMatters(groups)
    val (base, bad) = acrossOrders(new BlockingReducer, JobNames.Blocking, groups)
    assert(bad.isEmpty, bad.mkString("\n"))
    // "wei zhang" is carried by 7 distinct mentions (+1 identical copy): above the cap of 4.
    assert(base.counters("OVERSIZE_BLOCKS") >= 1)
    assert(base.counters("BLOCKS_WRITTEN") >= 1)
    assert(base.counters("DUPLICATE_RECORDS") > 0)
  }

  test(
    "match-candidates MatchCandidateReducer: duplicate and conflicting candidates are order free"
  ) {
    val blocks = blockingRun.lines("blocks/")
    assert(blocks.nonEmpty)
    // The same blocks read twice (duplicates), plus every block with its first member's title
    // context changed (same candidate IDs, different content: conflicts).
    val altered = blocks.map { b =>
      val o = ujson.read(b)
      o("members")(0)("context")("normalizedTitle") = ujson.Str("altered title")
      ujson.write(o)
    }
    val file =
      MrFixture.write(
        root.resolve("in/blocks.jsonl"),
        (blocks ++ blocks ++ altered).mkString("", "\n", "\n")
      )
    val groups =
      mapWith(new MatchCandidateMapper, JobNames.MatchCandidates, file, TaskHarness.textLines(file))
        .grouped
    assertOrderMatters(groups)
    val (base, bad) = acrossOrders(new MatchCandidateReducer, JobNames.MatchCandidates, groups)
    assert(bad.isEmpty, bad.mkString("\n"))
    assert(base.counters("DUPLICATE_RECORDS") > 0)
    assert(base.counters("CONFLICT_RECORDS") > 0)
  }

  test(
    "the harness delivers one reused Text per key, like Hadoop, so retained values are visible"
  ) {
    // Guard on the harness itself: a reducer that keeps the Text objects (not their contents)
    // would see only the last value repeated. The harness must reproduce that Hadoop behaviour.
    val kept = scala.collection.mutable.ArrayBuffer.empty[Text]
    val keeper = new Reducer[Text, Text, NullWritable, Text]:
      override def reduce(
          key: Text,
          values: java.lang.Iterable[Text],
          ctx: Reducer[Text, Text, NullWritable, Text]#Context
      ): Unit =
        values.forEach(v => kept += v)
    val jc = TaskHarness.jobConf(conf, JobNames.TeamPairs, root.resolve("job-keeper"))
    TaskHarness.reduce(keeper, jc, Vector("k" -> Vector("a", "b", "c")), freshOut())
    assert(kept.size == 3)
    assert(kept.map(_.toString).toVector == Vector("c", "c", "c"))
  }

  test("the permutation check detects a reducer that keeps the first value it is given") {
    // Guard on the method: an order-dependent reducer (it records which value came first) must
    // show differences across the orders tried, otherwise the order-free results above prove
    // nothing.
    val firstWins = new Reducer[Text, Text, NullWritable, Text]:
      override def reduce(
          key: Text,
          values: java.lang.Iterable[Text],
          ctx: Reducer[Text, Text, NullWritable, Text]#Context
      ): Unit =
        val it = values.iterator()
        if it.hasNext then
          ctx.getCounter("scholarchain", "FIRST_" + it.next().toString).increment(1)
    val groups = Vector("k1" -> Vector("a", "b", "c"), "k2" -> Vector("x", "y"))
    val (_, bad) = acrossOrders(firstWins, JobNames.TeamPairs, groups)
    assert(bad.nonEmpty)
  }

  test("curated fixture lines decode through core (the downstream inputs are valid works)") {
    val lines = new String(java.nio.file.Files.readAllBytes(curated), UTF_8).split("\n").toVector
    assert(lines.size == 10)
    import scholarchain.core.validation.Validators.given
    assert(lines.forall(l => WireCodec.decode[WorkRecord](l).isRight))
  }
