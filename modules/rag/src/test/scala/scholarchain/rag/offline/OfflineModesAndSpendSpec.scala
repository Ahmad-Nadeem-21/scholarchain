package scholarchain.rag.offline

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.rag.offline.OfflineFx.*

/** P16-V2-R2: the mode set (rank-fusion is exploratory, fused is the runtime path behind a port),
  * the label-rule ceiling note, the spend hook, and the rule that rag builds no AWS client.
  */
class OfflineModesAndSpendSpec extends AnyFunSuite:
  private val P = "researcher-profile-v1"

  private def ok(r: Either[String, Retrieval]): Retrieval = r.fold(m => fail(m), identity)

  private def qProfile(text: String) =
    query("qv", "researcher_name", text, P, Some(W), "researcher" -> "r1")

  // ------------------------------------------------------------------ modes

  test("mode names: graph-only, vector-only, rank-fusion and fused are four distinct wire names") {
    assert(OfflineMode.values.map(_.wire).toVector ==
      Vector("graph-only", "vector-only", "rank-fusion", "fused"))
    assert(OfflineMode.parse("rank-fusion").contains(OfflineMode.RankFusion))
    assert(OfflineMode.parse("fused").contains(OfflineMode.Fused))
    assert(OfflineMode.RankFusion.label == "rank-fusion (exploratory)")
  }

  test("rank-fusion is labelled exploratory, versioned rrf-v1, and never says it is FUSED") {
    val s = new Session
    val q = query("qc", "researcher_coauthors", "t", P, Some(W), "researcher" -> "r1")
    val r = ok(s.retriever.retrieve(q, OfflineMode.RankFusion, 10))
    assert(r.notes("mode").str == "rank-fusion")
    assert(r.notes("modeLabel").str == "rank-fusion (exploratory)")
    assert(r.notes("fusion")("version").str == "rrf-v1")
    assert(r.ranked.forall(_.scoreKind == "rrf-v1"))
    assert(r.notes("ceilingNote").str.contains("ceiling"))
    assert(!ujson.write(r.notes).contains("\"fused\""))
  }

  test(
    "graph-only says in its notes that it replays the label rules, so its scores are a ceiling"
  ) {
    val s = new Session
    val q = query("qc", "researcher_coauthors", "t", P, Some(W), "researcher" -> "r1")
    val r = ok(s.retriever.retrieve(q, OfflineMode.GraphOnly, 10))
    val note = r.notes("ceilingNote").str
    assert(note.contains("label rules") && note.contains("circularity") && note.contains("ceiling"))
  }

  test("fused without a runtime-path port refuses with the gap, and makes no call") {
    val s = new Session
    val q = query("qc", "researcher_coauthors", "t", P, Some(W), "researcher" -> "r1")
    val e = s.retriever.retrieve(q, OfflineMode.Fused, 10)
    assert(e.left.exists(m =>
      m.contains(
        "not evaluated in Experiment E: needs offline adapters for the graph-read, resolver and text ports"
      ) &&
        m.contains("FusedBundlePort") && m.contains("rank-fusion")
    ))
    assert(s.embedder.texts.isEmpty && s.deployment.executor.queryCalls == 0)
  }

  test("fused through a port returns the port's own order: no score fusion is added") {
    val s = new Session
    val bundleOrder = Vector(key(3), key(1), key(2))
    val port = new FusedBundlePort:
      def version: String = "fused-fake-v1"
      def retrieve(q: OfflineQuery, k: Int): Either[String, Retrieval] =
        Right(Retrieval(
          bundleOrder.zipWithIndex.map((key, i) =>
            RankedKey(key, (i + 1).toDouble, "bundle-order")
          ),
          None,
          AwsCalls(0, 0),
          false,
          ujson.Obj("mode" -> "fused")
        ))
    val q = query("qc", "researcher_coauthors", "t", P, Some(W), "researcher" -> "r1")
    val r = ok(s.retrieverWith(Some(port)).retrieve(q, OfflineMode.Fused, 10))
    assert(r.ranked.map(_.key) == bundleOrder)
    assert(r.ranked.map(_.scoreKind).distinct == Vector("bundle-order"))
    assert(s.embedder.texts.isEmpty, "the retriever itself calls nothing for fused")
    // k is still bounded by the settings
    assert(s.retrieverWith(Some(port)).retrieve(q, OfflineMode.Fused, 10_000).isLeft)
  }

  // ------------------------------------------------------------------ spend hook

  test("the spend hook is asked before each embedding and each QueryVectors call") {
    val s = new Session
    ok(s.retriever.retrieve(
      qProfile("quantum optics photonics lasers"),
      OfflineMode.VectorOnly,
      10
    ))
    assert(s.spendCharges.map(_._1) == Vector("titan-embedding", "query-vectors"))
    assert(s.spendCharges.forall(_._3 == 1))
    assert(s.spendCharges.head._2 == ("quantum optics photonics lasers".length + 3) / 4)
  }

  test("a refusal before the embedding stops it: no model call, no QueryVectors call") {
    val s = new Session
    s.refuseAfter = 0
    val r = s.retriever.retrieve(qProfile("quantum optics"), OfflineMode.VectorOnly, 10)
    assert(r.left.exists(_.contains("spend guard refused")))
    assert(s.embedder.texts.isEmpty && s.deployment.executor.queryCalls == 0)
    // a spend refusal is permanent: it is not retried
    assert(s.spendCharges.isEmpty)
  }

  test("a refusal before QueryVectors stops it: the embedding was made, the query was not") {
    val s = new Session
    s.refuseAfter = 1
    val r = s.retriever.retrieve(qProfile("quantum optics"), OfflineMode.VectorOnly, 10)
    assert(r.left.exists(_.contains("spend guard refused")))
    assert(s.embedder.texts.size == 1 && s.deployment.executor.queryCalls == 0)
  }

  test("a cached embedding is not charged again") {
    val s = new Session
    ok(s.retriever.retrieve(qProfile("same text"), OfflineMode.VectorOnly, 10))
    val before = s.spendCharges.count(_._1 == "titan-embedding")
    ok(s.retriever.retrieve(qProfile("same text"), OfflineMode.RankFusion, 10))
    assert(s.spendCharges.count(_._1 == "titan-embedding") == before)
  }

  // ------------------------------------------------------------------ no AWS in rag

  private def mainSources: Vector[Path] =
    // the test runs with the sbt project base or the repository root as the working directory
    val start = Paths.get(sys.props.getOrElse("user.dir", ".")).toAbsolutePath
    val candidates = Iterator.iterate(start)(_.getParent).takeWhile(_ != null).flatMap(d =>
      Vector(d.resolve("src/main/scala"), d.resolve("modules/rag/src/main/scala"))
    ).filter(p => Files.isDirectory(p) && Files.exists(p.resolve("scholarchain/rag/offline")))
    val root = candidates.nextOption().getOrElse(fail("rag main sources not found"))
    val stream = Files.walk(root)
    try stream.iterator().asScala.filter(_.toString.endsWith(".scala")).toVector
    finally stream.close()

  // Human-accepted exception (review-08 decision, 2026-11-27): rag's offline package reads the
  // local Spark run through these three storage classes. They read local files only and make no
  // network or AWS call. Nothing else from storage that is not a port may be used.
  private val AcceptedLocalClasses =
    Set("LocalDirObjectStore", "ParquetGraphRowSource", "ManifestTable")

  test("the accepted local Parquet readers are used only by LocalGraphIndex") {
    val users = mainSources.filter { f =>
      val text = new String(Files.readAllBytes(f), UTF_8)
      AcceptedLocalClasses.exists(text.contains)
    }.map(_.getFileName.toString)
    assert(users.nonEmpty && users.forall(_ == "LocalGraphIndex.scala"), users.mkString(", "))
  }

  test("rag main sources use no AWS client and no AWS adapter (accepted local readers allowed)") {
    val forbidden = Vector(
      "software.amazon",
      "com.amazonaws",
      "scholarchain.storage.aws",
      "storage.modelcall.TitanTextEmbedder",
      "storage.modelcall.TokenCountingEmbedder",
      "storage.modelcall.Bedrock",
      "TitanTextEmbedder",
      "RateLimitedEmbedder",
      "VectorAdapters",
      "CredentialRef",
      "ReadOnlyVectorConnection",
      "VectorReaderCredential",
      "RequestBudget.system",
      "offline-local-reader",
      "vector-loader-task"
    )
    // the offline package is stricter: no retry-policy adapter, no ordinary-S3 key placeholders
    val offlineOnly = Vector("storage.dynamodb", "RuntimeKeys", "DataPlaneSettings")
    val offenders = mainSources.flatMap { f =>
      val text = new String(Files.readAllBytes(f), UTF_8)
      val inOffline = f.toString.replace('\\', '/').contains("/rag/offline/")
      (forbidden ++ (if inOffline then offlineOnly else Vector.empty)).filter(text.contains)
        .map(t => s"${f.getFileName}: $t")
    }
    assert(offenders.isEmpty, offenders.mkString("; "))
    assert(mainSources.nonEmpty)
  }

  test("the packaged session caps cover one full 293-query run plus a small margin") {
    val l = settings.limits
    // 293 distinct query texts, embeddings shared by the vector modes (plus a few retries)
    assert(l.maxEmbeddingCallsPerSession >= 293 && l.maxEmbeddingCallsPerSession <= 293 + 30)
    // vector-only + rank-fusion + fused (one call each per query), plus a margin
    assert(
      l.maxQueryVectorsCallsPerSession >= 293 * 3 && l.maxQueryVectorsCallsPerSession <= 293 * 3 + 30
    )
  }
