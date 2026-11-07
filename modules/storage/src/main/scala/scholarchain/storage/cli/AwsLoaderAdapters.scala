package scholarchain.storage.cli

import scala.collection.mutable.ArrayBuffer
import scala.util.control.NonFatal

import scholarchain.core.config.AwsSettings
import scholarchain.core.modelcall.{EmbeddingModelIdentity, TextEmbedder}
import scholarchain.storage.aws.{BulkStaging, NeptuneAdapters, S3Adapters, VectorAdapters}
import scholarchain.storage.dynamodb.{DynamoAdapters, DynamoStore}
import scholarchain.storage.modelcall.TitanTextEmbedder
import scholarchain.storage.neptune.{
  CredentialRef,
  GraphRowSource,
  GraphTarget,
  WriterGraphConnection
}
import scholarchain.storage.s3.ObjectStore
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
  * `tableReader` returns `Left`: the storage module links no Parquet reader (see
  * [[GraphRowSource]]). The graph loader, the vector loader and the summary-text step of the run
  * loader exit with [[LoaderExit.NoTableReader]] until a reader is added (a new dependency, which
  * needs human approval and build-engineer).
  */
final class AwsLoaderAdapters extends LoaderAdapters:
  private val closers = ArrayBuffer.empty[() => Unit]

  private def track[A](a: A)(release: A => Unit): A =
    synchronized { closers += (() => release(a)) }
    a

  def objects(aws: AwsSettings, callTimeoutMs: Int): Either[Vector[String], ObjectStore] =
    S3Adapters.fromConfig(aws, callTimeoutMs).map(s => track(s)(_.close()))

  def dynamo(aws: AwsSettings, callTimeoutMs: Int): Either[Vector[String], DynamoStore] =
    DynamoAdapters.fromConfig(aws, callTimeoutMs).map(s => track(s)(_.close()))

  def graph(
      aws: AwsSettings,
      connection: WriterGraphConnection,
      staging: BulkStaging,
      bulkLoadRole: CredentialRef,
      callTimeoutMs: Int
  ): Either[Vector[String], GraphTarget] =
    NeptuneAdapters
      .loader(aws, connection, staging, bulkLoadRole, callTimeoutMs)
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

  def tableReader(): Either[String, GraphRowSource] =
    Left(
      "this build links no reader for the Spark Parquet tables (no Parquet dependency); " +
        "nothing was read or written"
    )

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
