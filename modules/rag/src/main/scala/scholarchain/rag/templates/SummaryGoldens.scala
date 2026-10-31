package scholarchain.rag.templates

import java.nio.charset.StandardCharsets.UTF_8

import upickle.default.{ReadWriter, read}
import upickle.implicits.allowUnknownKeys

import scholarchain.core.ids.{ChunkId, ContentHash}
import scholarchain.rag.templates.SummaryTemplate.DocumentType

// Golden inputs: logical slices of the tables `Summaries.run` reads. Field names are the Spark
// column names. The slices need not be globally consistent (no graph algorithm is rerun); each
// metric value is a given input, not recomputed. See the README next to the data files.

@allowUnknownKeys(false)
final case class GoldenWindow(gk: String, startYear: Int, endYear: Int) derives ReadWriter

@allowUnknownKeys(false)
final case class GoldenResearcher(
    researcherId: String,
    displayName: String,
    identityStatus: String,
    mentionCount: Long
) derives ReadWriter

@allowUnknownKeys(false)
final case class GoldenTopic(topicId: String, name: String) derives ReadWriter

@allowUnknownKeys(false)
final case class GoldenWork(
    canonicalWorkId: String,
    title: String,
    year: Option[Int],
    venueName: Option[String],
    topicIds: Vector[String],
    memberWorkIds: Vector[String]
) derives ReadWriter

@allowUnknownKeys(false)
final case class GoldenWorkMapRow(workId: String, canonicalWorkId: String, isPrimary: Boolean)
    derives ReadWriter

@allowUnknownKeys(false)
final case class GoldenAuthorship(workId: String, researcherId: String, position: Int)
    derives ReadWriter

@allowUnknownKeys(false)
final case class GoldenEdge(
    gk: String,
    edgeId: String,
    researcherA: String,
    researcherB: String,
    jointPublicationCount: Long
) derives ReadWriter

@allowUnknownKeys(false)
final case class GoldenMetricsWindow(startYear: Int, endYear: Int) derives ReadWriter

@allowUnknownKeys(false)
final case class GoldenMetricsRow(
    gk: String,
    researcherId: String,
    window: GoldenMetricsWindow,
    publicationCount: Long,
    distinctCoauthorCount: Long,
    totalCoauthorOccurrences: Long,
    averageCoauthorsPerPaper: Double,
    maximumCoauthorsOnOnePaper: Long,
    maximumTeamWorkCount: Long,
    maximumTeamWorkIds: Vector[String],
    weightedDegree: Double,
    componentId: String,
    componentSize: Long,
    inLargestComponent: Boolean,
    communityId: String,
    communitySize: Long,
    coreness: Int,
    bridgeScore: Option[Double],
    bridgeMethod: Option[String],
    otherCommunitiesConnected: Long
) derives ReadWriter

@allowUnknownKeys(false)
final case class GoldenMetricWork(gk: String, researcherId: String, workId: String)
    derives ReadWriter

@allowUnknownKeys(false)
final case class GoldenCommunity(
    gk: String,
    communityId: String,
    size: Long,
    internalEdges: Long,
    internalWeight: Long,
    crossEdges: Long,
    crossWeight: Long,
    componentId: String
) derives ReadWriter

@allowUnknownKeys(false)
final case class GoldenCommunityMember(gk: String, researcherId: String, communityId: String)
    derives ReadWriter

@allowUnknownKeys(false)
final case class GoldenPathResult(
    queryId: String,
    gk: String,
    sourceResearcherId: String,
    targetResearcherId: String,
    status: String,
    length: Option[Int],
    nodes: Option[Vector[String]],
    maxDepth: Int,
    pathId: Option[String]
) derives ReadWriter

@allowUnknownKeys(false)
final case class GoldenPathHop(
    pathId: String,
    queryId: String,
    gk: String,
    hop: Int,
    fromId: String,
    toId: String,
    edgeId: String,
    jointPublicationCount: Long,
    firstCollaborationYear: Int,
    lastCollaborationYear: Int,
    representativeWorkIds: Vector[String]
) derives ReadWriter

/** All inputs of the golden set. `summaryTopK` is Spark's `summaryTopK` (the configured k). */
@allowUnknownKeys(false)
final case class GoldenInputs(
    goldenSetVersion: String,
    formatVersion: String,
    summaryTopK: Int,
    windows: Vector[GoldenWindow],
    researchers: Vector[GoldenResearcher],
    topics: Vector[GoldenTopic],
    canonicalWorks: Vector[GoldenWork],
    workMap: Vector[GoldenWorkMapRow],
    authorship: Vector[GoldenAuthorship],
    edges: Vector[GoldenEdge],
    metrics: Vector[GoldenMetricsRow],
    metricWorks: Vector[GoldenMetricWork],
    communities: Vector[GoldenCommunity],
    communityMembers: Vector[GoldenCommunityMember],
    pathResults: Vector[GoldenPathResult],
    pathHops: Vector[GoldenPathHop]
) derives ReadWriter

@allowUnknownKeys(false)
final case class GoldenDocumentEntry(
    name: String,
    documentType: String,
    entityId: String,
    windowKey: Option[String],
    queryId: Option[String],
    file: String,
    branches: Vector[String],
    fixtureAnalogue: String
) derives ReadWriter

@allowUnknownKeys(false)
final case class GoldenNoDocument(kind: String, subject: String, reason: String)
    derives ReadWriter

