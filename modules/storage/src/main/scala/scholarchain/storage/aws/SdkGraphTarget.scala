package scholarchain.storage.aws

import scala.annotation.tailrec
import scala.collection.immutable.SortedMap
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import software.amazon.awssdk.core.document.Document

import scholarchain.core.model.{EdgeType, NodeType}
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.*
import scholarchain.storage.neptune.read.{GraphQueryText, ResultDecoder}
import scholarchain.storage.s3.{ObjectHash, ObjectStore, ObjectStoreRules, S3Location}

/** Where the loader stages the openCypher CSV files of a bulk load: an object store (the S3
  * adapter, wrapped once with its retry layer) and an S3 prefix below which every batch gets its
  * own sub-prefix.
  *
  * @param tuning
  *   the Phase 15 load tuning ([[GraphLoadTuning]]): file size, `parallelism`, the job timeout
  *   scaled to the batch, and whether `upsert` verifies each batch by ID lookups. `None` keeps the
  *   pre-tuning behaviour exactly (100,000 rows per file, MEDIUM, the fixed poll bound, verify on)
  * @param observer
  *   told about every bulk-load job when it ends, for the load metrics
  */
final case class BulkStaging(
    store: ObjectStore,
    prefix: S3Location,
    tuning: Option[GraphLoadTuning] = None,
    observer: LoadJobObserver = LoadJobObserver.None
)

/** How long the loader waits for a bulk-load job: at most `maxPolls` status reads, `intervalMillis`
  * apart (law 7: bounded). A job that is still running afterwards is reported, not abandoned
  * silently, and not retried (see [[SdkGraphTarget]]).
  */
final case class LoadPollPolicy(maxPolls: Int, intervalMillis: Long, sleep: Long => Unit):
  require(maxPolls >= 1 && maxPolls <= 100000, "maxPolls must be in [1, 100000]")
  require(intervalMillis >= 0, "intervalMillis must not be negative")

object LoadPollPolicy:
  /** Up to 10 minutes: 120 reads, 5 seconds apart. */
  val Default: LoadPollPolicy = LoadPollPolicy(120, 5000L, ms => Thread.sleep(ms))
  val NoWait: LoadPollPolicy = LoadPollPolicy(50, 0L, _ => ())

/** The real Neptune loader target (`CredentialedGraphTarget`): the only writer of the graph.
  *
  * Writes, all through the SDK's SigV4-signed `ExecuteOpenCypherQuery` and bulk-loader calls:
  *   - the scope claim: one `ScopeClaim` node with the fixed ID [[NeptuneStatements.ClaimId]] and
  *     the string properties `environment` and `runScope` (what the `recorded-scope-v1` read
  *     template expects), created by `MERGE ... ON CREATE SET`, so an existing claim is never
  *     replaced;
  *   - the pointer: one `RunPointer` node with the fixed ID [[NeptuneStatements.PointerId]]. The
  *     first pointer is a `MERGE ... ON CREATE SET`; every later advance is ONE statement,
  *     `MATCH ... WHERE id(p) = $pointerId AND p.generation = $expectedGeneration SET ...`. Neptune
  *     runs a mutation query as one transaction under READ COMMITTED isolation with range locks on
  *     what it reads, so the generation check and the write are not separable by another writer; a
  *     writer that loses the race either sees the new generation (no row) or is rolled back with a
  *     `ConcurrentModificationException` (transient, retried by the port policy). Not verified on a
  *     live cluster (see the live spec);
  *   - nodes and relationships: the batch is compared with the graph (existing records, types,
  *     endpoints), then only the changed records are written as openCypher CSV files
  *     ([[BulkLoadPlan]]: format `opencypher`, mode `NEW`, parallelism `MEDIUM`,
  *     `userProvidedEdgeIds`, `updateSingleCardinalityProperties`, `failOnError`) staged under a
  *     prefix named by the content hash of the batch, loaded with `StartLoaderJob` and awaited with
  *     `GetLoaderJobStatus`. The same batch is the same prefix, and a reload of a record is a
  *     merge, so a retry is safe. No `ExecuteOpenCypherQuery` statement here writes node or
  *     relationship data.
  *
  * Reads: `recordedScope`, `currentPointer`, and `inventory` (every model node and relationship
  * with per-property value hashes, D-28 item 4, paged by ID, bounded by `maxInventoryRows`).
  *
  * Not offered, by construction of [[NeptuneLoaderWire]]: delete, drop, reset, cancel, list. The
  * write statements are the closed set in [[NeptuneStatements]] (parameters only, no text built
  * from a value).
  *
  * Retries: exactly ONE wire attempt per call (the SDK's own retries are off). Wrap with
  * [[NeptuneAdapters.retrying]] once. A transient fault in the middle of a load makes the whole
  * `upsert` fail with `Transient`; the retry repeats an idempotent merge. A job that is still
  * running when the poll bound is reached is an `IntegrityFailure`, not `Transient`: retrying would
  * start a second job on the same files while the first one runs, so a person must look first.
  */
