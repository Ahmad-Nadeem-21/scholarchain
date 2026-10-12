package scholarchain.er.cli

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import scala.util.Try

import scholarchain.er.eval.{Evaluator, GoldLabels}
import scholarchain.er.io.ErIo
import scholarchain.er.queue.{QueueItem, QueueStratum, ReviewQueue}

/** Gold-set evaluation. Loads the review queue, its strata and manifest, and the human labels under
  * `--labels` (gold/labels). Decides every Phase 4 candidate pair with the policy (the full
  * pipeline `resolveAll`, including the component post-pass); recall-probe pairs are never decided
  * (blocking did not produce them).
  *
  * Output (review A8): `eval-report.json` and `eval-summary.txt` hold the HOLD-OUT partition only,
  * the gold result. Calibration metrics are written only with `--include-calibration true`, and
  * then to separate files (`eval-calibration-report.json`, `eval-calibration-summary.txt`) that are
  * not a result for a policy tuned on them. Standard output prints the hold-out summary only.
  *
  * Arguments: the ErCli input arguments plus `--queue`, `--strata`, `--manifest`, `--labels`,
  * `--output`, and optional `--include-calibration true|false` (default false). Only `--labels` may
  * point into a gold-label directory.
  *
  * Exit codes: 0 report written; 1 usage or input error; 2 BLOCKED: no gold labels exist yet (the
  * evaluation needs human-labeled pairs and is never run on invented labels); 3 report written but
  * labels or pairs had errors.
  */
object GoldEvalCli:
  def main(argv: Array[String]): Unit =
    val (code, msg) = run(argv)
    ErCli.exitWith(code, msg)

  def run(argv: Array[String]): (Int, String) =
    val result =
      for
        a <- ErCli.parse(argv)
        out <- a.safePath("output")
        labelDir <- a.path("labels")
        queuePath <- a.safePath("queue")
        strataPath <- a.safePath("strata")
        manifestPath <- a.safePath("manifest")
        withCalibration <- a.get("include-calibration").getOrElse("false") match
          case "true" => Right(true)
          case "false" => Right(false)
          case v => Left(s"--include-calibration must be true or false, got '$v'")
        _ <- Either.cond(
          GoldLabels.labelFiles(labelDir).nonEmpty,
          (),
          s"BLOCKED: no gold label files (*.jsonl) under $labelDir; human labeling is required"
        )
        (queue, qErr) = ErIo.readJsonLines[QueueItem](queuePath)
        _ <- Either.cond(qErr.isEmpty, (), qErr.mkString("; "))
        (strata, sErr) = ErIo.readJsonLines[QueueStratum](strataPath)
        _ <- Either.cond(sErr.isEmpty, (), sErr.mkString("; "))
        manifest <- Try(upickle.default.read[QueueManifest](
          new String(Files.readAllBytes(manifestPath), UTF_8)
        )).toEither.left.map(t => s"cannot read manifest '$manifestPath': ${t.getMessage}")
        _ <- Either.cond(
          strata.map(_.queueItemId).sorted == queue.map(_.queueItemId).sorted,
          (),
          "strata and queue items differ"
        )
        l <- ErCli.load(a)
        r <- ErCli.resolver(l)
      yield
        val (labels, labelErrors) = GoldLabels.load(labelDir, queue)
        val (groups, bad) = scholarchain.er.policy.Resolver.consolidate(l.candidates)
        val res = r.resolveAll(groups)
        val report = Evaluator.evaluate(
          res.decisions,
          labels,
          strata,
          manifest.availableByCell,
          labelErrors ++ (bad ++ res.errors).map(e => s"${e.pairId}: ${e.reason}"),
          labelDir.toString.replace('\\', '/'),
          l.policy.policyVersion,
          manifest.policyVersion,
          k => {
            val kp = k match
              case scholarchain.er.model.EntityKind.Researcher => l.policy.researcher
              case scholarchain.er.model.EntityKind.Work => l.policy.work
            (kp.acceptThreshold, kp.rejectThreshold)
          }
        )
        def only(part: String) =
          report.copy(partitions = report.partitions.filter(_.partition == part))
        val holdout = only(ReviewQueue.Holdout)
        ErIo.writeText(out.resolve("eval-report.json"), upickle.default.write(holdout, indent = 2))
        val text = Evaluator.summary(holdout)
        ErIo.writeText(out.resolve("eval-summary.txt"), text)
        if withCalibration then
          val cal = only(ReviewQueue.Calibration)
          ErIo.writeText(
            out.resolve("eval-calibration-report.json"),
            upickle.default.write(cal, indent = 2)
          )
          ErIo.writeText(out.resolve("eval-calibration-summary.txt"), Evaluator.summary(cal))
        (text, report.labelErrors.nonEmpty)
    result match
      case Left(e) if e.startsWith("BLOCKED") => (2, s"GoldEvalCli: $e")
      case Left(e) => (1, s"GoldEvalCli: $e")
      case Right((text, hasErrors)) => (if hasErrors then 3 else 0, text)
