package scholarchain.storage.neptune

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.storage.StorageError
import scholarchain.storage.s3.{ObjectHash, ObjectStoreRules}

/** One openCypher CSV file of a Neptune bulk load, as data. `relativeKey` is below the plan's
  * staging prefix; `content` is the full UTF-8 text (RFC 4180, `\n` line ends).
  */
final case class BulkFile(
    relativeKey: String,
    kind: String,
    label: String,
    rows: Int,
    content: String
):
  def bytes: Array[Byte] = content.getBytes(UTF_8)
  def contentHash: String = ObjectHash.of(bytes)

/** The parameters of the Neptune `/loader` request for the plan (data; nothing is sent). The IAM
  * role, region and endpoint belong to the deployment and are not part of the plan.
  *
  *   - `format` is `opencypher`; `userProvidedEdgeIds` is true, so every relationship file has an
  *     `:ID` column and a failed load can resume without reloading relationships (AWS Neptune
  *     loader reference);
  *   - `updateSingleCardinalityProperties` is true: the plan holds only records that are new or
  *     whose properties changed, and a changed property value must replace the stored one. With the
  *     AWS default (false) a new value for an existing property is an error;
  *   - `failOnError` is true: the load stops at the first bad record (data loaded up to then
  *     stays);
  *   - `mode` is `NEW` and `parallelism` `MEDIUM`: the AWS reference notes that openCypher loads
  *     can deadlock at the default `HIGH`; `LOAD_DATA_DEADLOCK` is fixed by a lower setting.
  */
final case class BulkLoadRequest(
    source: String,
    format: String,
    userProvidedEdgeIds: Boolean,
    updateSingleCardinalityProperties: Boolean,
    failOnError: Boolean,
    mode: String,
    parallelism: String,
    queueRequest: Boolean
)

/** The bulk-load file plan for one run's delta (records to create or update). Pure data: building
  * it reads nothing and writes nothing. `stagingPrefix` is the S3 URI the files are meant to be
  * staged under; staging and the load call belong to the AWS adapter and to deployment.
  */
final case class BulkLoadPlan(
    runId: String,
    stagingPrefix: String,
    files: Vector[BulkFile],
    request: BulkLoadRequest
):
  def isEmpty: Boolean = files.isEmpty
  def nodeRows: Int = files.filter(_.kind == "nodes").map(_.rows).sum
  def relationshipRows: Int = files.filter(_.kind == "relationships").map(_.rows).sum

  /** The plan without file bodies: file keys, row counts and content hashes, plus the request. */
  def toJson: ujson.Value = ujson.Obj(
    "planVersion" -> BulkLoadPlan.Version,
    "runId" -> runId,
    "stagingPrefix" -> stagingPrefix,
    "request" -> ujson.Obj(
      "source" -> request.source,
      "format" -> request.format,
      "userProvidedEdgeIds" -> request.userProvidedEdgeIds,
      "updateSingleCardinalityProperties" -> request.updateSingleCardinalityProperties,
      "failOnError" -> request.failOnError,
      "mode" -> request.mode,
      "parallelism" -> request.parallelism,
      "queueRequest" -> request.queueRequest
    ),
    "files" -> ujson.Arr.from(files.map(f =>
      ujson.Obj(
        "relativeKey" -> f.relativeKey,
        "kind" -> f.kind,
        "label" -> f.label,
        "rows" -> f.rows,
        "contentHash" -> f.contentHash
      )
    ))
  )

