package scholarchain.storage.aws

import org.scalatest.funsuite.AnyFunSuite

/** The live S3 and S3 Vectors specs refuse to run without an explicit opt-in and
  * environment-supplied names. This checks the refusal rules without any environment, network or
  * credential, and that every live case carries the tag `sbt check` excludes.
  */
class LiveAwsConfigSpec extends AnyFunSuite:
  import LiveAwsConfig.*

  private def env(kvs: (String, String)*): String => Option[String] = kvs.toMap.get

  private val goodS3 = Seq(S3OptIn -> "1", Region -> "us-east-1", S3Bucket -> "sc-dev-test-scratch")
  private val goodVec =
    Seq(VectorsOptIn -> "1", Region -> "us-east-1", VectorsBucket -> "sc-dev-test-vectors")

  test("without the opt-in nothing runs, whatever else is set") {
    assert(!s3Enabled(env()) && s3(env()).isLeft && vectors(env()).isLeft)
    assert(s3(env(goodS3.filterNot(_._1 == S3OptIn)*)).isLeft)
    assert(s3(env(goodS3.map((k, v) => if k == S3OptIn then k -> "true" else k -> v)*)).isLeft)
    assert(vectors(env(goodVec.map((k, v) =>
      if k == VectorsOptIn then k -> "0" else k -> v
    )*)).isLeft)
    assert(s3(env(goodVec*)).isLeft && vectors(env(goodS3*)).isLeft, "the opt-ins are separate")
  }

  test("with the opt-in, the Region and the bucket are required and listed by name") {
    val e = s3(env(S3OptIn -> "1")).left.getOrElse(Vector.empty)
    assert(e.exists(_.contains(Region)) && e.exists(_.contains(S3Bucket)))
    assert(s3(env(goodS3*)) == Right(Config("us-east-1", "sc-dev-test-scratch", 30000)))
    assert(vectors(env(goodVec*)) == Right(Config("us-east-1", "sc-dev-test-vectors", 30000)))
  }

  test("a bucket must be valid and contain test, so a data bucket can never be named") {
    def withBucket(base: Seq[(String, String)], k: String, v: String) =
      env(base.map((a, b) => if a == k then a -> v else a -> b)*)
    assert(s3(withBucket(goodS3, S3Bucket, "scholarchain-dev-bounded-curated-123456789012")).isLeft)
    assert(s3(withBucket(goodS3, S3Bucket, "UPPER-test")).isLeft)
    assert(vectors(withBucket(goodVec, VectorsBucket, "scholarchain-dev-vectors")).isLeft)
    assert(vectors(withBucket(goodVec, VectorsBucket, "ab")).isLeft)
  }

  test("the timeout is bounded and defaults only when absent") {
    assert(s3(env((goodS3 :+ (S3TimeoutMs -> "2500"))*)).map(_.timeoutMs) == Right(2500))
    assert(s3(env((goodS3 :+ (S3TimeoutMs -> "99"))*)).isLeft)
    assert(vectors(env((goodVec :+ (VectorsTimeoutMs -> "fast"))*)).isLeft)
    assert(vectors(env((goodVec :+ (VectorsTimeoutMs -> "600001"))*)).isLeft)
  }

  test("the costly vector case needs both opt-ins") {
    assert(!vectorsCostly(env(VectorsCostly -> "1")))
    assert(vectorsCostly(env(VectorsOptIn -> "1", VectorsCostly -> "1")))
    assert(!vectorsCostly(env(VectorsOptIn -> "1")))
  }

  test(
    "every live case is tagged so that sbt check excludes it, and building a spec touches no AWS"
  ) {
    val specs = Vector(
      new S3ObjectStoreLiveSpec,
      new S3VectorsLiveSpec,
      new S3VectorsQueryLiveSpec,
      new NeptuneLiveSpec,
      new NeptuneReadLiveSpec,
      new SqsWorkQueueLiveSpec,
      new scholarchain.storage.modelcall.TitanLiveSpec,
      new SecretsLiveSpec
    )
    specs.foreach { spec =>
      val tagged = spec.tags
      assert(spec.testNames.nonEmpty, spec.getClass.getName)
      assert(
        spec.testNames.forall(n => tagged.get(n).exists(_.contains("scholarchain.RequiresAws"))),
        s"every live case of ${spec.getClass.getName} carries the tag"
      )
    }
  }

  private val goodNeptune = Seq(
    NeptuneOptIn -> "1",
    Region -> "us-east-1",
    NeptuneEndpoint -> "sc-dev-test-graph.cluster-abc.us-east-1.neptune.amazonaws.com:8182",
    NeptuneStaging -> "s3://sc-dev-test-staging/graph/bulk",
    NeptuneBulkRole -> "arn:aws:iam::123456789012:role/sc-dev-test-bulk",
    NeptuneFresh -> "1"
  )

  test("the Neptune spec needs the opt-in, a fresh declaration and test-named resources") {
    assert(neptune(env()).isLeft && !neptuneEnabled(env()))
    assert(neptune(env(goodNeptune*)).map(_.timeoutMs) == Right(30000))
    assert(neptune(env(goodNeptune*)).map(_.endpoint.port) == Right(8182))
    def without(k: String) = env(goodNeptune.filterNot(_._1 == k)*)
    goodNeptune.map(_._1).foreach(k => assert(neptune(without(k)).isLeft, k))
    def with_(k: String, v: String) =
      env(goodNeptune.map((a, b) => if a == k then a -> v else a -> b)*)
    assert(neptune(with_(NeptuneFresh, "0")).isLeft)
    assert(neptune(with_(
      NeptuneEndpoint,
      "scholarchain-dev-graph.cluster-abc.neptune.amazonaws.com"
    )).isLeft)
    assert(neptune(with_(NeptuneStaging, "s3://scholarchain-dev-curated/graph")).isLeft)
    assert(neptune(with_(
      NeptuneBulkRole,
      "arn:aws:secretsmanager:us-east-1:123456789012:secret:test-x"
    )).isLeft)
    assert(neptune(with_(NeptuneBulkRole, "AKIAEXAMPLEKEY")).isLeft)
    assert(neptune(env((goodNeptune :+ (NeptuneTimeoutMs -> "50"))*)).isLeft)
    assert(
      neptune(env((goodNeptune :+ (NeptuneTimeoutMs -> "2500"))*)).map(_.timeoutMs) == Right(2500)
    )
  }

  private val q1 = "https://sqs.us-east-1.amazonaws.com/123456789012/sc-dev-test-q1"
  private val q2 = "https://sqs.us-east-1.amazonaws.com/123456789012/sc-dev-test-q2"
  private val goodSqs =
    Seq(SqsOptIn -> "1", Region -> "us-east-1", SqsQueueUrls -> s"$q1, $q2")

  test("the SQS spec needs the opt-in, a Region and scratch queues with test in the name") {
    assert(sqs(env()).isLeft && !sqsEnabled(env()))
    assert(sqs(env(goodSqs*)).map(_.queueUrls) == Right(Vector(q1, q2)))
    assert(sqs(env(goodSqs*)).map(_.deadUrl) == Right(None))
    assert(sqs(env(goodSqs.filterNot(_._1 == SqsOptIn)*)).isLeft)
    assert(sqs(env(goodSqs.map((k, v) => if k == SqsOptIn then k -> "yes" else k -> v)*)).isLeft)
    assert(sqs(env(goodSqs.filterNot(_._1 == Region)*)).isLeft)
    assert(sqs(env(goodSqs.filterNot(_._1 == SqsQueueUrls)*)).isLeft)
    assert(sqs(env(goodSqs.map((k, v) =>
      if k == SqsQueueUrls then k -> " , " else k -> v
    )*)).isLeft)
    val data = "https://sqs.us-east-1.amazonaws.com/123456789012/scholarchain-dev-embedding-work"
    assert(sqs(env(goodSqs.map((k, v) =>
      if k == SqsQueueUrls then k -> s"$q1,$data" else k -> v
    )*)).isLeft)
    assert(sqs(env((goodSqs :+ (SqsQueueUrls -> "not a url"))*)).isLeft)
    assert(sqs(env((goodSqs :+ (SqsDeadUrl -> data))*)).isLeft)
    assert(sqs(env((goodSqs :+ (SqsDeadUrl -> q2))*)).map(_.deadUrl) == Right(Some(q2)))
    assert(sqs(env((goodSqs :+ (SqsTimeoutMs -> "5"))*)).isLeft)
    assert(sqs(env((goodSqs :+ (SqsTimeoutMs -> "2500"))*)).map(_.timeoutMs) == Right(2500))
  }

  private val goodTitan = Seq(
    TitanOptIn -> "1",
    Region -> "us-east-1",
    EmbeddingModelId -> "amazon.titan-embed-text-v2:0",
    EmbeddingModelVersion -> "2024-04",
    EmbeddingDimension -> "1024"
  )

  test(
    "the Titan spec needs the opt-in and takes the model and dimension from the core variables"
  ) {
    assert(titan(env()).isLeft && !titanEnabled(env()))
    assert(titan(env(goodTitan*)).map(c => (c.modelId, c.dimension)) ==
      Right(("amazon.titan-embed-text-v2:0", 1024)))
    goodTitan.map(_._1).foreach(k => assert(titan(env(goodTitan.filterNot(_._1 == k)*)).isLeft, k))
    def with_(k: String, v: String) =
      env(goodTitan.map((a, b) => if a == k then a -> v else a -> b)*)
    assert(titan(with_(EmbeddingModelId, "cohere.embed-english-v3")).isLeft)
    assert(titan(with_(EmbeddingDimension, "many")).isLeft)
    assert(titan(with_(EmbeddingDimension, "0")).isLeft)
    assert(titan(env((goodTitan :+ (TitanTimeoutMs -> "99999999"))*)).isLeft)
  }

  private val arn = "arn:aws:secretsmanager:us-east-1:123456789012:secret:sc-dev-test-key-AbC123"
  private val goodSecrets = Seq(SecretsOptIn -> "1", Region -> "us-east-1", SecretsArn -> arn)

  test("the Secrets spec needs the opt-in and a secret with test in its name, never the API key") {
    assert(secrets(env()).isLeft && !secretsEnabled(env()))
    assert(secrets(env(goodSecrets*)).map(_.arn) == Right(arn))
    goodSecrets.map(_._1).foreach(k =>
      assert(secrets(env(goodSecrets.filterNot(_._1 == k)*)).isLeft, k)
    )
    val real =
      "arn:aws:secretsmanager:us-east-1:123456789012:secret:scholarchain/dev/api-keys-AbC123"
    assert(secrets(env(goodSecrets.map((k, v) =>
      if k == SecretsArn then k -> real else k -> v
    )*)).isLeft)
    assert(secrets(env(goodSecrets.map((k, v) =>
      if k == SecretsArn then k -> "arn:aws:s3:::test" else k -> v
    )*)).isLeft)
  }

  test("the new opt-ins are separate from each other and from the earlier ones") {
    assert(sqs(env(goodTitan*)).isLeft && titan(env(goodSecrets*)).isLeft)
    assert(secrets(env(goodSqs*)).isLeft && s3(env(goodSqs*)).isLeft)
  }
