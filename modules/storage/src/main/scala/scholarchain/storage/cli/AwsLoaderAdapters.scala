package scholarchain.storage.cli

import scala.collection.mutable.ArrayBuffer
import scala.util.control.NonFatal

import scholarchain.core.config.AwsSettings
import scholarchain.core.modelcall.{EmbeddingModelIdentity, TextEmbedder}
import scholarchain.storage.StorageError
import scholarchain.storage.aws.{
  BulkStaging,
  LoadPollPolicy,
  NeptuneAdapters,
  S3Adapters,
  SqsAdapters,
  VectorAdapters
}
import scholarchain.storage.dynamodb.{DynamoAdapters, DynamoStore, RetryPolicy}
import scholarchain.storage.manifest.ManifestTable
import scholarchain.storage.tables.ParquetGraphRowSource
import scholarchain.storage.modelcall.TitanTextEmbedder
import scholarchain.storage.neptune.{
  CredentialRef,
  GraphRowSource,
  GraphTarget,
  GraphTargetLimits,
  ReadOnlyGraphConnection,
  WriterGraphConnection
}
import scholarchain.storage.neptune.read.GraphReaderParts
import scholarchain.storage.s3.{ObjectStore, S3Location}
import scholarchain.storage.vectors.WriterVectorConnection

/** The production [[LoaderAdapters]]: the real AWS adapters, built from the process's own
  * credentials (the SDK default provider chain, which on ECS is the task role). Nothing here reads
  * a secret or an environment variable, and building a client makes no call.
  *
  * The graph target is built with the cluster's bulk-load role ARN
  * (`stores.neptune_bulk_load_role_arn`,
  * [[scholarchain.core.config.ProfileSettings.neptuneBulkLoadRoleArn]]): the `StartLoaderJob`
  * request carries it, and it is distinct from the loader process role.
  *
  * `tableReader` returns a [[ParquetGraphRowSource]] over the S3 client that `objects` built (one
  * bounded retry layer, [[RetryPolicy.Default]]). It reads Spark's snappy Parquet tables through
  * the object port only, so [[LoaderExit.NoTableReader]] is not reachable in this build.
  * snappy-java extracts its native library to `java.io.tmpdir` on first use (on ECS the writable
  * `/tmp`); no system property is set here.
  */
final class AwsLoaderAdapters extends LoaderAdapters:
  private val closers = ArrayBuffer.empty[() => Unit]

  private def track[A](a: A)(release: A => Unit): A =
    synchronized { closers += (() => release(a)) }
    a

  // The S3 client built by `objects`; the table reader uses it (loaders ask for the reader before
  // the client exists, and read tables only after it was built).
  private var objectStore: Option[ObjectStore] = None

  def objects(aws: AwsSettings, callTimeoutMs: Int): Either[Vector[String], ObjectStore] =
    S3Adapters.fromConfig(aws, callTimeoutMs).map { s =>
      synchronized { objectStore = Some(s) }
      track(s)(_.close())
    }

  def dynamo(aws: AwsSettings, callTimeoutMs: Int): Either[Vector[String], DynamoStore] =
    DynamoAdapters.fromConfig(aws, callTimeoutMs).map(s => track(s)(_.close()))

  def graph(
      aws: AwsSettings,
      connection: WriterGraphConnection,
      staging: BulkStaging,
      bulkLoadRole: CredentialRef,
      callTimeoutMs: Int
  ): Either[Vector[String], GraphTarget] =
    // the tuning (Phase 15) travels in `staging`: the batch bound, and the poll interval
    val limits = staging.tuning.fold(GraphTargetLimits.Default)(t =>
      GraphTargetLimits(t.recordsPerJob)
    )
    val poll = staging.tuning.fold(LoadPollPolicy.Default)(t =>
      LoadPollPolicy(t.maxPollsFor(t.recordsPerJob), t.pollIntervalMillis, ms => Thread.sleep(ms))
    )
    NeptuneAdapters
      .loader(aws, connection, staging, bulkLoadRole, callTimeoutMs, limits, poll)
      .map(t => track(t)(_.close()))

  def vectors(
      aws: AwsSettings,
      connection: WriterVectorConnection,
      callTimeoutMs: Int
  ): Either[Vector[String], VectorWriteParts] =
    VectorAdapters
      .writeSide(aws, connection, callTimeoutMs)
      .map(s => track(s)(_.close()))
      .map(s => VectorWriteParts(s.port, s.admin))

  def embedder(
      aws: AwsSettings,
      model: EmbeddingModelIdentity,
      callTimeoutMs: Int
  ): Either[Vector[String], TextEmbedder] =
    TitanTextEmbedder.fromConfig(aws, model, callTimeoutMs).map(e => track(e)(_.close()))

  override def workQueue(
      aws: AwsSettings,
      spec: WorkQueueSpec,
      callTimeoutMs: Int
  ): Either[Vector[String], WorkQueueParts] =
    SqsAdapters
      .workQueue(
        aws,
        spec.queueUrl,
        spec.deadLetterQueueUrl,
        spec.config,
        callTimeoutMs,
        spec.waitSeconds,
        spec.malformedBackoffSeconds
      )
      .map { q =>
        track(q)(_.close())
        // one retry layer, on the queue calls only
        WorkQueueParts(SqsAdapters.retrying(q, RetryPolicy.Default), () => q.verify())
      }

  override def graphReader(
      aws: AwsSettings,
      connection: ReadOnlyGraphConnection,
      callTimeoutMs: Int
  ): Either[Vector[String], GraphReaderParts] =
    NeptuneAdapters.readerParts(aws, connection, callTimeoutMs).map { (parts, close) =>
      track(parts)(_ => close())
    }

  def tableReader(): Either[String, GraphRowSource] =
    Right(new DeferredRowSource(() => synchronized(objectStore)))

  def close(): Unit =
    val all = synchronized {
      val copy = closers.toVector
      closers.clear()
      copy
    }
    all.foreach(c =>
      try c()
      catch case NonFatal(_) => ()
    )

/** The table reader handed out before the S3 client exists. Each read uses the client the adapters
  * built by then, wrapped in one bounded retry layer; a read before any client was built is refused
  * (it cannot happen in the loader entry points, which build the client first).
  */
private[cli] final class DeferredRowSource(store: () => Option[ObjectStore]) extends GraphRowSource:
  private var cached: Option[(ObjectStore, GraphRowSource)] = None

  private def source(): Option[GraphRowSource] = synchronized {
    store().map { s =>
      cached match
        case Some((c, r)) if c eq s => r
        case _ =>
          val r = new ParquetGraphRowSource(S3Adapters.retrying(s, RetryPolicy.Default))
          cached = Some((s, r))
          r
    }
  }

  private val Unbuilt: StorageError =
    StorageError.InvalidArgument("the table reader was used before the S3 client was built")

  def rows(root: S3Location, table: ManifestTable): Either[StorageError, Vector[ujson.Obj]] =
    source() match
      case Some(r) => r.rows(root, table)
      case None => Left(Unbuilt)

  /** Streams through the Parquet reader (one part file at a time). */
  override def foreachChunk(root: S3Location, table: ManifestTable)(
      f: Vector[ujson.Obj] => Either[StorageError, Unit]
  ): Either[StorageError, Long] =
    source() match
      case Some(r) => r.foreachChunk(root, table)(f)
      case None => Left(Unbuilt)