@allowUnknownKeys(false)
final case class GoldenManifest(
    goldenSetVersion: String,
    formatVersion: String,
    sparkSchemaVersion: String,
    derivation: String,
    documents: Vector[GoldenDocumentEntry],
    noDocument: Vector[GoldenNoDocument]
) derives ReadWriter

/** One golden document: where it comes from and its exact expected text (UTF-8, no trailing line
  * break). `textHash` and `summaryId` follow Spark exactly: core `ContentHash.of(text)` and core
  * `ChunkId.of(entityId, FormatVersion, documentType, None, textHash)`.
  */
final case class GoldenDocument(entry: GoldenDocumentEntry, text: String):
  def docType: DocumentType = DocumentType.parse(entry.documentType).toOption.get
  def textHash: String = ContentHash.of(text)
  def summaryId: Either[String, String] =
    ChunkId.of(entry.entityId, SummaryTemplate.FormatVersion, entry.documentType, None, textHash)

final case class SummaryGoldenSet(
    manifest: GoldenManifest,
    inputs: GoldenInputs,
    documents: Vector[GoldenDocument]
)

/** Loader for the golden files under `SummaryTemplate.GoldenResourceRoot`. It checks the files
  * against each other and against the template grammar; it does not run Spark.
  */
object SummaryGoldens:
  private def resource(path: String): Either[String, String] =
    val full = SummaryTemplate.GoldenResourceRoot + "/" + path
    val in = getClass.getResourceAsStream(full)
    if in == null then Left(s"golden resource $full is missing")
    else
      try Right(new String(in.readAllBytes(), UTF_8))
      finally in.close()

  private def decode[A: upickle.default.Reader](path: String): Either[String, A] =
    resource(path).flatMap { s =>
      try Right(read[A](s))
      catch case e: Exception => Left(s"golden resource $path does not decode: ${e.getMessage}")
    }

  /** Loads manifest, inputs and every text, and checks: format and golden-set versions agree and
    * equal the adopted template version; each entry has a file whose text matches its document
    * type's grammar; the (type, entity, window, query) keys and the summaryIds are unique and valid
    * core ChunkIds. Every problem is reported.
    */
  def load(): Either[Vector[String], SummaryGoldenSet] =
    val loaded =
      for
        manifest <- decode[GoldenManifest]("manifest.json")
        inputs <- decode[GoldenInputs]("inputs.json")
      yield (manifest, inputs)
    loaded.left.map(Vector(_)).flatMap { (manifest, inputs) =>
      val texts = manifest.documents.map(e => e -> resource(e.file))
      val missing = texts.collect { case (e, Left(msg)) => s"${e.name}: $msg" }
      val docs = texts.collect { case (e, Right(t)) => GoldenDocument(e, t) }
      val problems = missing ++ checks(manifest, inputs, docs)
      Either.cond(problems.isEmpty, SummaryGoldenSet(manifest, inputs, docs), problems)
    }

  private def checks(
      manifest: GoldenManifest,
      inputs: GoldenInputs,
      docs: Vector[GoldenDocument]
  ): Vector[String] =
    val versions =
      Vector(manifest.formatVersion, inputs.formatVersion).collect {
        case v if v != SummaryTemplate.FormatVersion =>
          s"golden format version $v is not the adopted template version ${SummaryTemplate.FormatVersion}"
      } ++ Option.when(manifest.goldenSetVersion != inputs.goldenSetVersion)(
        "manifest and inputs name different golden-set versions"
      ) ++ Option.when(manifest.sparkSchemaVersion != SummaryTemplate.SparkSchemaVersion)(
        s"manifest names Spark schema ${manifest.sparkSchemaVersion}"
      )
    val perDoc = docs.flatMap { d =>
      val e = d.entry
      val typeOk = DocumentType.parse(e.documentType).left.toOption.toVector
      val shape =
        if typeOk.nonEmpty then Vector.empty
        else if SummaryTemplate.parse(d.docType, d.text).isEmpty then
          Vector(s"${e.name}: text does not match the ${e.documentType} grammar")
        else Vector.empty
      val window =
        if typeOk.nonEmpty then Vector.empty
        else if d.docType.windowed != e.windowKey.isDefined then
          Vector(s"${e.name}: window key presence disagrees with the document type")
        else Vector.empty
      val newline =
        if d.text.endsWith("\n") || d.text.contains('\n') then
          Vector(s"${e.name}: text contains a line break")
        else Vector.empty
      val id = d.summaryId.left.toOption.map(m => s"${e.name}: summaryId underivable: $m").toVector
      typeOk.map(m => s"${e.name}: $m") ++ shape ++ window ++ newline ++ id
    }
    val dupKeys = docs.groupBy(d =>
      (d.entry.documentType, d.entry.entityId, d.entry.windowKey, d.entry.queryId)
    )
      .collect { case (k, v) if v.size > 1 => s"duplicate golden key $k" }.toVector
    val dupIds = docs.flatMap(d => d.summaryId.toOption.map(_ -> d.entry.name)).groupBy(_._1)
      .collect {
        case (id, v) if v.size > 1 => s"summaryId $id shared by ${v.map(_._2).mkString(", ")}"
      }
      .toVector
    versions ++ perDoc ++ dupKeys ++ dupIds
end SummaryGoldens
