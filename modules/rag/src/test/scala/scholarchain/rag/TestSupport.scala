package scholarchain.rag

import scholarchain.core.ids.{ChunkId, ContentHash}
import scholarchain.core.model.{
  EmbeddingDistanceMetric,
  EvidenceItem,
  EvidenceType,
  Provenance,
  SourceType
}
import scholarchain.core.modelcall.EmbeddingModelIdentity

/** Shared test values. All model IDs are fictional placeholders. */
object TestSupport:
  def model(
      version: String = "v1",
      dimension: Int = 512,
      metric: EmbeddingDistanceMetric = EmbeddingDistanceMetric.Cosine,
      id: String = "test-embed"
  ): EmbeddingModelIdentity =
    EmbeddingModelIdentity.of(id, version, dimension, metric)
      .fold(p => throw new IllegalArgumentException(p.mkString("; ")), identity)

  val RunId: String = "run:v1:" + "a" * 32

  /** A valid incarnation query ID (`qi:v1:...`, core `QueryId.forIncarnation`) for a fixture tag.
    * Storage refuses any other form on a bundle, so fixtures that reach a bundle use this and not
    * `q-*` text. Deterministic: the same tag and `createdAt` give the same ID.
    */
  def queryId(tag: String, createdAt: Long = 1000L): String =
    val hex = java.security.MessageDigest.getInstance("SHA-256")
      .digest(tag.getBytes(java.nio.charset.StandardCharsets.UTF_8))
      .take(16).map(b => f"${b & 0xff}%02x").mkString
    scholarchain.core.ids.QueryId.forIncarnation("qs:v1:" + hex, createdAt).toOption.get

  def provenance(runId: String = RunId): Provenance =
    Provenance(
      SourceType.Scholarchain,
      "test-record",
      "test-snapshot",
      runId,
      "test-schema-v1",
      None,
      None,
      None,
      None
    )

  def summaryId(entity: String, docType: String, text: String): String =
    ChunkId.of(entity, "spark-summary-format-v1", docType, None, ContentHash.of(text)).toOption.get

  def evidence(
      id: String,
      tpe: EvidenceType,
      text: Option[String] = None,
      attributes: Map[String, String] = Map.empty,
      graphPath: Option[Vector[String]] = None,
      runId: String = RunId
  ): EvidenceItem =
    EvidenceItem(
      evidenceId = id,
      evidenceType = tpe,
      workId = None,
      subjectIds = Vector("scr:v2:alice"),
      sourceUri = s"s3://test/$id",
      chunkId = None,
      graphPath = graphPath,
      score = None,
      text = text,
      textHash = text.map(ContentHash.of),
      attributes = attributes,
      provenance = provenance(runId)
    )
