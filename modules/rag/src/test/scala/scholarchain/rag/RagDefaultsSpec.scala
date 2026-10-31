package scholarchain.rag

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.modelcall.ModelCallLimits
import scholarchain.rag.chunking.{Chunker, ChunkingError, ChunkingPolicy}
import scholarchain.rag.semantic.SemanticContextBounds

class RagDefaultsSpec extends AnyFunSuite:

  test("the default semantic context bounds pass the same validation as of(...)") {
    val b = SemanticContextBounds.Default
    assert(
      SemanticContextBounds.of(b.maxItems, b.maxItemChars, b.maxTotalChars, b.maxSourceChars) ==
        Right(b)
    )
    assert(b.maxItems == 8 && b.maxItemChars == 1200)
    assert(b.maxTotalChars == 6000 && b.maxSourceChars == 16384)
  }

  test("the default chunking policy is rag-chunking-v1 and passes validation") {
    val limits = ModelCallLimits.of(8000, 8000, 12000, 1000).toOption.get
    val p = ChunkingPolicy.defaultV1(limits).toOption.get
    assert(p.version == "rag-chunking-v1")
    assert(p.maxChars == 1500 && p.overlapChars == 200)
    assert(p.maxChunks == 32 && p.maxInputChars == 48000)
  }

  test("the default chunking policy is refused when the embedding limit is below its chunk size") {
    val small = ModelCallLimits.of(1000, 8000, 12000, 1000).toOption.get
    assert(ChunkingPolicy.defaultV1(small).isLeft)
  }

  test("permitted licences are not defaulted: an empty set refuses every text") {
    val limits = ModelCallLimits.of(8000, 8000, 12000, 1000).toOption.get
    val p = ChunkingPolicy.defaultV1(limits).toOption.get
    val r = Chunker.chunk("dblp:conf/t/W1", "abstract", "Some text.", Some("cc0-1.0"), Set.empty, p)
    assert(r.left.exists(_.isInstanceOf[ChunkingError.LicenseNotPermitted]))
    val ok = Chunker.chunk(
      "dblp:conf/t/W1",
      "abstract",
      "Some text.",
      Some("cc0-1.0"),
      Set("cc0-1.0"),
      p
    )
    assert(ok.isRight)
  }
