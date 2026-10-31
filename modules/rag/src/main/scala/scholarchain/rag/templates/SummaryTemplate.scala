package scholarchain.rag.templates

import scala.util.matching.Regex

/** The semantic-summary template contract (Phase 8, D-04 Q1).
  *
  * Spark (`scholarchain.spark.pipeline.Summaries`) is the ONLY renderer of the five summary
  * document types. rag owns the template SPEC (this object and the README next to the golden files)
  * and the GOLDEN TEXTS (`SummaryGoldens`); it adopts Spark's format version as its own template
  * version. rag never renders a summary.
  *
  * Change rule. A change to summary text generation is a spark-engineer change. If it must force
  * every summary to be re-embedded even where a text is unchanged, spark-engineer bumps
  * `Summaries.FormatVersion` (which re-keys every summaryId, because the version is part of core
  * `ChunkId`). Either way rag then updates this object, the README and the golden files in the same
  * phase, and bumps [[FormatVersion]] here when Spark did. A golden update without the Spark change
  * (or the reverse) fails the cross-module contract test.
  *
  * The template version is independent of the embedding model version: the first names the text
  * generator and is part of the summaryId, the second names the model that made the vector and is
  * stored with the vector (see `scholarchain.rag.embedding.EmbeddingVersioning`).
  */
