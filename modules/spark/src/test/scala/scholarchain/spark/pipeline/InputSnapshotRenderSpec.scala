package scholarchain.spark.pipeline

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{ConfigEntry, ConfigSource, ConfigValues}
import scholarchain.core.ids.{InputKind, InputSnapshot, RunId}
import scholarchain.core.model.{RunInput, RunManifest, SchemaVersions}
import scholarchain.spark.SparkAnalytics
import scholarchain.spark.config.EffectiveConfig
import scholarchain.spark.testkit.{Fixture, LocalSpark}

/** RunInput.snapshot is rendered by core InputSnapshot.render (Phase 7 D-13 item 1) and is
  * byte-identical to the former Spark interpolation `s"$snapshot#$kind"`, so no run ID changes.
  *
  * Hand-checkable expectations:
  *   - InputPaths.all uses exactly the eight InputKind wire values, in InputKind order, so the kind
  *     mapping (InputDigests.inputKind, exact core parse) is total over Spark's kinds;
  *   - an unmapped kind is a Left from InputDigests.list before any path is listed (no default);
  *   - for every kind and label, the snapshot equals the literal `label + "#" + wire`;
  *   - on the Fixture, every RunInput snapshot, content digest, the run ID (input URIs fixed to a
  *     temp-dir-independent form) for both run scopes, and the summary source version equal the
  *     literals RECORDED FROM THE CODE BEFORE THIS CHANGE (InputDigests.scala:150 then read
  *     `RunInput(SourceType.Scholarchain, s"$snapshot#$kind", root, digest)`), captured on
  *     2026-10-20 with a temporary probe test that was deleted afterwards.
  */
