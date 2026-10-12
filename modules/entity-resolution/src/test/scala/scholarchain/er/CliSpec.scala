package scholarchain.er

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.er.ErFixtures.sampleDir
import scholarchain.er.cli.{GoldEvalCli, QueueCli, ResolveCli}
import scholarchain.er.io.ErIo
import scholarchain.er.queue.{QueueItem, QueueStratum}

/** The command-line tools over the Phase 4 sample, writing only to temporary directories. Labels
  * used here are SYNTHETIC test fixtures written to a temporary directory, never gold labels.
  */
class CliSpec extends AnyFunSuite:
  private def inputs = Array(
    "--works",
    sampleDir.resolve("works.jsonl").toString,
    "--profiles",
    sampleDir.resolve("profiles.jsonl").toString,
    "--candidates",
    sampleDir.resolve("match-candidates.jsonl").toString,
    "--snapshot",
    "synthetic-sample",
    "--code-version",
    "test",
    "--decided-at",
    "2026-10-03T00:00:00Z"
  )
  private def common = inputs ++ Array("--policy", "er-policy-v2")
  private def queueArgs = common ++ Array("--minimum", "150")
  private val Q = ErVersions.ReviewQueue

  test("ResolveCli writes decisions, errors, and a summary with unresolved rates") {
    val out = Files.createTempDirectory("er-resolve")
    val (code, msg) = ResolveCli.run(common ++ Array("--output", out.toString))
    assert(code == 0, msg)
    assert(ErIo.lines(out.resolve("decisions.jsonl")).size == 133)
    assert(ErIo.lines(out.resolve("errors.jsonl")).isEmpty)
    val s = ujson.read(new String(Files.readAllBytes(out.resolve("summary.json")), UTF_8))
    assert(s("distinctPairs").num == 133 && s("candidates").num == 251)
    assert(s("policyVersion").str == "er-policy-v2")
    assert(s("unresolvedRate").obj.keySet == Set("RESEARCHER", "WORK", "ALL"))
  }

  test("minor 9 (partial): the policy version is never defaulted in code") {
    val (code, msg) = ResolveCli.run(inputs ++ Array("--output", "x"))
    assert(code == 1 && msg.contains("missing --policy"), msg)
  }

  test("ResolveCli refuses bad arguments and a missing policy") {
    assert(ResolveCli.run(Array("--works"))._1 == 1)
    assert(ResolveCli.run(inputs ++ Array("--output", "x", "--policy", "er-policy-v999"))._1 == 1)
    assert(ResolveCli.run(common.updated(11, "not-a-time") ++ Array("--output", "x"))._1 == 1)
  }

  test("QueueCli writes the blind queue, its strata with the split, and a manifest") {
    val out = Files.createTempDirectory("er-queue")
    val (code, msg) = QueueCli.run(queueArgs ++ Array("--output", out.toString))
    assert(code == 0, msg)
    val (items, errs) = ErIo.readJsonLines[QueueItem](out.resolve(s"$Q.jsonl"))
    assert(errs.isEmpty && items.size >= 150)
    val (strata, sErr) = ErIo.readJsonLines[QueueStratum](out.resolve(s"$Q.strata.jsonl"))
    assert(sErr.isEmpty && strata.size == items.size)
    val m = ujson.read(new String(Files.readAllBytes(out.resolve(s"$Q.manifest.json")), UTF_8))
    assert(m("items").num == items.size && m("labelFormat").str == ErVersions.GoldLabel)
    assert(
      m("policyVersion").str == "er-policy-v2" && m("splitVersion").str == ErVersions.QueueSplit
    )
    assert(m("itemsByPartition").obj.values.map(_.num).sum == items.size)
    assert(m("availableByCell").obj.nonEmpty && m("holdoutFraction").num == 0.5)
  }

  test("GoldEvalCli is BLOCKED (exit 2) when no labels exist, and evaluates synthetic labels") {
    val qdir = Files.createTempDirectory("er-queue2")
    assert(QueueCli.run(queueArgs ++ Array("--output", qdir.toString))._1 == 0)
    val queue = qdir.resolve(s"$Q.jsonl")
    val empty = Files.createTempDirectory("er-nolabels")
    val out = Files.createTempDirectory("er-eval")
    val args = common ++ Array(
      "--queue",
      queue.toString,
      "--strata",
      qdir.resolve(s"$Q.strata.jsonl").toString,
      "--manifest",
      qdir.resolve(s"$Q.manifest.json").toString,
      "--output",
      out.toString
    )
    val (code, msg) = GoldEvalCli.run(args ++ Array("--labels", empty.toString))
    assert(code == 2 && msg.contains("BLOCKED"), msg)
    // SYNTHETIC labels (test fixture only): label every queued item NON_MATCH.
    val items = ErIo.readJsonLines[QueueItem](queue)._1
    val fixture = Files.createTempDirectory("er-synthetic-fixture")
    Files.write(
      fixture.resolve("synthetic.jsonl"),
      items.map(i =>
        ujson.write(ujson.Obj(
          "labelFormat" -> ErVersions.GoldLabel,
          "queueItemId" -> i.queueItemId,
          "entityKind" -> i.entityKind.wire,
          "leftId" -> i.left.recordId,
          "rightId" -> i.right.recordId,
          "label" -> "NON_MATCH",
          "labeler" -> "synthetic-test",
          "labeledAt" -> "2026-10-03",
          "notes" -> ujson.Null
        ))
      ).mkString("\n").getBytes(UTF_8)
    )
    val (c2, m2) = GoldEvalCli.run(args ++ Array("--labels", fixture.toString))
    assert(c2 == 0, m2)
    assert(m2.contains("[RESEARCHER]") && m2.contains("[WORK]"))
    def read(name: String) = ujson.read(new String(Files.readAllBytes(out.resolve(name)), UTF_8))
    def parts(name: String) = read(name)("partitions").arr.map(p =>
      p("partition").str -> p("labelCount").num.toInt
    ).toVector
    // Review A8: by default only the hold-out partition is reported, anywhere.
    assert(m2.contains("partition holdout") && !m2.contains("partition calibration"), m2)
    assert(parts("eval-report.json").map(_._1) == Vector("holdout"))
    val summary = new String(Files.readAllBytes(out.resolve("eval-summary.txt")), UTF_8)
    assert(!summary.contains("calibration"))
    assert(!Files.exists(out.resolve("eval-calibration-report.json")))
    // With the explicit flag, calibration goes to separate files only.
    val out2 = Files.createTempDirectory("er-eval-cal")
    val withCal = args.map(x => if x == out.toString then out2.toString else x) ++
      Array("--labels", fixture.toString, "--include-calibration", "true")
    val (c3, m3) = GoldEvalCli.run(withCal)
    assert(c3 == 0 && !m3.contains("partition calibration"), m3)
    def parts2(name: String) =
      ujson.read(new String(Files.readAllBytes(out2.resolve(name)), UTF_8))(
        "partitions"
      ).arr.map(p => p("partition").str -> p("labelCount").num.toInt).toVector
    val h = parts2("eval-report.json")
    val cal = parts2("eval-calibration-report.json")
    assert(h.map(_._1) == Vector("holdout") && cal.map(_._1) == Vector("calibration"))
    assert(h.head._2 + cal.head._2 == items.size)
    assert(GoldEvalCli.run(args ++ Array(
      "--labels",
      fixture.toString,
      "--include-calibration",
      "x"
    ))._1 == 1)
  }
