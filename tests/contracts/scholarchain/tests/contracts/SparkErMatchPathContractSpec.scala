package scholarchain.tests.contracts

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.er.model.MatchPath
import scholarchain.spark.io.Decoders

/** Phase 6 repair-10, review-report-04 MIN-4: Spark's hand-copied ER match-path sets are pinned to
  * entity resolution's own enum.
  *
  * `sparkAnalytics` does not link `entityResolution` (CLAUDE.md boundary rule 2), so
  * `Decoders.ErMatchPaths` and `Decoders.ErRulePaths` are copies of ER's `MatchPath` wire values.
  * If ER adds, renames, or removes a path, Spark's decoder would reject every decision on it as
  * `decode_failed` (dropping ACCEPTED links) while the run still ends COMPLETE. This suite fails
  * instead. The tests tree may link both modules (build.sbt `crossModuleTests`).
  */
class SparkErMatchPathContractSpec extends AnyFunSuite:

  private val erWires: Vector[String] = MatchPath.values.toVector.map(_.wire)

  test("Decoders.ErMatchPaths is exactly ER's MatchPath wire set, each value once") {
    assert(Decoders.ErMatchPaths.toSet == erWires.toSet, (Decoders.ErMatchPaths, erWires))
    assert(Decoders.ErMatchPaths.distinct.size == Decoders.ErMatchPaths.size, Decoders.ErMatchPaths)
    assert(Decoders.ErMatchPaths.size == MatchPath.values.length, Decoders.ErMatchPaths)
  }

  test("every Spark match path decodes through ER's own wire codec to a distinct MatchPath") {
    // ER's ReadWriter is core WireEnum (exact wire match), the codec ER writes decisions with.
    val decoded =
      Decoders.ErMatchPaths.map(w => w -> upickle.default.read[MatchPath](ujson.Str(w)))
    decoded.foreach((w, p) => assert(p.wire == w, (w, p)))
    assert(decoded.map(_._2).toSet == MatchPath.values.toSet, decoded)
  }

  test("Decoders.ErRulePaths is exactly ER's identifier and deterministic-rule paths") {
    // ER treats ExactId and DeterministicBibliographic as rule paths (a REJECTED decision on them
    // is a cluster violation, Resolver.enforceComponents) and Probabilistic and LlmAdjudicated as
    // the score-decided paths (Evaluator calibration). Named by enum case, so an ER rename breaks
    // compilation here and a re-wiring breaks the assertion.
    val erRule = Set(MatchPath.ExactId, MatchPath.DeterministicBibliographic).map(_.wire)
    val erScored = Set(MatchPath.Probabilistic, MatchPath.LlmAdjudicated).map(_.wire)
    assert(Decoders.ErRulePaths.toSet == erRule, Decoders.ErRulePaths)
    assert(Decoders.ErRulePaths.distinct.size == Decoders.ErRulePaths.size, Decoders.ErRulePaths)
    assert(Decoders.ErRulePaths.forall(Decoders.ErMatchPaths.contains), Decoders.ErRulePaths)
    assert(Decoders.ErMatchPaths.toSet -- Decoders.ErRulePaths == erScored, Decoders.ErMatchPaths)
    // The two ER groups partition the enum, so a new ER path must be classified here first.
    assert(erRule ++ erScored == erWires.toSet && (erRule & erScored).isEmpty, erWires)
  }
