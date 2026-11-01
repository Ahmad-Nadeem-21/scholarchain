package scholarchain.rag.answer

import scholarchain.core.model.{EvidenceBundle, EvidenceItem}
import scholarchain.rag.evidence.{EvidenceBuildResult, OperationEvidence, OperationStatus}
import scholarchain.rag.prompt.PromptEscaping

/** The evidence of one bundle as prompt text, plus the bundle view the model was shown.
  *
  * @param shown
  *   the bundle with only the items rendered into the prompt (the graph items of the operations the
  *   model answers, and the semantic items that were not trimmed). The verifier checks claims
  *   against this view: an item the model never saw cannot be cited.
  * @param trimmedSemanticIds
  *   semantic items left out of the prompt to fit the character budget (farthest first)
  */
final case class RenderedEvidence(
    operations: String,
    graph: String,
    semantic: String,
    shown: EvidenceBundle,
    trimmedSemanticIds: Vector[String]
)

/** Renders a built bundle as delimited, escaped data lines (law 6, law 7).
  *
  * Format. One JSON object per line. Every string in a line is written by
  * [[PromptEscaping.jsonStringLiteral]], so a title, a name, a summary or a graph text cannot close
  * a delimiter (no `<` or `>`), start a new line, or smuggle a control or separator character
  * (U+2028 and U+2029 included). The result is deterministic: bundle order, no clock, no map
  * iteration order.
  *
  * Budget policy (law 7). The caller gives the number of semantic items to keep. Semantic context
  * is trimmed first, farthest first (the builder stores it nearest first). Graph evidence of an
  * operation the model answers is never trimmed: when it does not fit, the caller gets a typed
  * refusal.
  */
object EvidenceRendering:
  /** Placeholder line for an empty block. */
  val NoneLine: String = "(none)"

  private def lit(s: String): String = PromptEscaping.jsonStringLiteral(s)
  private def list(xs: Vector[String]): String = xs.map(lit).mkString("[", ",", "]")

  private def operationLine(
      op: OperationEvidence,
      modelOps: Set[String],
      semanticShown: Set[String]
  ): String =
    val name = op.operation.wire
    if modelOps.contains(name) then
      val status = if op.status == OperationStatus.Evidenced then "ANSWERABLE" else "CONTEXT_ONLY"
      s"""{"operation":${lit(name)},"status":${lit(status)},""" +
        s""""graphEvidenceIds":${list(op.graphEvidenceIds)},""" +
        s""""semanticEvidenceIds":${list(op.semanticIds.filter(semanticShown.contains))}}"""
    else if op.answerable then s"""{"operation":${lit(name)},"status":"STATED_BY_SYSTEM"}"""
    else s"""{"operation":${lit(name)},"status":"ABSTAINED"}"""

  /** JSON re-written with every key and string value escaped by [[PromptEscaping]]. The structure
    * (braces, commas) is written by this function; no character of the data can end a string early
    * or start a line. Used for graph texts, which are JSON made by rag code (stored display names
    * inside them are still untrusted and are escaped like any string). It spares the `\"` that
    * embedding the whole text as one string would cost, which matters under the prompt budget.
    */
  private def escapedJson(v: ujson.Value): String = v match
    case ujson.Obj(o) => o.map((k, x) => s"${lit(k)}:${escapedJson(x)}").mkString("{", ",", "}")
    case ujson.Arr(a) => a.map(escapedJson).mkString("[", ",", "]")
    case ujson.Str(s) => lit(s)
    case other => ujson.write(other)

  private def textValue(e: EvidenceItem): String =
    val t = e.text.getOrElse("")
    scala.util.Try(ujson.read(t)).toOption.filter(_.objOpt.isDefined).fold(lit(t))(escapedJson)

  /** One graph item as a line: its ID, type, kind, subjects and text. */
  def graphLine(e: EvidenceItem): String =
    s"""{"evidenceId":${lit(e.evidenceId)},"evidenceType":${lit(e.evidenceType.wire)},""" +
      s""""evidenceKind":${lit(e.attributes.getOrElse("evidenceKind", ""))},""" +
      s""""subjectIds":${list(e.subjectIds)},"text":${textValue(e)}}"""

  /** One semantic item as a line: its ID, type, entity and text. No score. */
  def semanticLine(e: EvidenceItem): String =
    s"""{"evidenceId":${lit(e.evidenceId)},"evidenceType":${lit(e.evidenceType.wire)},""" +
      s""""subjectIds":${list(e.subjectIds)},"text":${lit(e.text.getOrElse(""))}}"""

  /** The semantic items the operations use, nearest first (bundle order). */
  def semanticCandidates(
      build: EvidenceBuildResult,
      ops: Vector[OperationEvidence]
  ): Vector[EvidenceItem] =
    val ids = ops.flatMap(_.semanticIds).toSet
    build.bundle.semanticContext.filter(e => ids.contains(e.evidenceId))

  /** The graph items of the operations, in bundle order. */
  def graphItems(build: EvidenceBuildResult, ops: Vector[OperationEvidence]): Vector[EvidenceItem] =
    val ids = ops.flatMap(_.graphEvidenceIds).toSet
    build.bundle.graphEvidence.filter(e => ids.contains(e.evidenceId))

  /** Renders the evidence of `ops` keeping the first `keepSemantic` semantic candidates. */
  def render(
      build: EvidenceBuildResult,
      ops: Vector[OperationEvidence],
      keepSemantic: Int
  ): RenderedEvidence =
    val graph = graphItems(build, ops)
    val candidates = semanticCandidates(build, ops)
    val kept = candidates.take(math.max(0, keepSemantic))
    val keptIds = kept.map(_.evidenceId).toSet
    val modelOps = ops.map(_.operation.wire).toSet
    val shown = build.bundle.copy(graphEvidence = graph, semanticContext = kept)
    RenderedEvidence(
      operations = build.operations.map(operationLine(_, modelOps, keptIds)).mkString("\n"),
      graph = if graph.isEmpty then NoneLine else graph.map(graphLine).mkString("\n"),
      semantic = if kept.isEmpty then NoneLine else kept.map(semanticLine).mkString("\n"),
      shown = shown,
      trimmedSemanticIds = candidates.drop(kept.size).map(_.evidenceId).reverse
    )
end EvidenceRendering
