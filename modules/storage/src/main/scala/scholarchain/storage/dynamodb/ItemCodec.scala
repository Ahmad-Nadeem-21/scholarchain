package scholarchain.storage.dynamodb

import scholarchain.core.model.{Provenance, SourceType}
import scholarchain.storage.s3.ObjectStoreRules

/** A strict reader of one stored item. Every method records a problem instead of defaulting, and
  * unknown attributes are problems too, so an item with a missing, extra or mistyped attribute is
  * refused as a whole ([[StorageError.Invalid]]). Problem text shows stored values only through
  * [[ObjectStoreRules.show]].
  *
  * @param allowed
  *   every attribute name the record may have
  */
private[dynamodb] final class ItemReader(item: DynamoItem, allowed: Set[String]):
  private val found = Vector.newBuilder[String]

  def show(s: String): String = ObjectStoreRules.show(s)

  def problem(text: String): Unit = found += text

  item.attributes.keys.toVector
    .filterNot(allowed.contains)
    .sorted
    .foreach(k => found += s"${show(k)}: unknown attribute")

  /** A required, non-blank string. */
  def text(name: String): String = item.attributes.get(name) match
    case Some(AttrValue.S(s)) if s.trim.nonEmpty => s
    case Some(AttrValue.S(_)) => found += s"$name: is blank"; ""
    case Some(_) => found += s"$name: must be a string"; ""
    case None => found += s"$name: is missing"; ""

  /** An optional string: absent is `None`; present must be a non-blank string. */
  def optText(name: String): Option[String] = item.attributes.get(name) match
    case None => None
    case Some(AttrValue.S(s)) if s.trim.nonEmpty => Some(s)
    case Some(AttrValue.S(_)) => found += s"$name: is blank"; None
    case Some(_) => found += s"$name: must be a string"; None

  /** A required non-negative whole number. */
  def whole(name: String): Long = item.attributes.get(name) match
    case Some(AttrValue.N(d)) if d.isWhole && d >= 0 && d.isValidLong => d.toLong
    case Some(_) => found += s"$name: must be a non-negative whole number"; 0L
    case None => found += s"$name: is missing"; 0L

  /** A required finite number. */
  def real(name: String): Double = item.attributes.get(name) match
    case Some(AttrValue.N(d)) =>
      val x = d.toDouble
      if x.isNaN || x.isInfinite then
        found += s"$name: is not finite"
        0.0
      else x
    case Some(_) => found += s"$name: must be a number"; 0.0
    case None => found += s"$name: is missing"; 0.0

  /** A required list of non-blank strings. */
  def textList(name: String): Vector[String] = item.attributes.get(name) match
    case Some(AttrValue.L(xs)) =>
      xs.zipWithIndex.flatMap {
        case (AttrValue.S(s), _) if s.trim.nonEmpty => Some(s)
        case (_, i) => found += s"$name[$i]: must be a non-blank string"; None
      }
    case Some(_) => found += s"$name: must be a list"; Vector.empty
    case None => found += s"$name: is missing"; Vector.empty

  /** A required map of finite numbers. */
  def realMap(name: String): Map[String, Double] = item.attributes.get(name) match
    case Some(AttrValue.M(m)) =>
      m.toVector.sortBy(_._1).flatMap {
        case (k, AttrValue.N(d)) if !d.toDouble.isNaN && !d.toDouble.isInfinite =>
          Some(k -> d.toDouble)
        case (k, _) => found += s"$name.${show(k)}: must be a finite number"; None
      }.toMap
    case Some(_) => found += s"$name: must be a map"; Map.empty
    case None => found += s"$name: is missing"; Map.empty

  /** An optional non-negative whole number: absent is `None`. */
  def optWhole(name: String): Option[Long] = item.attributes.get(name) match
    case None => None
    case Some(AttrValue.N(d)) if d.isWhole && d >= 0 && d.isValidLong => Some(d.toLong)
    case Some(_) => found += s"$name: must be a non-negative whole number"; None

  /** An optional finite number: absent is `None`. */
  def optReal(name: String): Option[Double] = item.attributes.get(name) match
    case None => None
    case Some(AttrValue.N(d)) if !d.toDouble.isNaN && !d.toDouble.isInfinite => Some(d.toDouble)
    case Some(_) => found += s"$name: must be a finite number"; None

  /** An optional list of non-blank strings: absent is `None`. */
  def optTextList(name: String): Option[Vector[String]] =
    if item.attributes.contains(name) then Some(textList(name)) else None

  /** A required map of non-negative whole numbers. */
  def wholeMap(name: String): Map[String, Long] = item.attributes.get(name) match
    case Some(AttrValue.M(m)) =>
      m.toVector.sortBy(_._1).flatMap {
        case (k, AttrValue.N(d)) if d.isWhole && d >= 0 && d.isValidLong => Some(k -> d.toLong)
        case (k, _) => found += s"$name.${show(k)}: must be a non-negative whole number"; None
      }.toMap
    case Some(_) => found += s"$name: must be a map"; Map.empty
    case None => found += s"$name: is missing"; Map.empty

  /** A required map of strings. Values may be empty; they may not be anything but text. */
  def stringMap(name: String): Map[String, String] = item.attributes.get(name) match
    case Some(AttrValue.M(m)) =>
      m.toVector.sortBy(_._1).flatMap {
        case (k, AttrValue.S(s)) => Some(k -> s)
        case (k, _) => found += s"$name.${show(k)}: must be a string"; None
      }.toMap
    case Some(_) => found += s"$name: must be a map"; Map.empty
    case None => found += s"$name: is missing"; Map.empty

  /** A required list of maps, each as its own item (so a nested reader can check it). */
  def mapList(name: String): Vector[DynamoItem] = item.attributes.get(name) match
    case Some(AttrValue.L(xs)) =>
      xs.zipWithIndex.flatMap {
        case (AttrValue.M(m), _) => Some(DynamoItem(m))
        case (_, i) => found += s"$name[$i]: must be a map"; None
      }
    case Some(_) => found += s"$name: must be a list"; Vector.empty
    case None => found += s"$name: is missing"; Vector.empty

  def problems: Vector[String] = found.result()

