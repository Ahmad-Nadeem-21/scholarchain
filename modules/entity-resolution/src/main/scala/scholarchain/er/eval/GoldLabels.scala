package scholarchain.er.eval

import java.nio.file.{Files, Path}

import scala.util.Try

import upickle.default.ReadWriter
import upickle.implicits.allowUnknownKeys

import scholarchain.core.model.WireEnum
import scholarchain.er.ErVersions
import scholarchain.er.io.ErIo
import scholarchain.er.model.EntityKind
import scholarchain.er.queue.QueueItem

/** Human label for one queue item. AMBIGUOUS is a real answer: such items are excluded from
  * precision and recall and reported separately, never coerced to MATCH or NON_MATCH.
  */
enum GoldLabelValue(val wire: String):
  case Match extends GoldLabelValue("MATCH")
  case NonMatch extends GoldLabelValue("NON_MATCH")
  case Ambiguous extends GoldLabelValue("AMBIGUOUS")

object GoldLabelValue:
  given ReadWriter[GoldLabelValue] = WireEnum.readWriter("GoldLabelValue", values, _.wire)

/** One gold label line (`er-gold-label-v1`), written by a human under `gold/labels/`.
  *
  * This type is read ONLY by the evaluation package (scholarchain.er.eval). Matching logic,
  * features, and policy never read labels (enforced by NoLabelLeakageSpec).
  */
@allowUnknownKeys(false)
final case class GoldLabel(
    labelFormat: String,
    queueItemId: String,
    entityKind: EntityKind,
    leftId: String,
    rightId: String,
    label: GoldLabelValue,
    labeler: String,
    labeledAt: String,
    notes: Option[String]
) derives ReadWriter

object GoldLabels:
  /** Reads every `*.jsonl` file directly under `dir` (sorted). Missing directory = no labels. */
  def labelFiles(dir: Path): Vector[Path] =
    if !Files.isDirectory(dir) then Vector.empty
    else
      val s = Files.list(dir)
      try
        import scala.jdk.CollectionConverters.*
        s.iterator.asScala.filter(p => Files.isRegularFile(p) && p.toString.endsWith(".jsonl"))
          .toVector.sortBy(_.toString)
      finally s.close()

  /** Loads labels and checks each against the queue: the item must exist and its kind and IDs must
    * match. Duplicate labels for one item must agree, otherwise the item is reported, not chosen.
    */
  def load(dir: Path, queue: Vector[QueueItem]): (Vector[GoldLabel], Vector[String]) =
    val byId = queue.map(q => q.queueItemId -> q).toMap
    val parsed = labelFiles(dir).map(ErIo.readJsonLines[GoldLabel])
    val labels = parsed.flatMap(_._1)
    val decodeErrors = parsed.flatMap(_._2)
    val checked = labels.map { l =>
      val problems = Vector(
        Option.when(l.labelFormat != ErVersions.GoldLabel)(s"wrong labelFormat '${l.labelFormat}'"),
        byId.get(l.queueItemId) match
          case None => Some("unknown queueItemId")
          case Some(q) =>
            Option.when(q.entityKind != l.entityKind || q.left.recordId != l.leftId ||
              q.right.recordId != l.rightId)("kind or IDs differ from the queue item")
        ,
        Option.when(l.labeler == null || l.labeler.trim.isEmpty)("blank labeler"),
        Option.when(l.labeledAt == null || l.labeledAt.trim.isEmpty ||
          Try(java.time.LocalDate.parse(l.labeledAt.take(10))).isFailure)(
          "labeledAt must start with an ISO date"
        )
      ).flatten
      if problems.isEmpty then Right(l) else Left(s"${l.queueItemId}: ${problems.mkString(", ")}")
    }
    val valid = checked.collect { case Right(l) => l }
    val grouped = valid.groupBy(_.queueItemId)
    val disagreements = grouped.collect {
      case (id, ls) if ls.map(_.label).distinct.size > 1 => s"$id: labelers disagree"
    }.toVector.sorted
    val agreed = grouped.collect {
      case (_, ls) if ls.map(_.label).distinct.size == 1 => ls.minBy(_.labeler)
    }.toVector.sortBy(_.queueItemId)
    (agreed, decodeErrors ++ checked.collect { case Left(e) => e } ++ disagreements)
