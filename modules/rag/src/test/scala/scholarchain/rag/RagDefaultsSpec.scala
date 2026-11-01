package scholarchain.rag

import java.nio.file.{Files, Path, Paths}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.modelcall.ModelCallLimits
import scholarchain.rag.chunking.{Chunker, ChunkingError, ChunkingPolicy}
import scholarchain.rag.evidence.TestConfig
import scholarchain.rag.semantic.SemanticContextBounds

/** The rag size bounds come from configuration (`rag.*`, Phase 8 D-05 item 3, Phase 9 step 9c). The
  * reference file holds the values; the code holds only the algorithm version token.
  */
class RagDefaultsSpec extends AnyFunSuite:

  private val limits = ModelCallLimits.of(8000, 8000, 12000, 1000).toOption.get

  test("the configured semantic context bounds equal the former code constants") {
    val b = SemanticContextBounds.fromRag(TestConfig.rag()).toOption.get
    assert(b.maxItems == 8 && b.maxItemChars == 1200)
    assert(b.maxTotalChars == 6000 && b.maxSourceChars == 16384)
    assert(
      SemanticContextBounds.of(b.maxItems, b.maxItemChars, b.maxTotalChars, b.maxSourceChars) ==
        Right(b)
    )
  }

  test("the semantic context bounds follow the configuration, not a constant") {
    val b = SemanticContextBounds.fromRag(
      TestConfig.rag(
        Map(
          "SCHOLARCHAIN_RAG_SEMANTIC_MAX_ITEMS" -> "3",
          "SCHOLARCHAIN_RAG_SEMANTIC_MAX_TOTAL_CHARS" -> "900",
          "SCHOLARCHAIN_RAG_SEMANTIC_MAX_ITEM_CHARS" -> "400"
        )
      )
    ).toOption.get
    assert(b.maxItems == 3 && b.maxTotalChars == 900 && b.maxItemChars == 400)
  }

  test("a configured item size above the total size is refused by the loader, not clamped") {
    val e = intercept[RuntimeException](
      TestConfig.rag(Map("SCHOLARCHAIN_RAG_SEMANTIC_MAX_TOTAL_CHARS" -> "1100"))
    )
    assert(e.getMessage.contains("rag.semantic_max"), e.getMessage)
    // and the bounds constructor refuses the same relation for a hand-made value
    assert(SemanticContextBounds.of(1, 5, 4, 5).isLeft)
  }

  test("the chunking policy is rag-chunking-v1 with the configured bounds") {
    val p = ChunkingPolicy.fromRag(TestConfig.rag(), limits).toOption.get
    assert(p.version == "rag-chunking-v1" && ChunkingPolicy.Version == "rag-chunking-v1")
    assert(p.maxChars == 1500 && p.overlapChars == 200)
    assert(p.maxChunks == 32 && p.maxInputChars == 48000)
  }

  test("the chunking bounds follow the configuration") {
    val p = ChunkingPolicy.fromRag(
      TestConfig.rag(
        Map("SCHOLARCHAIN_RAG_CHUNK_MAX_CHARS" -> "800", "SCHOLARCHAIN_RAG_CHUNK_MAX_CHUNKS" -> "5")
      ),
      limits
    ).toOption.get
    assert(p.maxChars == 800 && p.maxChunks == 5 && p.overlapChars == 200)
  }

  test("the chunking policy is refused when the embedding limit is below its chunk size") {
    val small = ModelCallLimits.of(1000, 8000, 12000, 1000).toOption.get
    assert(ChunkingPolicy.fromRag(TestConfig.rag(), small).isLeft)
    assert(ChunkingPolicy.fromRag(null, small).isLeft)
  }

  test("permitted licences are not defaulted: an empty set refuses every text") {
    val p = ChunkingPolicy.fromRag(TestConfig.rag(), limits).toOption.get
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

  test("no size constant is left in the rag main sources") {
    val root = mainSources()
    val text = (for
      f <- Files.walk(root).toArray.toVector.map(_.asInstanceOf[Path])
      if f.toString.endsWith("Chunker.scala") || f.toString.endsWith("SemanticContext.scala")
    yield new String(Files.readAllBytes(f), "UTF-8")).mkString("\n")
    assert(!text.contains("DefaultV1Max") && !text.contains("DefaultMaxItems"))
    assert(!text.contains("val Default:"))
  }

  /** `modules/rag/src/main/scala`, found by walking up from the working directory. */
  private def mainSources(): Path =
    var dir: Path = Paths.get(sys.props("user.dir")).toAbsolutePath
    var found: Option[Path] = None
    while found.isEmpty && dir != null do
      val c = dir.resolve("modules").resolve("rag").resolve("src").resolve("main").resolve("scala")
      if Files.isDirectory(c) then found = Some(c)
      else
        val here = dir.resolve("src").resolve("main").resolve("scala")
        if dir.getFileName != null && dir.getFileName.toString == "rag" && Files.isDirectory(here)
        then found = Some(here)
        else dir = dir.getParent
    found.getOrElse(fail("rag main sources not found"))
end RagDefaultsSpec
