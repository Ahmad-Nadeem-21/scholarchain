package scholarchain.hadoop.dblp

import java.nio.file.{Files, Path, Paths}
import java.security.MessageDigest

import scholarchain.core.model.SourceType
import scholarchain.hadoop.common.*
import scholarchain.hadoop.testkit.{LocalHadoop, PipelineFixture}

/** Manual REAL-DATA local runner for the dblp-extract job, not a test; it writes only under
  * modules/hadoop/target/. Run with `sbt "hadoop/Test/runMain scholarchain.hadoop.dblp.RealDataRun
  * <xml> <dtd|-> <maxsize|-> <tag>"` (cwd is modules/hadoop).
  */
object RealDataRun:
  def main(args: Array[String]): Unit =
    val Array(xml, dtd, maxsize, tag) = args
    val input = Paths.get(xml).toAbsolutePath
    val root = Paths.get("target/real-data").toAbsolutePath.resolve(tag)
    if Files.exists(root) then
      Files.walk(root).sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.delete(p))
    Files.createDirectories(root)
    val extra =
      (if dtd != "-" then
         Map(SettingKeys.DblpDtdPath -> Paths.get(dtd).toAbsolutePath.toUri.toString)
       else Map.empty[String, String]) ++
        (if maxsize != "-" then Map("mapreduce.input.fileinputformat.split.maxsize" -> maxsize)
         else Map.empty[String, String]) ++
        Map(
          SettingKeys.DblpMaxRecordBytes -> "1048576",
          SettingKeys.DblpMaxPrologueBytes -> "65536"
        )
    LocalHadoop.init()
    val conf = LocalHadoop.conf()
    val s = PipelineFixture.settings() ++ extra
    s.foreach((k, v) => conf.set(k, v))
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), input.toUri.toString)
    val runKey = PipelineFixture.settings() ++ Map(
      SettingKeys.DblpMaxRecordBytes -> "1048576"
    ) // run ID independent of dtd and split size
    conf.set(SettingKeys.RunIdKey, PipelineFixture.runId(Vector(SourceType.Dblp -> input), runKey))
    conf.set(SettingKeys.OutputRoot, root.resolve("out").toUri.toString)
    val t0 = System.nanoTime()
    val r = DblpExtractJob.run(conf)
    val ms = (System.nanoTime() - t0) / 1000000
    val out = root.resolve("out").resolve(JobSupport.runSegment(conf.get(SettingKeys.RunIdKey)))
      .resolve(JobNames.DblpExtract)
    println(s"RESULT tag=$tag elapsedMs=$ms")
    r.counters.toVector.sorted.foreach((k, v) => println(s"COUNTER $k=$v"))
    val md = MessageDigest.getInstance("SHA-256")
    Vector("works", "mentions", "venues", "rejects").foreach { sub =>
      val ls = PipelineFixture.lines(out, sub).sorted
      val d = MessageDigest.getInstance("SHA-256")
      ls.foreach(l => d.update((l + "\n").getBytes("UTF-8")))
      println(s"LOGICAL $sub lines=${ls.size} sha256=${d.digest().map("%02x".format(_)).mkString}")
      if sub == "rejects" then
        val reasons = ls.map(l =>
          "\"reasonCode\":\"([A-Z_]+)\"".r.findFirstMatchIn(l).map(_.group(1)).getOrElse("?")
        )
        reasons.groupBy(identity).toVector.sortBy(_._1).foreach((k, v) =>
          println(s"REJECT $k=${v.size}")
        )
        ls.take(3).foreach(l => println("REJECT-SAMPLE " + l.take(400)))
    }
    md.reset()