object SummaryTemplate:
  /** The adopted template version: equal to Spark's `Summaries.FormatVersion`. */
  val FormatVersion: String = "spark-summary-format-v1"

  /** The record schema of Spark's `semantic/summaries` table this template belongs to. */
  val SparkSchemaVersion: String = "spark-semantic-summary-v2"

  /** Where the golden files live on the classpath. */
  val GoldenResourceRoot: String = "/scholarchain/rag/templates/spark-summary-format-v1"

  /** The five document types, with the exact `documentType` strings Spark writes. */
  enum DocumentType(val wire: String, val windowed: Boolean):
    case ResearcherProfile extends DocumentType("researcher-profile", true)
    case Community extends DocumentType("community", true)
    case CollaborationPath extends DocumentType("collaboration-path", true)
    case Paper extends DocumentType("paper", false)
    case Topic extends DocumentType("topic", false)

  object DocumentType:
    def parse(wire: String): Either[String, DocumentType] =
      values.find(_.wire == wire).toRight(s"unknown summary document type '$wire'")

  /** `source_<field>=` is followed by one JSON string literal (ujson.write of the source value). */
  private val JsonString: String =
    "\"(?:[^\"\\\\\\x00-\\x1f]|\\\\[\"\\\\/bfnrt]|\\\\[u][0-9a-fA-F]{4})*\""

  private def list(item: String): String = s"(?:none|$item(?:; $item)*)"

  private val CoauthorItem = s"source_name=$JsonString \\([^\\s,)]+, \\d+ joint publications\\)"
  private val VenueItem = s"source_venue=$JsonString \\(\\d+ works\\)"
  private val TopicItem = s"source_topic=$JsonString \\(\\d+ works\\)"
  private val MemberItem =
    s"source_name=$JsonString \\([^\\s,)]+, weighted degree -?\\d+\\.\\d{3}\\)"
  private val TopicResearcherItem = s"source_name=$JsonString \\([^\\s,)]+, \\d+ works\\)"
  private val AuthorItem = s"source_name=$JsonString \\([^\\s,)]+\\)"
  private val WorkIds = "[^\\s,;]+(?:, [^\\s,;]+)*"
  private val Hop =
    s"source_name=$JsonString \\([^\\s)]+\\) and source_name=$JsonString \\([^\\s)]+\\): " +
      s"\\d+ joint publications, \\d+-\\d+, for example (?:$WorkIds)?"

  /** Capture-group names of the shapes below, in group order. */
  val ProfileFields: Vector[String] = Vector(
    "name",
    "researcherId",
    "startYear",
    "endYear",
    "P",
    "C",
    "T",
    "A",
    "M",
    "mWorkCount",
    "mWorkIds",
    "W",
    "componentId",
    "componentSize",
    "largest",
    "communityId",
    "communitySize",
    "coreness",
    "bridgeMethod",
    "bridgeScore",
    "otherCommunities",
    "coauthors",
    "venues",
    "topics",
    "identityStatus",
    "mentionCount"
  )

  val CommunityFields: Vector[String] = Vector(
    "communityId",
    "startYear",
    "endYear",
    "members",
    "internalEdges",
    "internalWeight",
    "crossEdges",
    "crossWeight",
    "componentId",
    "topMembers",
    "venues"
  )

  val PathFields: Vector[String] = Vector(
    "pathId",
    "queryId",
    "window",
    "sourceName",
    "sourceId",
    "targetName",
    "targetId",
    "length",
    "maxDepth",
    "hops"
  )

  val PaperFields: Vector[String] =
    Vector("workId", "title", "year", "venue", "authors", "topics", "sourceRecords")

  val TopicFields: Vector[String] = Vector("topicName", "topicId", "works", "researchers")

  private val ProfileShape: Regex = (
    "^Researcher profile\\. Name: source_name=(" + JsonString + ")\\. Researcher ID: (\\S+?)\\. " +
      "Window: (\\d+)-(\\d+) \\(inclusive; works without a year are not counted\\)\\. " +
      "Publications \\(P\\): (\\d+)\\. Distinct coauthors \\(C\\): (\\d+)\\. " +
      "Coauthor occurrences \\(T\\): (\\d+)\\. " +
      "Average coauthors per paper \\(A\\): (-?\\d+\\.\\d{3})\\. " +
      "Maximum coauthors on one paper \\(M\\): (\\d+), on (\\d+) work\\(s\\) including (.*?)\\. " +
      "Weighted degree \\(W\\): (-?\\d+\\.\\d{3})\\. " +
      "Connected component (\\S+) of size (\\d+)(, the largest in this window)?\\. " +
      "Community (\\S+) of size (\\d+)\\. Coreness: (\\d+)\\. " +
      "(?:Bridge measure (\\S+): (-?\\d+\\.\\d{3}); coauthors in (\\d+) other communities\\.|" +
      "Bridge measure: not defined \\(no coauthor edges in this window\\)\\.) " +
      "Top coauthors by joint publications: (" + list(CoauthorItem) + ")\\. " +
      "Frequent venues: (" + list(VenueItem) + ")\\. " +
      "Frequent topics: (" + list(TopicItem) + ")\\. " +
      "Identity status: (\\S+), from (\\d+) author mention\\(s\\)\\.$"
  ).r

  private val CommunityShape: Regex = (
    "^Community (\\S+) in window (\\d+)-(\\d+) " +
      "\\(label propagation, deterministic tie-breaking\\)\\. Members: (\\d+)\\. " +
      "Internal coauthor edges: (\\d+) \\(joint publications (\\d+)\\)\\. " +
      "Edges to other communities: (\\d+) \\(joint publications (\\d+)\\)\\. " +
      "Connected component: (\\S+?)\\. " +
      "Members with the highest weighted degree: (" + list(MemberItem) + ")\\. " +
      "Frequent venues: (" + list(VenueItem) + ")\\.$"
  ).r

  private val PathShape: Regex = (
    "^Collaboration path (\\S+) for query (\\S+) in window (\\S+?): " +
      "shortest coauthorship path from source_name=(" + JsonString + ") \\(([^\\s)]+)\\) " +
      "to source_name=(" + JsonString + ") \\(([^\\s)]+)\\) of length (\\d+) " +
      "\\(bidirectional breadth-first search, maximum depth (\\d+)\\)\\. " +
      "Hops: (none \\(same researcher\\)|" + Hop + "(?:; " + Hop + ")*)\\.$"
  ).r

  private val PaperShape: Regex = (
    "^Work (\\S+?): source_title=(" + JsonString + ")\\. Year: (\\d+|not given)\\. " +
      "Venue: (source_venue=" + JsonString + "|not given)\\. " +
      "Authors: (none|" + AuthorItem + "(?:, " + AuthorItem + ")*)\\. " +
      "Topics: (none|source_topic=" + JsonString + "(?:, source_topic=" + JsonString + ")*)\\. " +
      "Source records: (\\S+(?:, \\S+)*)\\.$"
  ).r

  private val TopicShape: Regex = (
    "^Topic source_topic=(" + JsonString + ") \\(([^\\s)]+)\\): (\\d+) canonical works\\. " +
      "Researchers with the most works on it: (" + list(TopicResearcherItem) + ")\\.$"
  ).r

  /** The capture-group names of `docType`'s shape. */
  def fieldNames(docType: DocumentType): Vector[String] = docType match
    case DocumentType.ResearcherProfile => ProfileFields
    case DocumentType.Community => CommunityFields
    case DocumentType.CollaborationPath => PathFields
    case DocumentType.Paper => PaperFields
    case DocumentType.Topic => TopicFields

  /** Matches `text` against the sentence grammar of `docType`. Returns the captured fields by name
    * (an optional group that did not take part is absent from the map), or None if the text is not
    * a document of that type in this template version. This is a validator: it never produces a
    * summary text.
    */
  def parse(docType: DocumentType, text: String): Option[Map[String, String]] =
    if text == null then None
    else
      val shape = docType match
        case DocumentType.ResearcherProfile => ProfileShape
        case DocumentType.Community => CommunityShape
        case DocumentType.CollaborationPath => PathShape
        case DocumentType.Paper => PaperShape
        case DocumentType.Topic => TopicShape
      val names = fieldNames(docType)
      shape.findFirstMatchIn(text).map { m =>
        names.indices.flatMap(i => Option(m.group(i + 1)).map(names(i) -> _)).toMap
      }

  /** The value of a `source_<field>=` JSON string literal (the part after the `=`), or None. */
  def decodeSourceLiteral(literal: String): Option[String] =
    try
      ujson.read(literal) match
        case ujson.Str(s) => Some(s)
        case _ => None
    catch case _: Exception => None
end SummaryTemplate