object BulkLoadPlan:
  val Version: String = "neptune-bulk-load-plan-v1"

  /** Rows per CSV file (a code constant; revisit with the first measured load). */
  val DefaultRowsPerFile: Int = 100000

  /** The `parallelism` of the request unless a tuning says otherwise (see [[GraphLoadTuning]]). */
  val DefaultParallelism: String = "MEDIUM"

  /** RFC 4180 quoting: a field is quoted when it holds a comma, quote, CR or LF, or begins or ends
    * with a space; quotes inside are doubled.
    */
  def csvField(s: String): String =
    val needs = s.exists(c => c == ',' || c == '"' || c == '\n' || c == '\r') ||
      s.startsWith(" ") || s.endsWith(" ")
    if needs then "\"" + s.replace("\"", "\"\"") + "\"" else s

  private def row(cells: Seq[String]): String = cells.map(csvField).mkString(",") + "\n"

  /** Builds the files for `batch` (the records to create or update). Records are grouped by node
    * label and by relationship type, sorted by ID, and split into files of `rowsPerFile` rows. A
    * property that has two different value types inside one label is refused: a CSV column has one
    * type.
    */
  def of(
      runId: String,
      stagingPrefix: String,
      batch: GraphWriteBatch,
      rowsPerFile: Int = DefaultRowsPerFile,
      parallelism: String = DefaultParallelism
  ): Either[StorageError, BulkLoadPlan] =
    if rowsPerFile < 1 then Left(StorageError.InvalidArgument("rowsPerFile must be at least 1"))
    else if !LoaderParallelism.values.exists(_.wire == parallelism) then
      Left(StorageError.InvalidArgument("parallelism must be LOW, MEDIUM or HIGH"))
    else
      val nodeFiles = batch.nodes.groupBy(_.nodeType.wire).toVector.sortBy(_._1).map {
        (label, recs) =>
          files(
            "nodes",
            label,
            recs.sortBy(_.id).map(n => (n.id, Vector.empty[String], n.properties)),
            rowsPerFile
          )
      }
      val edgeFiles = batch.edges.groupBy(_.edgeType.wire).toVector.sortBy(_._1).map {
        (label, recs) =>
          files(
            "relationships",
            label,
            recs.sortBy(_.id).map(e => (e.id, Vector(e.fromId, e.toId), e.properties)),
            rowsPerFile
          )
      }
      sequence(nodeFiles ++ edgeFiles).map { groups =>
        BulkLoadPlan(
          runId,
          stagingPrefix,
          groups.flatten,
          BulkLoadRequest(
            source = stagingPrefix,
            format = "opencypher",
            userProvidedEdgeIds = true,
            updateSingleCardinalityProperties = true,
            failOnError = true,
            mode = "NEW",
            parallelism = parallelism,
            queueRequest = false
          )
        )
      }

  private def files(
      kind: String,
      label: String,
      recs: Vector[(
          String,
          Vector[String],
          scala.collection.immutable.SortedMap[String, PropValue]
      )],
      rowsPerFile: Int
  ): Either[StorageError, Vector[BulkFile]] =
    val types: Map[String, Vector[String]] =
      recs.flatMap(_._3.toVector).groupBy(_._1).map((k, v) => k -> v.map(_._2.csvType).distinct)
    types.collectFirst { case (k, ts) if ts.size > 1 => k -> ts } match
      case Some((k, ts)) =>
        Left(
          StorageError.InvalidArgument(
            s"property ${ObjectStoreRules.show(k)} of $label has more than one value type: ${ts.mkString(", ")}"
          )
        )
      case None =>
        val columns = types.toVector.sortBy(_._1).map((k, ts) => (k, ts.head))
        val header = row(
          (if kind == "nodes" then Vector(":ID", ":LABEL")
           else Vector(":ID", ":START_ID", ":END_ID", ":TYPE")) ++
            columns.map((k, t) => s"$k:$t")
        )
        val chunks = recs.grouped(rowsPerFile).toVector
        Right(chunks.zipWithIndex.map { (chunk, i) =>
          val body = chunk.map { (id, ends, props) =>
            val sys =
              if kind == "nodes" then Vector(id, label) else Vector(id) ++ ends :+ label
            row(sys ++ columns.map((k, _) => props.get(k).fold("")(_.cell)))
          }.mkString
          BulkFile(
            f"$kind/$label/part-$i%05d.csv",
            kind,
            label,
            chunk.size,
            header + body
          )
        })

  private def sequence[A](
      xs: Vector[Either[StorageError, A]]
  ): Either[StorageError, Vector[A]] =
    xs.foldLeft[Either[StorageError, Vector[A]]](Right(Vector.empty))((acc, x) =>
      acc.flatMap(v => x.map(v :+ _))
    )