class InputSnapshotRenderSpec extends AnyFunSuite:
  private val root = LocalSpark.tempDir("inputsnapshot")
  private val written = Fixture.write(root.resolve("in"), root.resolve("out"))

  /** The eight wire values, spelled out (not derived from InputKind). */
  private val Wires = Vector(
    "works",
    "teams",
    "pairs",
    "oversize-teams",
    "venues",
    "institutions",
    "topics",
    "er-decisions"
  )

  test("InputPaths.all kinds are exactly the InputKind wire values, and the mapping is total") {
    val kinds = written.settings.inputs.all.map(_._1).distinct
    assert(kinds == Wires)
    assert(InputKind.values.toVector.map(_.wire) == Wires)
    InputKind.values.foreach(k => assert(InputDigests.inputKind(k.wire) == Right(k), k))
    Seq("Works", "work", "er_decisions", "", " works").foreach(s =>
      assert(InputDigests.inputKind(s).isLeft, s)
    )
  }

  test("an unmapped input kind is a Left from list before any path is listed") {
    val hconf = LocalSpark.session.sparkContext.hadoopConfiguration
    // The path does not exist: listing it would throw, so a Left proves nothing was listed.
    val missing = root.resolve("does-not-exist").toString
    val r = InputDigests.list(hconf, Vector("works" -> missing, "Works" -> missing), 10)
    assert(r.isLeft, r)
    assert(r.left.toOption.get.size == 1)
    // The kind is shown escaped (ConfigText.escape, D-09 m2 convention), never raw.
    assert(r.left.toOption.get.head.startsWith("inputs: unmapped input kind \"Works\": "), r)
  }

  test("for every kind and label, the snapshot is the literal label#wire") {
    val labels = Seq("fixture-snap", "a", "2024-06-01", "dblp.2024_06-v2", "Z9")
    for
      (k, wire) <- InputKind.values.toVector.zip(Wires)
      label <- labels
    do
      val expected = label + "#" + wire
      assert(InputSnapshot.render(label, k) == expected)
      assert(InputSnapshot.render(label, k).getBytes("UTF-8").sameElements(
        expected.getBytes("UTF-8")
      ))
  }

  private def cfg(scope: String): EffectiveConfig =
    EffectiveConfig.of(
      written.settings,
      ConfigValues(written.config.entries.updated(
        "run.scope",
        ConfigEntry(Some(scope), ConfigSource.Environment)
      ))
    ).toOption.get

  /** The configured root with its temp-dir prefix replaced, so the run ID is a stable literal. */
  private def fixedUri(i: RunInput): RunInput =
    i.copy(uri = i.uri.replace("\\", "/").replaceAll("^.*?/in/", "fixture:/in/"))

  // Recorded from the pre-change code (see the class comment).
  private val RecordedInputs = Vector(
    "fixture-snap#works" ->
      "sha256:f2262ccc0b5c22ad96cc7ae70777ae3e97e9c7b4dc1c31a9d7e522cd17b8aab7",
    "fixture-snap#teams" ->
      "sha256:637490d6cdb4f2620a480df07dea6afa3465e796364f760f10c9b20ae0d7a2d0",
    "fixture-snap#pairs" ->
      "sha256:049da830521659db049ec9164d14d01f9f71c8782a4ffada4a25c1015f00e064",
    "fixture-snap#oversize-teams" ->
      "sha256:d33772831a202d587ee2d9602df2fff7e6184cbd8be866b81559c95c6ddb5007",
    "fixture-snap#venues" ->
      "sha256:e33feef062994928df14f57d61e648eba642f06d17eee9ad472fafc4f42f9087",
    "fixture-snap#institutions" ->
      "sha256:914e8abb52500afa5bc7ae651aa4951e2f8df76321649da81469a25a35954584",
    "fixture-snap#topics" ->
      "sha256:80e0f2f08c2e3ce0eb01b7ac400fbd936814129fe85722397b28ed338fb9725d",
    "fixture-snap#er-decisions" ->
      "sha256:cb53dd0ab08bc929362e5ea167c51f5e6e5dea2b104669309d562cc725c369e2"
  )
  // The config digests the pre-change probe saw. They include the configured input paths (the
  // `job.inputs` section of canonicalJson), which sit under a random temp directory, so they differ
  // per test JVM; the run ID literals below are therefore taken over these recorded digests. The
  // change under test touches only RunInput, never the config digest.
  private val RecordedConfigDigest = Map(
    "bounded" -> "sha256:6d95c2ec7f2372e9bc15f8f02cd81dd94f2d1a80a74cb14c71c47945213222d0",
    "full" -> "sha256:d0b4a414bfaaded15670472857e3d8f9a08fa54939de23887eedb0a27474f6db"
  )
  private val RecordedSummaryConfigDigest =
    "sha256:8b5f19b2595bba520ae3182500b6ff3a3eb3479ae060b0c692750a9c92620808"
  private val RecordedRunId = Map(
    "bounded" -> "run:v1:716110a9e23fe39962dbf7703bb1ea45",
    "full" -> "run:v1:a3f02007ad1154cbcaa6b1323f2c424a"
  )
  private val RecordedSummarySourceVersion = "ssv:v1:5ac7c90079d7ce7e6f153fecc7bb6886"

  test("Fixture run inputs, run IDs and summary source version equal the pre-change literals") {
    Seq("bounded", "full").foreach { scope =>
      val c = cfg(scope)
      val listed = InputDigests.list(
        LocalSpark.session.sparkContext.hadoopConfiguration,
        c.job.inputs.all,
        c.job.maxInputFiles
      ).toOption.get
      val inputs =
        InputDigests.compute(LocalSpark.session, listed, c.job.snapshot, c.job.shufflePartitions)
      assert(inputs.map(i => i.snapshot -> i.sha256) == RecordedInputs, scope)
      def manifest(digest: String, is: Vector[RunInput]) = RunManifest(
        SchemaVersions.RunManifest,
        SparkAnalytics.Stage,
        c.job.codeVersion,
        digest,
        Some(c.graph.policyVersion),
        is,
        c.job.attempt
      )
      // Against the pre-change literals.
      assert(
        RunId.of(manifest(RecordedConfigDigest(scope), inputs.map(fixedUri))) ==
          RecordedRunId(scope),
        scope
      )
      assert(
        InputDigests.summarySourceVersion(RecordedSummaryConfigDigest, inputs) ==
          RecordedSummarySourceVersion,
        scope
      )
      // In this JVM, against the former interpolation on the real (temp-dir) manifest. `legacy`
      // is built from the configured kind strings (InputPaths.all), not from InputKind, so it is
      // the former `s"$snapshot#$kind"` independently of the render under test.
      val configured = c.job.inputs.all
      assert(configured.size == inputs.size, scope)
      assert(configured.map(_._2) == inputs.map(_.uri), scope)
      val legacy =
        inputs.zip(configured).map((i, k) => i.copy(snapshot = s"${c.job.snapshot}#${k._1}"))
      assert(legacy == inputs, scope)
      assert(RunId.of(manifest(c.digest, inputs)) == RunId.of(manifest(c.digest, legacy)), scope)
      assert(
        InputDigests.summarySourceVersion(c.summaryConfigDigest, inputs) ==
          InputDigests.summarySourceVersion(c.summaryConfigDigest, legacy),
        scope
      )
    }
  }
