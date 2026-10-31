package scholarchain.rag.chunking

import java.text.Normalizer

import scholarchain.core.ids.{ChunkId, ContentHash, IdSyntax}
import scholarchain.core.modelcall.ModelCallLimits

/** Why a text was not chunked. */
sealed trait ChunkingError:
  def message: String

object ChunkingError:
  /** The source licence is missing or not on the permitted list: no text is taken from it. */
  final case class LicenseNotPermitted(message: String) extends ChunkingError

  /** The entity ID, document type or text is unusable. */
  final case class InvalidInput(message: String) extends ChunkingError

  /** The text is longer than the policy accepts (`maxInputChars`) or needs more than `maxChunks`.
    */
  final case class TooLarge(message: String) extends ChunkingError

/** A versioned, bounded chunking policy for abstracts or longer text (Phase 8, D-04).
  *
  * The current corpus has no abstracts: paper documents are Spark summaries, which are never
  * chunked. The policy is defined and tested here so that permitted abstract text can be chunked
  * deterministically later, without a format change. `of` validates caller-supplied sizes;
  * [[ChunkingPolicy.defaultV1]] builds the code-constant policy `rag-chunking-v1` (decision D-05
  * item 3; promotion to core config is backlog).
  *
  * @param version
  *   policy version token (`rag-chunking-v1`, ...). It fills the source-version slot of core
  *   ChunkId, so a new policy version re-keys every chunk.
  * @param maxChars
  *   longest chunk, in UTF-16 code units of the normalized text (never above the embedding limit)
  * @param overlapChars
  *   how far the next chunk reaches back into the previous one, in the same unit; strictly less
  *   than half of `maxChars`, so every chunk advances
  * @param maxChunks
  *   most chunks one text may produce
  * @param maxInputChars
  *   longest normalized text accepted
  */
final case class ChunkingPolicy private (
    version: String,
    maxChars: Int,
    overlapChars: Int,
    maxChunks: Int,
    maxInputChars: Int
)

object ChunkingPolicy:
  // Code constants for now (Phase 7 n3 precedent, decision D-05 item 3). Backlog: promote them to
  // core configuration (domain-engineer, then rag-engineer).

  /** Policy version of [[DefaultV1Values]]. A token; it re-keys every chunk if it changes. */
  val DefaultV1Version: String = "rag-chunking-v1"

  /** Longest chunk. Unit: UTF-16 code units. Why 1500: about one paragraph, well inside typical
    * embedding input limits; `of` still checks it against the model-call embedding limit. To be
    * promoted to core config (backlog D-05 item 3).
    */
  val DefaultV1MaxChars: Int = 1500

  /** Overlap between consecutive chunks. Unit: UTF-16 code units. Why 200: about 13% of a chunk, so
    * a sentence cut at a boundary reappears whole in the next chunk; below half of the chunk size,
    * as `of` requires. To be promoted to core config (backlog D-05 item 3).
    */
  val DefaultV1OverlapChars: Int = 200

  /** Most chunks one text may produce. Unit: chunks. Why 32: bounds the embedding calls and vectors
    * one text can cause; abstracts need one to three. To be promoted to core config (backlog D-05
    * item 3).
    */
  val DefaultV1MaxChunks: Int = 32

  /** Longest normalized text accepted. Unit: UTF-16 code units. Why 48000: `maxChunks` times
    * `maxChars`, the most the chunk cap could hold without overlap, so the two caps agree. To be
    * promoted to core config (backlog D-05 item 3).
    */
  val DefaultV1MaxInputChars: Int = 48000

  /** The default policy `rag-chunking-v1`, validated by [[of]] against the model-call limits (it
    * fails if `limits.maxEmbeddingChars` is below [[DefaultV1MaxChars]]). It carries no licence
    * list: permitted licences are NOT a default. They come from the dataset licence records and are
    * a required argument of [[Chunker.chunk]]; an empty set refuses every text.
    */
  def defaultV1(limits: ModelCallLimits): Either[Vector[String], ChunkingPolicy] =
    of(
      DefaultV1Version,
      DefaultV1MaxChars,
      DefaultV1OverlapChars,
      DefaultV1MaxChunks,
      DefaultV1MaxInputChars,
      limits
    )

  def of(
      version: String,
      maxChars: Int,
      overlapChars: Int,
      maxChunks: Int,
      maxInputChars: Int,
      limits: ModelCallLimits
  ): Either[Vector[String], ChunkingPolicy] =
    val problems =
      (if !IdSyntax.isVersionToken(version) then Vector(s"policy version '$version' is not a token")
       else Vector.empty) ++
        (if maxChars < 2 then Vector(s"maxChars must be at least 2, was $maxChars")
         else if maxChars > limits.maxEmbeddingChars then
           Vector(s"maxChars $maxChars exceeds the embedding limit ${limits.maxEmbeddingChars}")
         else Vector.empty) ++
        (if overlapChars < 0 || overlapChars * 2 >= maxChars then
           Vector(s"overlapChars $overlapChars must be in 0 until half of maxChars $maxChars")
         else Vector.empty) ++
        (if maxChunks < 1 then Vector(s"maxChunks must be at least 1, was $maxChunks")
         else Vector.empty) ++
        (if maxInputChars < 1 then Vector(s"maxInputChars must be at least 1, was $maxInputChars")
         else Vector.empty)
    Either.cond(
      problems.isEmpty,
      new ChunkingPolicy(version, maxChars, overlapChars, maxChunks, maxInputChars),
      problems
    )

