package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.*

/** Phase 9 step 9-0 (decision D-02 Q6 and Phase 8 D-05 item 3): the `runtime.*` bounds and the
  * promoted `rag.*` bounds. Defaults live only in the reference file; nothing is defaulted in code.
  */
class RuntimeBoundsSpec extends AnyFunSuite:

  private lazy val reference: String =
    ConfigLoader.readReference().fold(es => fail(es.mkString), identity)

  private def values(env: Map[String, String] = Map.empty, file: Option[String] = None) =
    ConfigLoader.load(env, reference, file.map("deploy.yaml" -> _))
      .fold(es => fail(es.mkString("\n")), identity)

  private val runtimeDefaults: Vector[(String, String, Int)] = Vector(
    ("runtime.planner_max_output_tokens", "SCHOLARCHAIN_RUNTIME_PLANNER_MAX_OUTPUT_TOKENS", 1024),
    (
      "runtime.synthesis_max_output_tokens",
      "SCHOLARCHAIN_RUNTIME_SYNTHESIS_MAX_OUTPUT_TOKENS",
      2048
    ),
    ("runtime.prompt_budget_chars", "SCHOLARCHAIN_RUNTIME_PROMPT_BUDGET_CHARS", 12000),
    (
      "runtime.structured_output_max_attempts",
      "SCHOLARCHAIN_RUNTIME_STRUCTURED_OUTPUT_MAX_ATTEMPTS",
      3
    ),
    ("runtime.path_search_max_depth", "SCHOLARCHAIN_RUNTIME_PATH_SEARCH_MAX_DEPTH", 4),
    ("runtime.path_per_hop_limit", "SCHOLARCHAIN_RUNTIME_PATH_PER_HOP_LIMIT", 25),
    ("runtime.path_call_budget", "SCHOLARCHAIN_RUNTIME_PATH_CALL_BUDGET", 200),
    ("runtime.resolver_max_candidates", "SCHOLARCHAIN_RUNTIME_RESOLVER_MAX_CANDIDATES", 5),
    ("runtime.max_graph_evidence_items", "SCHOLARCHAIN_RUNTIME_MAX_GRAPH_EVIDENCE_ITEMS", 50),
    ("runtime.max_semantic_evidence_items", "SCHOLARCHAIN_RUNTIME_MAX_SEMANTIC_EVIDENCE_ITEMS", 8),
    ("runtime.vector_top_k", "SCHOLARCHAIN_RUNTIME_VECTOR_TOP_K", 10),
    ("runtime.stage_timeout_ms", "SCHOLARCHAIN_RUNTIME_STAGE_TIMEOUT_MS", 30000),
    (
      "runtime.synthesis_prompt_budget_chars",
      "SCHOLARCHAIN_RUNTIME_SYNTHESIS_PROMPT_BUDGET_CHARS",
      96000
    ),
    ("runtime.semantic_max_calls", "SCHOLARCHAIN_RUNTIME_SEMANTIC_MAX_CALLS", 8),
    ("runtime.no_window_max_windows", "SCHOLARCHAIN_RUNTIME_NO_WINDOW_MAX_WINDOWS", 8)
  )

  private val ragDefaults: Vector[(String, String, Int)] = Vector(
    ("rag.semantic_max_items", "SCHOLARCHAIN_RAG_SEMANTIC_MAX_ITEMS", 8),
    ("rag.semantic_max_item_chars", "SCHOLARCHAIN_RAG_SEMANTIC_MAX_ITEM_CHARS", 1200),
    ("rag.semantic_max_total_chars", "SCHOLARCHAIN_RAG_SEMANTIC_MAX_TOTAL_CHARS", 6000),
    ("rag.semantic_max_source_chars", "SCHOLARCHAIN_RAG_SEMANTIC_MAX_SOURCE_CHARS", 16384),
    ("rag.chunk_max_chars", "SCHOLARCHAIN_RAG_CHUNK_MAX_CHARS", 1500),
    ("rag.chunk_overlap_chars", "SCHOLARCHAIN_RAG_CHUNK_OVERLAP_CHARS", 200),
    ("rag.chunk_max_chunks", "SCHOLARCHAIN_RAG_CHUNK_MAX_CHUNKS", 32),
    ("rag.chunk_max_input_chars", "SCHOLARCHAIN_RAG_CHUNK_MAX_INPUT_CHARS", 48000)
  )

  // Built from code points: the formatter would turn a unicode escape into a literal.
  private val arabicIndicThree = 0x0663.toChar.toString
  private val zwsp = 0x200b.toChar.toString

  /** Every runtime and rag key with its environment variable and reference default. */
  private val all = runtimeDefaults ++ ragDefaults

  test("every key is declared with its environment variable, required, and a reference default") {
    for (k, env, d) <- all do
      val key = ConfigContract.byName(k)
      assert(key.envVar == env && key.required, k)
      assert(ConfigContract.ReferenceValueAllowed.contains(k), k)
      val v = values()
      assert(v.get(k) == Some(d.toString), k)
      assert(v.source(k) == Some(ConfigSource.Reference), k)
    assert(ConfigContract.RuntimeKeyCeilings.size == 15 && ConfigContract.RagKeyCeilings.size == 8)
  }

  test("a deployment with no file and no environment gets the reference defaults") {
    val v = values()
    assert(
      Settings.runtimeBounds(v) ==
        Right(RuntimeBounds(1024, 2048, 12000, 3, 4, 25, 200, 5, 50, 8, 10, 30000, 96000, 8, 8))
    )
    assert(
      Settings.ragBounds(v) == Right(RagBounds(8, 1200, 6000, 16384, 1500, 200, 32, 48000))
    )
  }

  test("every default is within its contract ceiling and the ceilings are positive") {
    for (k, _, d) <- all do
      val c = ConfigContract.ceilingOf(k).getOrElse(fail(s"no ceiling for $k"))
      assert(d <= c && c > 0, k)
    assert(ConfigContract.ceilingOf("query.max_graph_limit").isEmpty)
  }

  test("file overrides the reference and the environment overrides the file") {
    val file = "config_version: 1\nruntime:\n  vector_top_k: 20\n  path_call_budget: 300\n"
    val fromFile = values(file = Some(file))
    assert(fromFile.source("runtime.vector_top_k") == Some(ConfigSource.File))
    assert(Settings.runtimeBounds(fromFile).map(b => (b.vectorTopK, b.pathCallBudget)) == Right((
      20,
      300
    )))
    val both = values(Map("SCHOLARCHAIN_RUNTIME_VECTOR_TOP_K" -> "30"), Some(file))
    assert(both.source("runtime.vector_top_k") == Some(ConfigSource.Environment))
    assert(Settings.runtimeBounds(both).map(b => (b.vectorTopK, b.pathCallBudget)) == Right((
      30,
      300
    )))
    val ragFile = "config_version: 1\nrag:\n  chunk_max_chars: 1000\n  chunk_overlap_chars: 0\n"
    assert(
      Settings.ragBounds(values(file = Some(ragFile))).map(b =>
        (b.chunkMaxChars, b.chunkOverlapChars)
      ) ==
        Right((1000, 0))
    )
  }

  test(
    "each runtime and rag integer rejects zero, negative, non-ASCII, padded-digit and over-ceiling"
  ) {
    for (k, env, _) <- runtimeDefaults do
      val ceiling = ConfigContract.ceilingOf(k).get
      assert(Settings.runtimeBounds(values(Map(env -> ceiling.toString))).isRight, k)
      for bad <- Vector(
          "0",
          "-1",
          (ceiling + 1).toString,
          "1.5",
          "1e3",
          arabicIndicThree,
          "abc",
          "99999999999"
        )
      do
        val r = Settings.runtimeBounds(values(Map(env -> bad)))
        assert(r.left.exists(_.exists(_.key == k)), s"$k accepted '$bad'")
    for (k, env, _) <- ragDefaults if k != "rag.chunk_overlap_chars" do
      val ceiling = ConfigContract.ceilingOf(k).get
      // The relation checks may fire at the ceiling; the key itself must still read cleanly.
      val atCeiling = Settings.ragBounds(values(Map(env -> ceiling.toString)))
      assert(!atCeiling.left.exists(_.exists(e => e.key == k && e.message.contains("at most"))), k)
      for bad <- Vector("0", "-1", (ceiling + 1).toString, "x", arabicIndicThree) do
        val r = Settings.ragBounds(values(Map(env -> bad)))
        assert(r.left.exists(_.exists(_.key == k)), s"$k accepted '$bad'")
  }

  test("rag.chunk_overlap_chars may be 0 but not negative, and stays below half the chunk size") {
    val env = "SCHOLARCHAIN_RAG_CHUNK_OVERLAP_CHARS"
    assert(Settings.ragBounds(values(Map(env -> "0"))).map(_.chunkOverlapChars) == Right(0))
    assert(Settings.ragBounds(values(Map(env -> "749"))).isRight) // 749 * 2 < 1500
    for bad <- Vector("750", "-1", "x") do
      val r = Settings.ragBounds(values(Map(env -> bad)))
      assert(r.left.exists(_.exists(_.key == "rag.chunk_overlap_chars")), bad)
  }

  test("rag relations: an item cannot exceed the total or the source cap") {
    val r = Settings.ragBounds(values(Map("SCHOLARCHAIN_RAG_SEMANTIC_MAX_ITEM_CHARS" -> "20000")))
    assert(r.left.exists(_.count(_.key == "rag.semantic_max_item_chars") == 2), r.toString)
    val ok = Settings.ragBounds(
      values(Map(
        "SCHOLARCHAIN_RAG_SEMANTIC_MAX_ITEM_CHARS" -> "7000",
        "SCHOLARCHAIN_RAG_SEMANTIC_MAX_TOTAL_CHARS" -> "9000"
      ))
    )
    assert(ok.map(_.semanticMaxItemChars) == Right(7000))
  }

  test("errors name the key and its environment variable; every bad key is reported at once") {
    val r = Settings.runtimeBounds(
      values(Map(
        "SCHOLARCHAIN_RUNTIME_PLANNER_MAX_OUTPUT_TOKENS" -> "0",
        "SCHOLARCHAIN_RUNTIME_VECTOR_TOP_K" -> "101"
      ))
    )
    val keys = r.left.toOption.get.map(_.key).toSet
    assert(keys == Set("runtime.planner_max_output_tokens", "runtime.vector_top_k"))
  }

  test("a reference layer that drops a default gives an error, not a code default") {
    val stripped = reference.replace("vector_top_k: 10", "vector_top_k: null")
    assert(stripped != reference)
    val v = ConfigLoader.load(Map.empty, stripped, None).fold(es => fail(es.mkString), identity)
    val r = Settings.runtimeBounds(v)
    assert(r.left.exists(es => es.map(_.key) == Vector("runtime.vector_top_k")), r.toString)
    assert(r.left.exists(_.head.message.contains("SCHOLARCHAIN_RUNTIME_VECTOR_TOP_K")))
  }

  test("a hidden character in a bound is an error naming the key, never stripped") {
    val r =
      Settings.runtimeBounds(values(Map("SCHOLARCHAIN_RUNTIME_VECTOR_TOP_K" -> ("1" + zwsp + "0"))))
    assert(r.left.exists(_.exists(_.key == "runtime.vector_top_k")))
    assert(Settings.checkAllValues(
      values(Map("SCHOLARCHAIN_RAG_CHUNK_MAX_CHARS" -> ("1" + zwsp + "5")))
    ).isLeft)
  }

  test("the reference defaults equal the rag code constants they replace") {
    // The former constants (SemanticContextBounds.Default*, ChunkingPolicy.DefaultV1*), written out
    // because core cannot depend on rag. rag-engineer switches to these keys.
    val former = Map(
      "rag.semantic_max_items" -> 8,
      "rag.semantic_max_item_chars" -> 1200,
      "rag.semantic_max_total_chars" -> 6000,
      "rag.semantic_max_source_chars" -> 16384,
      "rag.chunk_max_chars" -> 1500,
      "rag.chunk_overlap_chars" -> 200,
      "rag.chunk_max_chunks" -> 32,
      "rag.chunk_max_input_chars" -> 48000
    )
    assert(former.forall((k, d) => values().get(k) == Some(d.toString)))
  }

  test("synthesis prompt budget and semantic call bound: documented defaults, ceilings, fields") {
    val b = Settings.runtimeBounds(values()).toOption.get
    // 24,000 tokens x 4 characters per token (D-03 Q-C1)
    assert(b.synthesisPromptBudgetChars == 24000 * 4 && b.semanticMaxCalls == 8)
    // the planner keeps its own budget, and the synthesis budget fits the system prompt (5973)
    assert(b.promptBudgetChars == 12000 && b.synthesisPromptBudgetChars > 5973 + 6000)
    assert(ConfigContract.ceilingOf("runtime.synthesis_prompt_budget_chars") == Some(400000))
    assert(ConfigContract.ceilingOf("runtime.semantic_max_calls") == Some(32))
    val over = values(Map(
      "SCHOLARCHAIN_RUNTIME_SYNTHESIS_PROMPT_BUDGET_CHARS" -> "20000",
      "SCHOLARCHAIN_RUNTIME_SEMANTIC_MAX_CALLS" -> "3"
    ))
    assert(
      Settings.runtimeBounds(over).map(b => (b.synthesisPromptBudgetChars, b.semanticMaxCalls)) ==
        Right((20000, 3))
    )
    val file = "config_version: 1\nruntime:\n  semantic_max_calls: 4\n"
    assert(Settings.runtimeBounds(values(file = Some(file))).map(_.semanticMaxCalls) == Right(4))
  }

  test("no_window_max_windows: default, env override, ceiling equals the plan contract, refusals") {
    val key = "runtime.no_window_max_windows"
    val env = "SCHOLARCHAIN_RUNTIME_NO_WINDOW_MAX_WINDOWS"
    val max = scholarchain.core.model.QueryPlanContract.MaxWindows
    assert(ConfigContract.ceilingOf(key) == Some(max))
    assert(Settings.runtimeBounds(values()).map(_.noWindowMaxWindows) == Right(8))
    assert(Settings.runtimeBounds(values()).map(_.noWindowMaxWindows) == Right(max))
    assert(Settings.runtimeBounds(values(Map(env -> "3"))).map(_.noWindowMaxWindows) == Right(3))
    val file = "config_version: 1\nruntime:\n  no_window_max_windows: 2\n"
    assert(Settings.runtimeBounds(values(file = Some(file))).map(_.noWindowMaxWindows) == Right(2))
    assert(
      Settings.runtimeBounds(values(Map(env -> "1"), Some(file))).map(_.noWindowMaxWindows) ==
        Right(1)
    )
    for bad <- Vector((max + 1).toString, "0", "-1", arabicIndicThree, "1" + zwsp) do
      val r = Settings.runtimeBounds(values(Map(env -> bad)))
      assert(r.left.exists(es => es.exists(e => e.key == key)), s"accepted '$bad'")
  }
