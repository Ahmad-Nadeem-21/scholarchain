package scholarchain.rag.embedding

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

import scholarchain.core.modelcall.{
  EmbeddingModelIdentity,
  ModelCallError,
  ModelCallLimits,
  TextEmbedder
}

/** TEST SCOPE ONLY (Phase 9 step 9c, Phase 8 backlog m1). This fake lives in `modules/rag/src/test`
  * so no production wiring can construct it: the rag main jar has no such class, and
  * `HashingEmbedderFenceSpec` fails if a class of this name appears in the main output. A fake
  * detector can therefore look for the class name in the main classes directory or jar.
  *
  * A deterministic, similarity-preserving fake embedder for tests (no network, no clock). The core
  * fake derives vectors from SHA-256 of the whole text, so similar texts get unrelated vectors;
  * this one keeps similarity: texts that share words share vector mass.
  *
  * Method: feature hashing. The text is NFKC-normalized and lower-cased and split into word tokens
  * (letters and digits). Features are the unigrams (weight 1) and the adjacent bigrams (weight
  * `bigramWeight`). A feature counted `n` times has weight `w * (1 + ln n)`. Each feature is hashed
  * (SHA-256 over model ID, model version and the feature) into one of `dimension` buckets with a
  * sign, and the vector is L2-normalized. Tokens in `ignoredTokens` are dropped before features are
  * made.
  *
  * Like the core fake, another model ID or version gives other vectors (the hash seed contains
  * both), and the text bounds of `limits` apply: an empty text, a text with no token, or a text
  * longer than `limits.maxEmbeddingChars` is `InvalidInput`.
  */
final class HashingTextEmbedder(
    val model: EmbeddingModelIdentity,
    val limits: ModelCallLimits = ModelCallLimits.ForTests,
    val bigramWeight: Double = 0.5,
    val ignoredTokens: Set[String] = Set.empty
) extends TextEmbedder:
  require(bigramWeight >= 0.0, "bigramWeight must not be negative")

  def embed(text: String): Either[ModelCallError, Vector[Float]] =
    if text == null || text.isEmpty then
      Left(ModelCallError.InvalidInput("text to embed is empty"))
    else if text.length > limits.maxEmbeddingChars then
      Left(
        ModelCallError.InvalidInput(
          s"text has ${text.length} characters, the limit is ${limits.maxEmbeddingChars}"
        )
      )
    else
      val tokens = HashingTextEmbedder.tokens(text).filterNot(ignoredTokens)
      if tokens.isEmpty then Left(ModelCallError.InvalidInput("text has no token to embed"))
      else vectorFor(tokens)

  private def vectorFor(tokens: Vector[String]): Either[ModelCallError, Vector[Float]] =
    val counts = scala.collection.mutable.LinkedHashMap.empty[(String, Double), Int]
    tokens.foreach(t => counts.update((t, 1.0), counts.getOrElse((t, 1.0), 0) + 1))
    if bigramWeight > 0.0 then
      tokens.sliding(2).foreach {
        case Vector(a, b) =>
          val key = (s"$a $b", bigramWeight)
          counts.update(key, counts.getOrElse(key, 0) + 1)
        case _ => ()
      }
    val acc = new Array[Double](model.dimension)
    counts.foreach { case ((feature, weight), n) =>
      val (bucket, sign) = place(feature)
      acc(bucket) += sign * weight * (1.0 + math.log(n.toDouble))
    }
    val norm = math.sqrt(acc.iterator.map(x => x * x).sum)
    if norm == 0.0 then Left(ModelCallError.InvalidInput("the features of the text cancel out"))
    else Right(acc.iterator.map(x => (x / norm).toFloat).toVector)

  private def place(feature: String): (Int, Double) =
    val md = MessageDigest.getInstance("SHA-256")
    val digest = md.digest(s"${model.modelId}|${model.modelVersion}|$feature".getBytes(UTF_8))
    val bucket = Math.floorMod(ByteBuffer.wrap(digest, 0, 8).getLong, model.dimension.toLong).toInt
    val sign = if (digest(8) & 1) == 0 then 1.0 else -1.0
    (bucket, sign)

object HashingTextEmbedder:
  /** Word tokens: NFKC, lower case (root locale), maximal runs of letters and digits. */
  def tokens(text: String): Vector[String] =
    Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
      .split("[^\\p{L}\\p{N}]+").iterator.filter(_.nonEmpty).toVector