final class SdkGraphTarget(
    wire: NeptuneLoaderWire,
    val connection: WriterGraphConnection,
    staging: BulkStaging,
    bulkLoadRole: CredentialRef,
    region: String,
    final val limits: GraphTargetLimits = GraphTargetLimits.Default,
    queryTimeoutMillis: Long = 30000L,
    poll: LoadPollPolicy = LoadPollPolicy.Default,
    pageSize: Int = 500,
    maxInventoryRows: Int = 200000,
    onClose: () => Unit = () => (),
    nanoClock: () => Long = () => System.nanoTime()
) extends CredentialedGraphTarget:

  require(pageSize >= 1 && pageSize <= 1000, "pageSize must be in [1, 1000]")
  require(maxInventoryRows >= 1, "maxInventoryRows must be at least 1")

  /** Statements per lookup: ids per `IN` list. */
  private val LookupChunk = 100

  /** Consecutive failed status reads tolerated while a job runs. */
  private val StatusReadFailures = 3

  def close(): Unit = onClose()

  private def tuning: Option[GraphLoadTuning] = staging.tuning

  /** Per-batch ID lookups (clash and endpoint checks, and skipping records the graph already
    * holds). Off only when a tuning says so; the bulk loader still merges rows by ID.
    */
  private def verify: Boolean = tuning.forall(_.verifyBatches)

  // ------------------------------------------------------------------ plumbing

  private def runQuery(
      op: String,
      text: String,
      params: Option[ujson.Obj]
  ): Either[StorageError, Document] =
    try
      Right(
        wire
          .executeOpenCypher(
            NeptuneTranslation.queryRequest(text, params.map(ujson.write(_)), queryTimeoutMillis)
          )
          .results()
      )
    catch case NonFatal(e) => Left(NeptuneFailures.failure(op, e))

  private def jsonRows(
      op: String,
      text: String,
      params: Option[ujson.Obj] = None
  ): Either[StorageError, Vector[ujson.Value]] =
    runQuery(op, text, params).flatMap(NeptuneTranslation.rows(_, op))

  private def docRows(
      op: String,
      text: String,
      params: ujson.Obj
  ): Either[StorageError, Vector[Document]] =
    runQuery(op, text, Some(params)).flatMap(NeptuneTranslation.documentRows(_, op))

  private def show(s: String): String = ObjectStoreRules.show(s)

  // ------------------------------------------------------------------ scope

  def recordedScope: Either[StorageError, Option[GraphScope]] =
    jsonRows("ScopeRead", GraphQueryText.RecordedScope).flatMap(ResultDecoder.recordedScope)

  def claimScope(wanted: GraphScope): Either[StorageError, GraphClaim] =
    recordedScope.flatMap {
      case Some(recorded) => GraphTargets.compare(recorded, wanted).map(_ => GraphClaim.Verified)
      case None =>
        val params = ujson.Obj(
          "claimId" -> NeptuneStatements.ClaimId,
          "environment" -> wanted.environment.wire,
          "runScope" -> wanted.runScope.wire
        )
        jsonRows("ScopeClaim", NeptuneStatements.ClaimScope, Some(params))
          .flatMap(ResultDecoder.recordedScope)
          .flatMap {
            // the row is what the graph records: ours, or a claim that won a race
            case Some(recorded) =>
              GraphTargets.compare(recorded, wanted).map(_ => GraphClaim.Claimed)
            case None =>
              Left(StorageError.IntegrityFailure("the scope claim was written but is not visible"))
          }
    }

  private def guarded(wanted: GraphScope): Either[StorageError, Unit] =
    recordedScope.flatMap {
      case None => Left(StorageError.TargetNotClaimed("neptune graph target"))
      case Some(recorded) => GraphTargets.compare(recorded, wanted)
    }

  // ------------------------------------------------------------------ pointer

  def currentPointer: Either[StorageError, Option[RunPointer]] =
    jsonRows("PointerRead", GraphQueryText.CurrentRun).flatMap(ResultDecoder.currentRun)

  private def pointerParams(next: RunPointer): ujson.Obj =
    ujson.Obj(
      "pointerId" -> NeptuneStatements.PointerId,
      "runId" -> next.runId,
      "windowsJson" -> next.windowsJson,
      "generation" -> ujson.Num(next.generation.toDouble),
      "loadToken" -> next.loadToken
    )

  /** The one write statement. The rows are the pointer as stored after the statement (or none). */
  private def writePointer(
      expected: Option[RunPointer],
      next: RunPointer
  ): Either[StorageError, Option[RunPointer]] =
    val (op, text, params) = expected match
      case None => ("PointerCreate", NeptuneStatements.PointerCreate, pointerParams(next))
      case Some(e) =>
        val withExpected = pointerParams(next)
        withExpected("expectedGeneration") = ujson.Num(e.generation.toDouble)
        ("PointerAdvance", NeptuneStatements.PointerAdvance, withExpected)
    jsonRows(op, text, Some(params)).flatMap(ResultDecoder.currentRun)

  def advancePointer(
      wanted: GraphScope,
      expected: Option[RunPointer],
      next: RunPointer
  ): Either[StorageError, PointerStep] =
    guarded(wanted).flatMap { _ =>
      def stale(stored: Option[RunPointer]): Either[StorageError, PointerStep] =
        Left(
          StorageError.StaleState(
            "neptune run pointer",
            expected.fold("no pointer")(_.describe),
            stored.fold("no pointer")(_.describe)
          )
        )
      // The re-assert branch (`expected == next`) is not reached by the loader since D-35 m1, but it
      // is part of the port's documented behaviour and its contract case; here it is a read only.
      if expected.contains(next) then
        currentPointer.flatMap(p =>
          if p == expected then Right(PointerStep.AlreadyCurrent) else stale(p)
        )
      else if next.generation != expected.fold(1L)(_.generation + 1) then
        Left(
          StorageError.InvalidArgument(
            s"the next pointer generation ${next.generation} must follow the expected " +
              expected.fold("no pointer")(_.describe)
          )
        )
      else
        currentPointer.flatMap {
          // the retry of a write whose acknowledgement was lost: generation and token are ours
          case Some(stored) if stored == next => Right(PointerStep.AlreadyCurrent)
          case stored if stored.map(_.generation) != expected.map(_.generation) => stale(stored)
          case _ =>
            writePointer(expected, next).flatMap {
              case Some(p) if p == next => Right(PointerStep.Advanced)
              case _ =>
                // lost the race (no row, or another pointer): classify from the stored pointer
                currentPointer.flatMap {
                  case Some(stored) if stored == next => Right(PointerStep.AlreadyCurrent)
                  case stored => stale(stored)
                }
            }
        }
    }

  // ------------------------------------------------------------------ inventory

  private def invalid(what: String, problem: String): StorageError =
    StorageError.Invalid(what, Vector(problem))

  private def field(row: Document, name: String): Option[Document] =
    Option(row).filter(_.isMap).flatMap(r => Option(r.asMap.get(name)))

  private def strField(row: Document, name: String): Either[StorageError, String] =
    field(row, name).filter(_.isString).map(_.asString).toRight(
      invalid("neptune inventory row", s"$name is missing or not a string")
    )

  private def propsOf(
      row: Document,
      id: String
  ): Either[StorageError, SortedMap[String, PropValue]] =
    field(row, "props").filter(_.isMap) match
      case None => Left(invalid("neptune inventory row", "props is missing or not a map"))
      case Some(p) =>
        val entries = p.asMap.asScala.toVector.sortBy(_._1).map((k, v) =>
          NeptuneTranslation.propValue(v).map(k -> _).toRight(k)
        )
        entries.collectFirst { case Left(k) => k } match
          case Some(k) =>
            Left(
              StorageError.IntegrityFailure(
                s"property ${show(k)} of ${show(id)} holds a value type outside the model"
              )
            )
          case None => GraphProps.of(entries.collect { case Right(e) => e })

  /** `None` for a control node (the scope claim or the run pointer). */
  private def nodeOf(row: Document): Either[StorageError, Option[(String, InventoryNode)]] =
    for
      id <- strField(row, "id")
      labels <- field(row, "labels").filter(_.isList).map(
        _.asList.asScala.toVector.map(l => if l.isString then l.asString else "")
      ).toRight(invalid("neptune inventory row", "labels is missing or not a list"))
      out <-
        if labels.exists(NeptuneStatements.ControlLabels.contains) then Right(None)
        else
          labels match
            case Vector(label) =>
              NodeType.values.find(_.wire == label) match
                case None =>
                  Left(
                    StorageError.IntegrityFailure(
                      s"node ${show(id)} has a label outside the graph model"
                    )
                  )
                case Some(nt) =>
                  propsOf(row, id).map { props =>
                    val hashes = GraphProps.hashes(props)
                    Some(id -> InventoryNode(nt, NodeHash.of(nt, id, hashes), Some(hashes)))
                  }
            case _ =>
              Left(StorageError.IntegrityFailure(s"node ${show(id)} must have exactly one label"))
    yield out

  private def edgeOf(row: Document): Either[StorageError, (String, InventoryEdge)] =
    for
      id <- strField(row, "id")
      tp <- strField(row, "type")
      from <- strField(row, "fromId")
      to <- strField(row, "toId")
      et <- EdgeType.values.find(_.wire == tp).toRight(
        StorageError.IntegrityFailure(
          s"relationship ${show(id)} has a type outside the graph model"
        )
      )
      props <- propsOf(row, id)
    yield
      val hashes = GraphProps.hashes(props)
      id -> InventoryEdge(et, from, to, EdgeHash.of(et, id, from, to, hashes), Some(hashes))

  /** Pages of at most `pageSize` rows by ascending ID, until a short page. */
  private def pages(
      op: String,
      text: String
  ): Either[StorageError, Vector[Document]] =
    @tailrec
    def go(after: String, acc: Vector[Document]): Either[StorageError, Vector[Document]] =
      docRows(
        op,
        text,
        ujson.Obj("after" -> after, "pageSize" -> ujson.Num(pageSize.toDouble))
      ) match
        case Left(e) => Left(e)
        case Right(rows) =>
          val all = acc ++ rows
          if all.size > maxInventoryRows then
            Left(StorageError.TooLarge(
              "graph inventory rows",
              all.size.toLong,
              maxInventoryRows.toLong
            ))
          else if rows.size < pageSize then Right(all)
          else
            strField(rows.last, "id") match
              case Left(e) => Left(e)
              case Right(last) =>
                if last <= after then
                  Left(invalid("neptune inventory page", "IDs are not in ascending order"))
                else go(last, all)
    go("", Vector.empty)

  def inventory: Either[StorageError, GraphInventory] =
    for
      nodeRows <- pages("InventoryNodes", NeptuneStatements.NodePage)
      nodes <- sequence(nodeRows.map(nodeOf)).map(_.flatten)
      edgeRows <- pages("InventoryRelationships", NeptuneStatements.EdgePage)
      edges <- sequence(edgeRows.map(edgeOf))
    yield GraphInventory(nodes.toMap, edges.toMap)

  private def sequence[A](xs: Vector[Either[StorageError, A]]): Either[StorageError, Vector[A]] =
    xs.foldLeft[Either[StorageError, Vector[A]]](Right(Vector.empty))((acc, x) =>
      acc.flatMap(v => x.map(v :+ _))
    )

  // ------------------------------------------------------------------ upsert

  private def lookup[A](
      op: String,
      text: String,
      ids: Vector[String],
      decode: Document => Either[StorageError, Option[(String, A)]]
  ): Either[StorageError, Map[String, A]] =
    sequence(ids.grouped(LookupChunk).toVector.map { chunk =>
      docRows(op, text, ujson.Obj("ids" -> ujson.Arr.from(chunk.map(ujson.Str(_)))))
        .flatMap(rows => sequence(rows.map(decode)))
    }).map(_.flatten.flatten.toMap)

  private def lookupNodes(ids: Vector[String]): Either[StorageError, Map[String, InventoryNode]] =
    lookup("LookupNodes", NeptuneStatements.NodeLookup, ids, nodeOf)

  private def lookupEdges(ids: Vector[String]): Either[StorageError, Map[String, InventoryEdge]] =
    lookup("LookupRelationships", NeptuneStatements.EdgeLookup, ids, d => edgeOf(d).map(Some(_)))

  def upsert(wanted: GraphScope, batch: GraphWriteBatch): Either[StorageError, GraphWriteResult] =
    for
      _ <- guarded(wanted)
      _ <- checkShape(batch)
      heldNodes <-
        if verify then lookupNodes(batch.nodes.map(_.id))
        else Right(Map.empty[String, InventoryNode])
      heldEdges <-
        if verify then lookupEdges(batch.edges.map(_.id))
        else Right(Map.empty[String, InventoryEdge])
      _ <- checkClashes(batch, heldNodes, heldEdges)
      _ <- if verify then checkEndpoints(batch) else Right(())
      changed = GraphWriteBatch(
        batch.nodes.filterNot(n => heldNodes.get(n.id).exists(_.covers(n))),
        batch.edges.filterNot(e => heldEdges.get(e.id).exists(_.covers(e)))
      )
      result <-
        if changed.isEmpty then Right(GraphWriteResult.Zero)
        else
          bulkLoad(changed).map(_ =>
            GraphWriteResult(
              changed.nodes.count(n => !heldNodes.contains(n.id)),
              changed.nodes.count(n => heldNodes.contains(n.id)),
              changed.edges.count(e => !heldEdges.contains(e.id)),
              changed.edges.count(e => heldEdges.contains(e.id))
            )
          )
    yield result

  private def checkShape(batch: GraphWriteBatch): Either[StorageError, Unit] =
    val nodeIds = batch.nodes.map(_.id)
    val edgeIds = batch.edges.map(_.id)
    if batch.size > limits.maxBatchRecords then
      Left(
        StorageError.TooLarge(
          "graph batch records",
          batch.size.toLong,
          limits.maxBatchRecords.toLong
        )
      )
    else if nodeIds.distinct.size != nodeIds.size || edgeIds.distinct.size != edgeIds.size then
      Left(StorageError.InvalidArgument("a graph batch may not repeat an ID"))
    else Right(())

  private def checkClashes(
      batch: GraphWriteBatch,
      nodes: Map[String, InventoryNode],
      edges: Map[String, InventoryEdge]
  ): Either[StorageError, Unit] =
    batch.nodes.collectFirst { case n if nodes.get(n.id).exists(_.nodeType != n.nodeType) => n }
      .map(n =>
        Left(StorageError.IntegrityFailure(s"node ${show(n.id)} already exists with another type"))
      )
      .orElse(
        batch.edges.collectFirst {
          case e
              if edges.get(e.id).exists(o =>
                o.edgeType != e.edgeType || o.fromId != e.fromId || o.toId != e.toId
              ) => e
        }.map(e =>
          Left(
            StorageError.IntegrityFailure(
              s"relationship ${show(e.id)} already exists with another type or endpoint"
            )
          )
        )
      )
      .getOrElse(Right(()))

  /** Every endpoint is a node of the batch or a node the graph already holds. */
  private def checkEndpoints(batch: GraphWriteBatch): Either[StorageError, Unit] =
    val inBatch = batch.nodes.map(_.id).toSet
    val outside =
      batch.edges.flatMap(e => Vector(e.fromId, e.toId)).distinct.filterNot(inBatch.contains)
    if outside.isEmpty then Right(())
    else
      lookupNodes(outside).flatMap { found =>
        batch.edges.collectFirst {
          case e
              if !(inBatch.contains(e.fromId) || found.contains(e.fromId)) ||
                !(inBatch.contains(e.toId) || found.contains(e.toId)) => e
        } match
          case Some(e) =>
            Left(
              StorageError.IntegrityFailure(
                s"relationship ${show(e.id)} has an endpoint that is not a node"
              )
            )
          case None => Right(())
      }

  // ------------------------------------------------------------------ bulk load

  /** A name for the batch that depends only on its content: the same records stage to the same
    * files, so a retry re-puts identical bytes (`Unchanged`) and never different ones under the
    * same key.
    */
  private def batchId(batch: GraphWriteBatch): String =
    val lines = batch.nodes.map("n " + _.contentHash).sorted ++
      batch.edges.map("e " + _.contentHash).sorted
    ObjectHash.ofText(lines.mkString("\n")).stripPrefix("sha256:").take(32)

  private def bulkLoad(changed: GraphWriteBatch): Either[StorageError, Unit] =
    val id = batchId(changed)
    val location = S3Location(
      staging.prefix.bucket,
      if staging.prefix.prefix.isEmpty then id else s"${staging.prefix.prefix}/$id"
    )
    val started = nanoClock()
    val polls = Array(0)
    val loadIdSeen = new java.util.concurrent.atomic.AtomicReference[String]("")
    // the wait bound grows with the job: base + seconds per 1,000 records (GraphLoadTuning)
    val policy = tuning.fold(poll) { t =>
      if poll.intervalMillis > 0 then poll.copy(maxPolls = t.maxPollsFor(changed.size)) else poll
    }
    val rowsPerFile = tuning.fold(BulkLoadPlan.DefaultRowsPerFile)(_.rowsPerFile)
    val parallelism = tuning.fold(BulkLoadPlan.DefaultParallelism)(_.parallelism.wire)
    val result =
      for
        plan <- BulkLoadPlan.of(id, location.uri + "/", changed, rowsPerFile, parallelism)
        _ <- sequence(plan.files.map(f =>
          location.child(f.relativeKey).flatMap(ref =>
            staging.store.putIfAbsent(ref, f.bytes, "text/csv", Map.empty).map(_ => ())
          )
        ))
        loadId <- startLoad(plan.request)
        _ = loadIdSeen.set(loadId)
        _ <- await(loadId, policy, polls)
      yield ()
    // told once per job, whatever the outcome; an observer fault never changes the load result
    try
      staging.observer.jobFinished(
        LoadJobStat(
          id,
          loadIdSeen.get,
          changed.nodes.groupBy(_.nodeType.wire).view.mapValues(_.size).toMap,
          changed.edges.groupBy(_.edgeType.wire).view.mapValues(_.size).toMap,
          polls(0),
          (nanoClock() - started) / 1000000L,
          result.fold(e => "failed: " + e.getClass.getSimpleName, _ => LoadJobStat.Completed)
        )
      )
    catch case NonFatal(_) => ()
    result

  private def startLoad(request: BulkLoadRequest): Either[StorageError, String] =
    try
      val response = wire.startLoaderJob(
        NeptuneTranslation.startLoaderRequest(request, bulkLoadRole.reference, region)
      )
      Option(response.payload())
        .flatMap(p => Option(p.get("loadId")))
        .filter(_.nonEmpty)
        .toRight(invalid("neptune loader start", "the response carries no loadId"))
    catch case NonFatal(e) => Left(NeptuneFailures.failure("StartLoaderJob", e))

  private def status(loadId: String): Either[StorageError, String] =
    try
      val response = wire.getLoaderJobStatus(NeptuneTranslation.statusRequest(loadId))
      NeptuneTranslation.statusOf(response.payload())
    catch case NonFatal(e) => Left(NeptuneFailures.failure("GetLoaderJobStatus", e))

  /** Polls until the job ends, at most `poll.maxPolls` reads. */
  private def await(
      loadId: String,
      poll: LoadPollPolicy,
      reads: Array[Int]
  ): Either[StorageError, Unit] =
    @tailrec
    def go(n: Int, failures: Int): Either[StorageError, Unit] =
      reads(0) = n
      status(loadId) match
        case Left(e) =>
          if e.transient && failures + 1 < StatusReadFailures && n < poll.maxPolls then
            poll.sleep(poll.intervalMillis)
            go(n + 1, failures + 1)
          else
            // The job is already started: report non-transient so no retry layer starts another.
            Left(
              StorageError.IntegrityFailure(
                s"neptune bulk load ${show(loadId)} status could not be read after $n " +
                  "status reads; not retried, check the job before loading again"
              )
            )
        case Right(s) =>
          NeptuneTranslation.classify(s) match
            case NeptuneTranslation.LoadState.Done => Right(())
            case NeptuneTranslation.LoadState.Running =>
              if n >= poll.maxPolls then
                Left(
                  StorageError.IntegrityFailure(
                    s"neptune bulk load ${show(loadId)} is still running after ${poll.maxPolls} " +
                      "status reads; not retried, check the job before loading again"
                  )
                )
              else
                poll.sleep(poll.intervalMillis)
                go(n + 1, 0)
            case NeptuneTranslation.LoadState.Retry(st) =>
              Left(
                StorageError.Transient(
                  s"neptune bulk load ${show(loadId)} ended with ${NeptuneTranslation.shown(st)}"
                )
              )
            case NeptuneTranslation.LoadState.Failed(st, denied) =>
              val text =
                s"neptune bulk load ${show(loadId)} ended with ${NeptuneTranslation.shown(st)}"
              Left(
                if denied then StorageError.InvalidArgument(text + " (access denied; permanent)")
                else StorageError.IntegrityFailure(text)
              )
    go(1, 0)