/** One chunk. `start` and `end` are offsets into the NORMALIZED text ([[Chunker.normalize]]);
  * `text` is that substring. `chunkId` is core `ChunkId.of(entityId, policy.version, documentType,
  * Some(ordinal), textHash)`.
  */
final case class TextChunk(
    ordinal: Int,
    start: Int,
    end: Int,
    text: String,
    textHash: String,
    chunkId: String
)

object Chunker:
  /** Unicode NFC, every run of whitespace or space separators becomes one space, trimmed. */
  def normalize(text: String): String =
    Normalizer.normalize(text, Normalizer.Form.NFC).replaceAll("[\\s\\p{Z}]+", " ").trim

  /** Chunks `text` under `policy`.
    *
    * Licence gate: only text whose source licence is in `permittedLicenses` is chunked. The licence
    * must be present and an exact match; the permitted set comes from the dataset licence records
    * through configuration, never from this code.
    *
    * Algorithm (deterministic, no clock, no randomness): normalize; a chunk starts at a word start
    * (except right after a hard cut, below). A chunk ends at the last sentence end (`.`, `?` or `!`
    * followed by a space or the end) in the second half of the window `[start, start + maxChars)`;
    * else at the last space in that half; else it is cut at `maxChars` (never between the two
    * halves of a surrogate pair). The next chunk starts `overlapChars` before the cut, moved
    * forward to the next word start. The last chunk ends at the end of the text.
    */
  def chunk(
      entityId: String,
      documentType: String,
      text: String,
      licenseId: Option[String],
      permittedLicenses: Set[String],
      policy: ChunkingPolicy
  ): Either[ChunkingError, Vector[TextChunk]] =
    for
      _ <- licenseId match
        case Some(l) if permittedLicenses.contains(l) => Right(())
        case Some(l) =>
          Left(ChunkingError.LicenseNotPermitted(s"licence '$l' does not permit text chunking"))
        case None =>
          Left(ChunkingError.LicenseNotPermitted("the source licence is unknown: no text is taken"))
      _ <- Either.cond(
        IdSyntax.isNamespaced(entityId),
        (),
        ChunkingError.InvalidInput(s"malformed entity ID '$entityId'")
      )
      _ <- Either.cond(
        IdSyntax.isVersionToken(documentType),
        (),
        ChunkingError.InvalidInput(s"malformed document type '$documentType'")
      )
      norm = if text == null then "" else normalize(text)
      _ <- Either.cond(norm.nonEmpty, (), ChunkingError.InvalidInput("the text is empty"))
      _ <- Either.cond(
        norm.length <= policy.maxInputChars,
        (),
        ChunkingError.TooLarge(
          s"text has ${norm.length} characters, the limit is ${policy.maxInputChars}"
        )
      )
      spans <- spansOf(norm, policy)
      chunks <- build(entityId, documentType, norm, spans, policy)
    yield chunks

  private def spansOf(
      norm: String,
      policy: ChunkingPolicy
  ): Either[ChunkingError, Vector[(Int, Int)]] =
    val n = norm.length
    val out = Vector.newBuilder[(Int, Int)]
    var count = 0
    var start = 0
    var done = false
    while !done do
      count += 1
      if count > policy.maxChunks then
        return Left(
          ChunkingError.TooLarge(s"the text needs more than ${policy.maxChunks} chunks")
        )
      val limit = math.min(start + policy.maxChars, n)
      val end = if limit == n then n else cut(norm, start, limit, policy.maxChars)
      out += ((start, end))
      if end >= n then done = true
      else start = nextStart(norm, start, end, policy.overlapChars)
    Right(out.result())

  private def cut(norm: String, start: Int, limit: Int, maxChars: Int): Int =
    val floor = start + maxChars / 2
    val sentence =
      (limit to floor by -1).find(i =>
        i > start && ".?!".indexOf(
          norm.charAt(i - 1)
        ) >= 0 && (i == norm.length || norm.charAt(i) == ' ')
      )
    sentence.orElse((limit to floor by -1).find(i => i < norm.length && norm.charAt(i) == ' '))
      .getOrElse(
        if limit > start + 1 && Character.isHighSurrogate(norm.charAt(limit - 1)) then limit - 1
        else limit
      )

  private def nextStart(norm: String, start: Int, end: Int, overlap: Int): Int =
    var s = math.max(start + 1, end - overlap)
    while s < end && s > 0 && norm.charAt(s - 1) != ' ' do s += 1
    if s >= end then s = end
    while s < norm.length && norm.charAt(s) == ' ' do s += 1
    s

  private def build(
      entityId: String,
      documentType: String,
      norm: String,
      spans: Vector[(Int, Int)],
      policy: ChunkingPolicy
  ): Either[ChunkingError, Vector[TextChunk]] =
    val built = spans.zipWithIndex.map { case ((s, e), i) =>
      val t = norm.substring(s, e)
      val hash = ContentHash.of(t)
      ChunkId.of(entityId, policy.version, documentType, Some(i), hash)
        .left.map(m => ChunkingError.InvalidInput(m))
        .map(id => TextChunk(i, s, e, t, hash, id))
    }
    built.collectFirst { case Left(e) => e } match
      case Some(e) => Left(e)
      case None => Right(built.collect { case Right(c) => c })
end Chunker
