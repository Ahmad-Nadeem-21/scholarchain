package scholarchain.storage.aws

import scholarchain.storage.s3.ObjectStoreRules
import scholarchain.storage.vectors.VectorNaming

/** The opt-in and the settings of the live S3 and S3 Vectors specs, read from environment variables
  * passed in as a function so the rules can be tested without an environment.
  *
  * Nothing is hardcoded and nothing runs by default. Each spec has its own opt-in, which must be
  * exactly `1`; the Region is `SCHOLARCHAIN_AWS_REGION` (the core configuration key); the bucket
  * name comes from the environment and must contain `test`, so that a typo can never point the spec
  * at a real data bucket. The buckets and indexes are provisioned by infra-engineer (Terraform);
  * these specs never create, alter or delete a bucket, an index or an object. Credentials come from
  * the default provider chain, not from a variable.
  */
object LiveAwsConfig:
  val Region = "SCHOLARCHAIN_AWS_REGION"

  val S3OptIn = "SCHOLARCHAIN_LIVE_S3"
  val S3Bucket = "SCHOLARCHAIN_LIVE_S3_BUCKET"
  val S3TimeoutMs = "SCHOLARCHAIN_LIVE_S3_TIMEOUT_MS"

  val VectorsOptIn = "SCHOLARCHAIN_LIVE_VECTORS"
  val VectorsBucket = "SCHOLARCHAIN_LIVE_VECTORS_BUCKET"
  val VectorsTimeoutMs = "SCHOLARCHAIN_LIVE_VECTORS_TIMEOUT_MS"
  val VectorsCostly = "SCHOLARCHAIN_LIVE_VECTORS_COSTLY"

  final case class Config(region: String, bucket: String, timeoutMs: Int)

  // ---- Neptune (A4). The endpoint is the core variable `SCHOLARCHAIN_NEPTUNE_ENDPOINT`.
  val NeptuneOptIn = "SCHOLARCHAIN_LIVE_NEPTUNE"
  val NeptuneEndpoint = "SCHOLARCHAIN_NEPTUNE_ENDPOINT"
  val NeptuneStaging = "SCHOLARCHAIN_LIVE_NEPTUNE_STAGING_URI"
  val NeptuneBulkRole = "SCHOLARCHAIN_LIVE_NEPTUNE_BULK_ROLE_ARN"
  val NeptuneFresh = "SCHOLARCHAIN_LIVE_NEPTUNE_FRESH"
  val NeptuneTimeoutMs = "SCHOLARCHAIN_LIVE_NEPTUNE_TIMEOUT_MS"

  /** @param endpoint
    *   the test cluster (its host name contains `test`)
    * @param staging
    *   an S3 prefix in a bucket whose name contains `test`, readable by the cluster's bulk-load
    *   role
    * @param bulkRole
    *   the IAM role associated with the cluster that reads `staging`
    */
  final case class NeptuneConfig(
      region: String,
      endpoint: scholarchain.storage.neptune.GraphEndpoint,
      staging: scholarchain.storage.s3.S3Location,
      bulkRole: scholarchain.storage.neptune.CredentialRef,
      timeoutMs: Int
  )

  def neptuneEnabled(env: String => Option[String]): Boolean = env(NeptuneOptIn).contains("1")

  /** Neptune: a PRE-PROVISIONED, EMPTY test cluster (the write port has no reset, law 10), declared
    * fresh by the operator with `SCHOLARCHAIN_LIVE_NEPTUNE_FRESH=1`. The endpoint host and the
    * staging bucket must contain `test`, so a typo can never point the spec at a real graph.
    */
  def neptune(env: String => Option[String]): Either[Vector[String], NeptuneConfig] =
    if !env(NeptuneOptIn).contains("1") then
      Left(Vector(s"$NeptuneOptIn is not set to 1: the live spec is opt-in"))
    else
      def required(name: String): Either[String, String] =
        env(name).map(_.trim).filter(_.nonEmpty).toRight(s"$name is not set")
      val region = required(Region)
      val endpoint = required(NeptuneEndpoint).flatMap { e =>
        scholarchain.storage.neptune.GraphEndpoint.parse(e).left.map(_.message).flatMap(g =>
          Either.cond(
            g.host.contains("test"),
            g,
            s"$NeptuneEndpoint must name a host containing 'test'"
          )
        )
      }
      val staging = required(NeptuneStaging).flatMap { u =>
        scholarchain.storage.s3.S3Location.parse(u).left.map(_.message).flatMap(l =>
          Either.cond(
            l.bucket.toLowerCase.contains("test"),
            l,
            s"$NeptuneStaging must be in a bucket whose name contains 'test'"
          )
        )
      }
      val role = required(NeptuneBulkRole).flatMap { a =>
        scholarchain.storage.neptune.CredentialRef.parse(a).left.map(_.message).flatMap(r =>
          Either.cond(a.contains(":role/"), r, s"$NeptuneBulkRole must be an IAM role ARN")
        )
      }
      val fresh = Either.cond(
        env(NeptuneFresh).contains("1"),
        (),
        s"$NeptuneFresh is not 1: the cluster must be declared empty and dedicated to this spec"
      )
      val timeout: Either[String, Int] = env(NeptuneTimeoutMs) match
        case None => Right(30000)
        case Some(t) =>
          t.trim.toIntOption
            .filter(n =>
              n >= AwsClientOptions.MinCallTimeoutMs && n <= AwsClientOptions.MaxCallTimeoutMs
            )
            .toRight(s"$NeptuneTimeoutMs must be a whole number in [100, 600000]")
      val problems =
        Vector(region, endpoint, staging, role, fresh, timeout).collect { case Left(p) => p }
      if problems.nonEmpty then Left(problems)
      else
        Right(
          NeptuneConfig(
            region.toOption.get,
            endpoint.toOption.get,
            staging.toOption.get,
            role.toOption.get,
            timeout.toOption.get
          )
        )

  // ---- SQS, Titan and Secrets Manager (A5).
  val SqsOptIn = "SCHOLARCHAIN_LIVE_SQS"
  val SqsQueueUrls = "SCHOLARCHAIN_LIVE_SQS_QUEUE_URLS"
  val SqsDeadUrl = "SCHOLARCHAIN_LIVE_SQS_DLQ_URL"
  val SqsTimeoutMs = "SCHOLARCHAIN_LIVE_SQS_TIMEOUT_MS"

  val TitanOptIn = "SCHOLARCHAIN_LIVE_TITAN"
  val TitanTimeoutMs = "SCHOLARCHAIN_LIVE_TITAN_TIMEOUT_MS"
  val EmbeddingModelId = "SCHOLARCHAIN_EMBEDDING_MODEL_ID"
  val EmbeddingModelVersion = "SCHOLARCHAIN_EMBEDDING_MODEL_VERSION"
  val EmbeddingDimension = "SCHOLARCHAIN_EMBEDDING_DIMENSION"

  val SecretsOptIn = "SCHOLARCHAIN_LIVE_SECRETS"
  val SecretsArn = "SCHOLARCHAIN_LIVE_SECRETS_ARN"
  val SecretsTimeoutMs = "SCHOLARCHAIN_LIVE_SECRETS_TIMEOUT_MS"

  def sqsEnabled(env: String => Option[String]): Boolean = env(SqsOptIn).contains("1")
  def titanEnabled(env: String => Option[String]): Boolean = env(TitanOptIn).contains("1")
  def secretsEnabled(env: String => Option[String]): Boolean = env(SecretsOptIn).contains("1")

  private def timeoutOf(env: String => Option[String], name: String): Either[String, Int] =
    env(name) match
      case None => Right(30000)
      case Some(t) =>
        t.trim.toIntOption
          .filter(n =>
            n >= AwsClientOptions.MinCallTimeoutMs && n <= AwsClientOptions.MaxCallTimeoutMs
          )
          .toRight(s"$name must be a whole number in [100, 600000]")

  private def requiredOf(env: String => Option[String], name: String): Either[String, String] =
    env(name).map(_.trim).filter(_.nonEmpty).toRight(s"$name is not set")

  /** @param queueUrls
    *   dedicated scratch queues, one per contract case (the port has no purge, law 10), each with
    *   `test` in its name, visibility timeout 30 s and a redrive policy of maxReceiveCount 3
    * @param deadUrl
    *   the dead-letter queue to count and read, if the role may
    */
  final case class SqsConfig(
      region: String,
      queueUrls: Vector[String],
      deadUrl: Option[String],
      timeoutMs: Int
  )

  def sqs(env: String => Option[String]): Either[Vector[String], SqsConfig] =
    if !env(SqsOptIn).contains("1") then
      Left(Vector(s"$SqsOptIn is not set to 1: the live spec is opt-in"))
    else
      val region = requiredOf(env, Region)
      val urls = requiredOf(env, SqsQueueUrls).flatMap { s =>
        val all = s.split(",").map(_.trim).filter(_.nonEmpty).toVector
        if all.isEmpty then Left(s"$SqsQueueUrls lists no queue")
        else if all.exists(u => !SqsAdapters.queueName(u).toLowerCase.contains("test")) then
          Left(
            s"$SqsQueueUrls: every queue must be a standard SQS queue URL with 'test' in its name"
          )
        else Right(all)
      }
      val dead = env(SqsDeadUrl).map(_.trim).filter(_.nonEmpty) match
        case Some(u) if !SqsAdapters.queueName(u).toLowerCase.contains("test") =>
          Left(s"$SqsDeadUrl must be a standard SQS queue URL with 'test' in its name")
        case other => Right(other)
      val timeout = timeoutOf(env, SqsTimeoutMs)
      val problems = Vector(region, urls, dead, timeout).collect { case Left(p) => p }
      if problems.nonEmpty then Left(problems)
      else
        Right(
          SqsConfig(region.toOption.get, urls.toOption.get, dead.toOption.get, timeout.toOption.get)
        )

  /** @param modelId
    *   `models.embedding_model_id`, which must be in the Titan V2 family
    */
  final case class TitanConfig(
      region: String,
      modelId: String,
      modelVersion: String,
      dimension: Int,
      timeoutMs: Int
  )

  /** Titan: the model and the dimension come from the core variables, so the live call uses the
    * deployment's own settings; it costs a few input tokens per case.
    */
  def titan(env: String => Option[String]): Either[Vector[String], TitanConfig] =
    if !env(TitanOptIn).contains("1") then
      Left(Vector(s"$TitanOptIn is not set to 1: the live spec is opt-in"))
    else
      val region = requiredOf(env, Region)
      val model = requiredOf(env, EmbeddingModelId).flatMap(m =>
        Either.cond(
          m.startsWith(scholarchain.storage.modelcall.TitanTextEmbedder.ModelFamily),
          m,
          s"$EmbeddingModelId is not a Titan Text Embeddings V2 model ID"
        )
      )
      val version = requiredOf(env, EmbeddingModelVersion)
      val dimension = requiredOf(env, EmbeddingDimension).flatMap(
        _.toIntOption.filter(d => d >= 1 && d <= 8192).toRight(
          s"$EmbeddingDimension is not a dimension"
        )
      )
      val timeout = timeoutOf(env, TitanTimeoutMs)
      val problems = Vector(region, model, version, dimension, timeout).collect { case Left(p) =>
        p
      }
      if problems.nonEmpty then Left(problems)
      else
        Right(
          TitanConfig(
            region.toOption.get,
            model.toOption.get,
            version.toOption.get,
            dimension.toOption.get,
            timeout.toOption.get
          )
        )

  final case class SecretsConfig(region: String, arn: String, timeoutMs: Int)

  /** Secrets Manager: a scratch secret whose name contains `test`, so the API key secret can never
    * be named. The spec reads it and checks only its size and that nothing is echoed.
    */
  def secrets(env: String => Option[String]): Either[Vector[String], SecretsConfig] =
    if !env(SecretsOptIn).contains("1") then
      Left(Vector(s"$SecretsOptIn is not set to 1: the live spec is opt-in"))
    else
      val region = requiredOf(env, Region)
      val arn = requiredOf(env, SecretsArn).flatMap(a =>
        Either.cond(
          SecretsAdapters.secretName(a).toLowerCase.contains("test"),
          a,
          s"$SecretsArn must be a secret ARN with 'test' in the secret name"
        )
      )
      val timeout = timeoutOf(env, SecretsTimeoutMs)
      val problems = Vector(region, arn, timeout).collect { case Left(p) => p }
      if problems.nonEmpty then Left(problems)
      else Right(SecretsConfig(region.toOption.get, arn.toOption.get, timeout.toOption.get))

  def s3Enabled(env: String => Option[String]): Boolean = env(S3OptIn).contains("1")
  def vectorsEnabled(env: String => Option[String]): Boolean = env(VectorsOptIn).contains("1")
  def vectorsCostly(env: String => Option[String]): Boolean =
    vectorsEnabled(env) && env(VectorsCostly).contains("1")

  /** S3: an ordinary bucket (versioned or not, with its default encryption) in which the spec may
    * write objects under a unique prefix. The service-role needs `s3:GetObject`, `s3:PutObject` and
    * `s3:ListBucket` on it; it needs no delete.
    */
  def s3(env: String => Option[String]): Either[Vector[String], Config] =
    load(env, S3OptIn, S3Bucket, S3TimeoutMs, b => ObjectStoreRules.checkBucket(b).isRight)

  /** S3 Vectors: a vector bucket holding the five indexes of `(dev, bounded)`, created by Terraform
    * to `VectorIndexSpec.all(layout, Model)` (float32, dimension 8, cosine, non-filterable keys
    * `evidenceIds` and `textHash`, the four claim tags).
    */
  def vectors(env: String => Option[String]): Either[Vector[String], Config] =
    load(
      env,
      VectorsOptIn,
      VectorsBucket,
      VectorsTimeoutMs,
      b => VectorNaming.checkBucket(b).isRight
    )

  private def load(
      env: String => Option[String],
      optIn: String,
      bucketVar: String,
      timeoutVar: String,
      validName: String => Boolean
  ): Either[Vector[String], Config] =
    if !env(optIn).contains("1") then
      Left(Vector(s"$optIn is not set to 1: the live spec is opt-in"))
    else
      def required(name: String): Either[String, String] =
        env(name).map(_.trim).filter(_.nonEmpty).toRight(s"$name is not set")
      val bucket = required(bucketVar).flatMap { b =>
        if !validName(b) then Left(s"$bucketVar is not a valid bucket name")
        else Either.cond(b.toLowerCase.contains("test"), b, s"$bucketVar must contain 'test'")
      }
      val timeout: Either[String, Int] = env(timeoutVar) match
        case None => Right(30000)
        case Some(t) =>
          t.trim.toIntOption
            .filter(n =>
              n >= AwsClientOptions.MinCallTimeoutMs && n <= AwsClientOptions.MaxCallTimeoutMs
            )
            .toRight(s"$timeoutVar must be a whole number in [100, 600000]")
      val region = required(Region)
      val problems = Vector(region, bucket, timeout).collect { case Left(p) => p }
      if problems.nonEmpty then Left(problems)
      else Right(Config(region.toOption.get, bucket.toOption.get, timeout.toOption.get))
