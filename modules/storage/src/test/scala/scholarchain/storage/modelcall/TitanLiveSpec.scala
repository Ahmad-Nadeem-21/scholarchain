package scholarchain.storage.modelcall

import org.scalatest.exceptions.TestCanceledException

import scholarchain.core.config.AwsSettings
import scholarchain.core.model.EmbeddingDistanceMetric
import scholarchain.core.modelcall.{EmbeddingModelIdentity, TextEmbedder}
import scholarchain.storage.aws.LiveAwsConfig
import scholarchain.storage.contract.{
  Capability,
  EmbedderHarness,
  RequiresAws,
  TextEmbedderContract
}

/** The text embedder contract run against the REAL Titan embedder ([[TitanTextEmbedder]]) through
  * Bedrock `InvokeModel`.
  *
  * It is tagged `scholarchain.RequiresAws` (excluded by `sbt check`) and refuses to run unless
  * `SCHOLARCHAIN_LIVE_TITAN=1` and the Region, `SCHOLARCHAIN_EMBEDDING_MODEL_ID`,
  * `SCHOLARCHAIN_EMBEDDING_MODEL_VERSION` and `SCHOLARCHAIN_EMBEDDING_DIMENSION` come from the
  * environment ([[LiveAwsConfig.titan]]). It is NOT run by the work order that wrote it. A human
  * enables it for a bounded dev run:
  * {{{
  * export SCHOLARCHAIN_LIVE_TITAN=1 SCHOLARCHAIN_AWS_REGION=&lt;region&gt;
  * export SCHOLARCHAIN_EMBEDDING_MODEL_ID=amazon.titan-embed-text-v2:0
  * export SCHOLARCHAIN_EMBEDDING_MODEL_VERSION=&lt;version&gt; SCHOLARCHAIN_EMBEDDING_DIMENSION=1024
  * sbt 'set storage / Test / testOptions := Seq(Tests.Argument(TestFrameworks.ScalaTest, "-n", "scholarchain.RequiresAws", "-oD"))' "storage/testOnly *TitanLiveSpec"
  * }}}
  *
  * Cost: a handful of short texts, so a few dozen input tokens in all. It writes nothing. The cases
  * that need injected faults are not declared (`FaultInjection` is missing), so they are listed as
  * not run.
  */
class TitanLiveSpec extends TextEmbedderContract:
  override def contractTags: Seq[org.scalatest.Tag] = Seq(RequiresAws)

  override def capabilities: Set[Capability] = Set.empty

  protected def newHarness(): EmbedderHarness =
    val c = LiveAwsConfig.titan(sys.env.get).fold(
      p => throw new TestCanceledException("live Titan spec not run: " + p.mkString("; "), 0),
      identity
    )
    val model = EmbeddingModelIdentity
      .of(c.modelId, c.modelVersion, c.dimension, EmbeddingDistanceMetric.Cosine)
      .fold(p => throw new TestCanceledException(p.mkString("; "), 0), identity)
    val e = TitanTextEmbedder
      .fromConfig(AwsSettings(c.region, ""), model, c.timeoutMs)
      .fold(p => throw new TestCanceledException(p.mkString("; "), 0), identity)
    new EmbedderHarness:
      val embedder: TextEmbedder = e
      override def cleanup(): Unit = e.close()
