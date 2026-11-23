package scholarchain.hadoop

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

import scala.jdk.CollectionConverters.*

import scholarchain.hadoop.testkit.LocalHadoop

/** Manual local runner, not a test: runs the real HadoopPipeline entry point (ToolRunner) in local
  * mode with an argv read from a file, one token per line (blank lines ignored). Run with
  * `sbt "hadoop/Test/runMain scholarchain.hadoop.PipelineCliRun <argv-file>"`.
  */
object PipelineCliRun:
  def main(args: Array[String]): Unit =
    val argv = Files.readAllLines(Paths.get(args(0)), UTF_8).asScala.map(_.trim)
      .filter(_.nonEmpty).toArray
    LocalHadoop.init()
    val t0 = System.nanoTime()
    val code = HadoopPipeline.runCli(LocalHadoop.conf(), argv)
    println(
      s"CLI-RESULT exit=$code argc=${argv.length} elapsedMs=${(System.nanoTime() - t0) / 1000000}"
    )
    System.exit(code)