/** The provenance attributes stored in an item. Every record without provenance is refused, so the
  * required ones (`provSourceDataset`, `provSourceRecordId`, and the ones a record derives) are
  * always present.
  */
private[dynamodb] object ProvenanceAttrs:
  /** `provSnapshot`, `provRunId`, `provSchemaVersion` and `provContentHash` are stored by records
    * that do not derive them from other attributes.
    */
  val Full: Set[String] = Set(
    "provSourceDataset",
    "provSourceRecordId",
    "provSnapshot",
    "provRunId",
    "provSchemaVersion",
    "provPolicyVersion",
    "provPromptVersion",
    "provModelVersion",
    "provContentHash"
  )

  def toAttrs(p: Provenance): Map[String, AttrValue] =
    import AttrValue.S
    Map(
      "provSourceDataset" -> S(p.sourceDataset.wire),
      "provSourceRecordId" -> S(p.sourceRecordId),
      "provSnapshot" -> S(p.snapshot),
      "provRunId" -> S(p.runId),
      "provSchemaVersion" -> S(p.schemaVersion)
    ) ++ p.policyVersion.map("provPolicyVersion" -> S(_)) ++
      p.promptVersion.map("provPromptVersion" -> S(_)) ++
      p.modelVersion.map("provModelVersion" -> S(_)) ++
      p.contentHash.map("provContentHash" -> S(_))

  def read(r: ItemReader): Provenance =
    val dataset = r.text("provSourceDataset")
    val source = SourceType.parse(dataset) match
      case Right(s) => s
      case Left(_) =>
        if dataset.nonEmpty then r.problem(s"provSourceDataset: ${r.show(dataset)} is unknown")
        SourceType.Scholarchain
    Provenance(
      source,
      r.text("provSourceRecordId"),
      r.text("provSnapshot"),
      r.text("provRunId"),
      r.text("provSchemaVersion"),
      r.optText("provPolicyVersion"),
      r.optText("provPromptVersion"),
      r.optText("provModelVersion"),
      r.optText("provContentHash")
    )
