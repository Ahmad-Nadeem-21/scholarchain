package scholarchain.er.cli

import upickle.default.ReadWriter

import scholarchain.er.ErVersions
import scholarchain.er.io.ErIo
import scholarchain.er.queue.ReviewQueue

/** Manifest of one generated review queue. The calibration / hold-out split and the sampling frame
  * (available and included pairs per cell) live here and in the strata file, never in the blind
  * queue file.
  */
final case class QueueManifest(
    queueFormat: String,
    labelFormat: String,
    runId: String,
    policyVersion: String,
    featureVersion: String,
    normalizerVersion: String,
    blockKeysVersion: String,
    splitVersion: String,
    snapshot: String,
    codeVersion: String,
    inputDigests: Map[String, String],
    target: Int,
    minimum: Int,
    randomPerKind: Int,
    holdoutFraction: Double,
    items: Int,
    itemsByKind: Map[String, Int],
    itemsByOrigin: Map[String, Int],
    itemsByStratum: Map[String, Int],
    itemsByPartition: Map[String, Int],
    itemsByOriginAndPartition: Map[String, Int],
    availableByOrigin: Map[String, Int],
    availableByCell: Map[String, Int],
    includedByCell: Map[String, Int],
    errors: Vector[String]
) derives ReadWriter

/** Writes the blind review queue for human labeling to `--output` (gold/queue): `<queue>.jsonl`
  * (items), `<queue>.strata.jsonl` (strata and partition, not for labelers), and
  * `<queue>.manifest.json`, where `<queue>` is ErVersions.ReviewQueue. LLM adjudication is not
  * used. `--policy` (or `--policy-file`) is required.
  *
  * Sampling settings (arguments; recorded in the manifest): `--target` (240), `--minimum` (200),
  * `--max-universe` (100000), `--random-per-kind` (10, the cap on uniform-random negatives),
  * `--holdout-fraction` (0.5).
  */
object QueueCli:
  def main(argv: Array[String]): Unit =
    val (code, msg) = run(argv)
    ErCli.exitWith(code, msg)

  private def count[A](xs: Vector[A])(k: A => String): Map[String, Int] =
    xs.groupMapReduce(k)(_ => 1)(_ + _)

  /** Exit code and message: 0 written; 1 usage or input error; 3 written with pair errors. */
  def run(argv: Array[String]): (Int, String) =
    val result =
      for
        a <- ErCli.parse(argv)
        out <- a.safePath("output")
        target <- a.get("target").getOrElse("240").toIntOption.filter(_ > 0)
          .toRight("--target must be a positive integer")
        minimum <- a.get("minimum").getOrElse("200").toIntOption.filter(m => m > 0 && m <= target)
          .toRight("--minimum must be in [1, target]")
        maxUniverse <- a.get("max-universe").getOrElse("100000").toIntOption.filter(_ > 0)
          .toRight("--max-universe must be a positive integer")
        randomPerKind <- a.get("random-per-kind").getOrElse("10").toIntOption.filter(_ >= 0)
          .toRight("--random-per-kind must be a non-negative integer")
        holdout <- a.get("holdout-fraction").getOrElse("0.5").toDoubleOption
          .filter(f => f > 0.0 && f < 1.0).toRight("--holdout-fraction must be in (0, 1)")
        l <- ErCli.load(a)
        _ <- Either.cond(l.inputErrors.isEmpty, (), l.inputErrors.mkString("; "))
        r <- ErCli.resolver(l)
        q <- ReviewQueue.build(
          l.ctx,
          r,
          l.policy.idRules,
          l.candidates,
          target,
          minimum,
          maxUniverse,
          randomPerKind,
          holdout
        )
        works <- a.path("works")
        profiles <- a.path("profiles")
        cands <- a.path("candidates")
      yield
        val base = ErVersions.ReviewQueue
        ErIo.writeLines(out.resolve(s"$base.jsonl"), q.items)
        ErIo.writeLines(out.resolve(s"$base.strata.jsonl"), q.strata)
        val m = QueueManifest(
          ErVersions.ReviewQueue,
          ErVersions.GoldLabel,
          l.runId,
          l.policy.policyVersion,
          l.policy.featureVersion,
          l.policy.normalizerVersion,
          ErVersions.Blocking,
          ErVersions.QueueSplit,
          a.get("snapshot").getOrElse(""),
          a.get("code-version").getOrElse(""),
          Map(
            "works" -> ErIo.digest(works),
            "profiles" -> ErIo.digest(profiles),
            "candidates" -> ErIo.digest(cands)
          ),
          target,
          minimum,
          randomPerKind,
          holdout,
          q.items.size,
          count(q.items)(_.entityKind.wire),
          count(q.strata)(_.origin),
          count(q.strata)(_.stratum),
          count(q.strata)(_.partition),
          count(q.strata)(s => s"${s.origin}|${s.partition}"),
          q.availableByOrigin,
          q.availableByCell,
          q.includedByCell,
          q.errors.map(e => s"${e.pairId}: ${e.reason}")
        )
        ErIo.writeText(
          out.resolve(s"$base.manifest.json"),
          upickle.default.write(m, indent = 2) + "\n"
        )
        m
    result match
      case Left(e) => (1, s"QueueCli: $e")
      case Right(m) => (if m.errors.nonEmpty then 3 else 0, upickle.default.write(m, indent = 2))
