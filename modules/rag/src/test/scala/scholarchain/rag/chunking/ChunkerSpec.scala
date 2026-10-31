package scholarchain.rag.chunking

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{ChunkId, ContentHash}
import scholarchain.core.modelcall.ModelCallLimits

class ChunkerSpec extends AnyFunSuite:
  private val limits = ModelCallLimits.ForTests

  private def policy(
      version: String = "rag-chunking-v1",
      max: Int = 60,
      overlap: Int = 10,
      chunks: Int = 50,
      input: Int = 5000
  ): ChunkingPolicy =
    ChunkingPolicy.of(version, max, overlap, chunks, input, limits)
      .fold(p => fail(p.mkString("; ")), identity)

  private val permitted = Set("cc-by-4.0", "cc0-1.0")
  private val entity = "dblp:conf/t/W1"

  private val abstractText =
    "Graph mining finds dense subgraphs. Community detection groups researchers! " +
      "Do bridges connect them? Yes, bridges link communities across fields. " +
      "Streaming algorithms update results quickly and cheaply."

  private def run(
      text: String,
      p: ChunkingPolicy = policy(),
      license: Option[String] = Some("cc-by-4.0")
  ) =
    Chunker.chunk(entity, "abstract", text, license, permitted, p)

  private def chunks(text: String, p: ChunkingPolicy = policy()): Vector[TextChunk] =
    run(text, p).fold(e => fail(e.message), identity)

  test("licence gate: only text whose licence is on the permitted list is chunked") {
    assert(run(
      abstractText,
      license = None
    ).left.exists(_.isInstanceOf[ChunkingError.LicenseNotPermitted]))
    assert(run(abstractText, license = Some("all-rights-reserved")).left.exists(
      _.isInstanceOf[ChunkingError.LicenseNotPermitted]
    ))
    assert(run(abstractText, license = Some("CC-BY-4.0")).isLeft) // exact match only
    assert(run(abstractText, license = Some("cc0-1.0")).isRight)
    // An empty permitted set permits nothing.
    assert(Chunker.chunk(
      entity,
      "abstract",
      abstractText,
      Some("cc0-1.0"),
      Set.empty,
      policy()
    ).isLeft)
  }

  test("deterministic: same input and policy give identical chunks") {
    assert(chunks(abstractText) == chunks(abstractText))
    assert(chunks(abstractText) == chunks("  " + abstractText.replace(" ", "  ") + "\n"))
  }

  test("bounded: no chunk exceeds maxChars and the chunk count is capped") {
    val cs = chunks(abstractText)
    assert(cs.size >= 3 && cs.forall(_.text.length <= 60))
    val tight = run(abstractText, policy(chunks = 2))
    assert(tight.left.exists(_.isInstanceOf[ChunkingError.TooLarge]))
    val long = run("word " * 2000, policy(input = 5000))
    assert(long.left.exists(_.isInstanceOf[ChunkingError.TooLarge]))
  }

  test("coverage: chunks start at 0, end at the end, and overlap or touch") {
    val norm = Chunker.normalize(abstractText)
    val cs = chunks(abstractText)
    assert(cs.head.start == 0 && cs.last.end == norm.length)
    cs.sliding(2).foreach {
      case Vector(a, b) =>
        assert(b.start > a.start && b.start <= a.end + 1, (a, b))
      case _ => ()
    }
    cs.foreach(c => assert(norm.substring(c.start, c.end) == c.text))
    assert(cs.map(_.ordinal) == cs.indices.toVector)
  }

  test("boundaries: chunks end at sentence ends where one fits, and start at word starts") {
    val cs = chunks(abstractText)
    assert(cs.head.text == "Graph mining finds dense subgraphs.")
    cs.zip(cs.tail).foreach { (a, b) =>
      val norm = Chunker.normalize(abstractText)
      assert(b.start == 0 || norm.charAt(b.start - 1) == ' ', s"chunk ${b.ordinal} starts mid-word")
      assert(a.text == a.text.trim && b.text == b.text.trim)
    }
  }

  test("overlap: the next chunk reaches back into the previous one") {
    val withOverlap = chunks(abstractText, policy(overlap = 20))
    assert(withOverlap.zip(withOverlap.tail).exists((a, b) => b.start < a.end))
    val without = chunks(abstractText, policy(overlap = 0))
    assert(without.zip(without.tail).forall((a, b) => b.start >= a.end))
  }

  test("chunk IDs are core ChunkIds over entity, policy version, document type, ordinal and hash") {
    val cs = chunks(abstractText)
    cs.foreach { c =>
      assert(c.textHash == ContentHash.of(c.text))
      assert(
        ChunkId.of(entity, "rag-chunking-v1", "abstract", Some(c.ordinal), c.textHash) ==
          Right(c.chunkId)
      )
      assert(ChunkId.isValid(c.chunkId))
    }
    assert(cs.map(_.chunkId).distinct.size == cs.size)
    // A new policy version re-keys every chunk; a different entity does too.
    val v2 = chunks(abstractText, policy(version = "rag-chunking-v2"))
    assert(v2.map(_.text) == cs.map(_.text) && v2.map(
      _.chunkId
    ).toSet.intersect(cs.map(_.chunkId).toSet).isEmpty)
  }

  test("normalization: NFC, whitespace runs collapse, text is trimmed") {
    assert(Chunker.normalize("  a \t b\n\n c d  ") == "a b c d")
    assert(Chunker.normalize("é") == "é")
    assert(run("   \n\t ").left.exists(_.isInstanceOf[ChunkingError.InvalidInput]))
    assert(run(null).left.exists(_.isInstanceOf[ChunkingError.InvalidInput]))
  }

  test("a word longer than a chunk is hard-cut at maxChars; surrogate pairs are never split") {
    val long = chunks("x" * 150, policy(overlap = 0))
    assert(long.map(_.text.length) == Vector(60, 60, 30))
    val emoji = "😀" * 50 // 100 UTF-16 units, no space
    val cs = chunks(emoji, policy(max = 61, overlap = 0))
    cs.foreach { c =>
      assert(!Character.isHighSurrogate(c.text.last) && !Character.isLowSurrogate(c.text.head))
      assert(c.text.length <= 61)
    }
    assert(cs.map(_.text).mkString == emoji)
  }

  test("every window size and overlap terminates and covers the text") {
    val norm = Chunker.normalize(abstractText)
    for
      max <- 2 to 70
      overlap <- 0 until (max + 1) / 2
      if overlap * 2 < max
    do
      val cs = chunks(abstractText, policy(max = max, overlap = overlap, chunks = 5000))
      assert(cs.head.start == 0 && cs.last.end == norm.length, (max, overlap))
      assert(cs.forall(_.text.length <= max), (max, overlap))
      assert(cs.sliding(2).forall(w => w.size < 2 || w(1).start > w(0).start), (max, overlap))
  }

  test("policy validation: version, window, overlap, caps and the embedding limit") {
    def of(v: String, m: Int, o: Int, c: Int, i: Int, l: ModelCallLimits = limits) =
      ChunkingPolicy.of(v, m, o, c, i, l)
    assert(of("rag-chunking-v1", 60, 29, 1, 1).isRight)
    assert(of("rag-chunking-v1", 60, 30, 1, 1).isLeft) // overlap must be below half
    assert(of("rag-chunking-v1", 60, -1, 1, 1).isLeft)
    assert(of("rag chunking", 60, 0, 1, 1).isLeft)
    assert(of("rag-chunking-v1", 1, 0, 1, 1).isLeft)
    assert(of("rag-chunking-v1", 60, 0, 0, 1).isLeft)
    assert(of("rag-chunking-v1", 60, 0, 1, 0).isLeft)
    val small = ModelCallLimits.of(50, 50, 50, 50).toOption.get
    assert(of("rag-chunking-v1", 51, 0, 1, 1, small).isLeft)
    assert(of("rag-chunking-v1", 50, 0, 1, 1, small).isRight)
  }

  test("malformed entity or document type is InvalidInput") {
    assert(Chunker.chunk(
      "not namespaced",
      "abstract",
      "text",
      Some("cc0-1.0"),
      permitted,
      policy()
    ).isLeft)
    assert(Chunker.chunk(entity, "bad type!", "text", Some("cc0-1.0"), permitted, policy()).isLeft)
  }
end ChunkerSpec
