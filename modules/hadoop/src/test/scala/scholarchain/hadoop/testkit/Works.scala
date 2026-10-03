package scholarchain.hadoop.testkit

import scholarchain.core.ids.RunId
import scholarchain.core.model.{RunInput, RunManifest, SchemaVersions, SourceType, WorkRecord}
import scholarchain.hadoop.common.{MentionInput, SourceContext, TextNorm, WorkBuilder, WorkInput}

/** Hand-checkable WorkRecords for pair-expansion fixtures. */
object Works:
  val runId: String = RunId.of(RunManifest(
    SchemaVersions.RunManifest,
    "hadoop",
    "fixture",
    "sha256:" + "a" * 64,
    None,
    Vector(RunInput(SourceType.Dblp, "s", "fixture", "sha256:" + "b" * 64)),
    1
  ))

  val ctx: SourceContext = SourceContext(SourceType.Dblp, PipelineFixture.Snapshot, runId)

  /** A DBLP work `dblp:fixture/<key>` with the given author names in order. */
  def work(key: String, year: Option[Int], names: String*): WorkRecord =
    val ms = names.toVector.map(n =>
      MentionInput(n, TextNorm.normalize(n), Some(n), None, Vector.empty, Vector.empty)
    )
    build(input(key, year, ms))

  /** The WorkInput of `work`, for tests that vary other fields. */
  def input(key: String, year: Option[Int], ms: Vector[MentionInput]): WorkInput =
    WorkInput(
      workId = s"dblp:fixture/$key",
      sourceRecordId = s"fixture/$key",
      recordType = Some("article"),
      title = s"Title $key",
      year = year,
      venueId = None,
      venueName = None,
      doi = None,
      arxivId = None,
      eeLinks = Vector.empty,
      urls = Vector.empty,
      externalIds = Map.empty,
      topicIds = Vector.empty,
      mentions = ms
    )

  def build(in: WorkInput): WorkRecord =
    WorkBuilder.build(ctx, in, s"<raw ${in.sourceRecordId}>")
      .fold(p => throw IllegalStateException(p.toString), _._1)
