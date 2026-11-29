package scholarchain.storage.spend

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

class SpendLedgerSpec extends AnyFunSuite:

  private def tmp(): Path = Files.createTempDirectory("sc-spend-").resolve("sub/spend.jsonl")

  private def rec(
      a: SpendActivity,
      usd: String,
      dir: String = "/runs/one",
      key: Option[String] = None
  ) = SpendRecord(a, "titan-billed", dir, 100L, 1L, BigDecimal(usd), key)

  test("the budget is phase16-v2 with a cap of USD 0.50 that cannot be raised") {
    assert(SpendBudget.Id == "phase16-v2")
    assert(SpendBudget.MaxUsd == BigDecimal("0.50"))
    assert(SpendLedger.open(tmp(), BigDecimal("0.51")).isLeft)
    assert(SpendLedger.open(tmp(), BigDecimal("0")).isLeft)
    assert(SpendLedger.open(tmp(), BigDecimal("0.50")).isRight)
    assert(SpendLedger.open(tmp(), BigDecimal("0.10")).toOption.get.capUsd == BigDecimal("0.10"))
    assert(SpendLedger.open(tmp()).toOption.get.capUsd == BigDecimal("0.50"))
  }

  test("opening a missing ledger creates nothing; the first record creates directory and file") {
    val p = tmp()
    val l = SpendLedger.open(p).toOption.get
    assert(l.total == BigDecimal(0) && !Files.exists(p) && !Files.exists(p.getParent))
    assert(l.record(rec(SpendActivity.VectorLoad, "0.01")).isRight)
    assert(Files.isRegularFile(p))
  }

  test("the total spans every activity and every run directory, and survives a reopen") {
    val p = tmp()
    val l = SpendLedger.open(p).toOption.get
    l.record(rec(SpendActivity.VectorLoad, "0.10", "/runs/one"))
    l.record(rec(SpendActivity.VectorLoad, "0.05", "/runs/two"))
    l.record(rec(SpendActivity.Retrieval, "0.02", "/runs/three"))
    assert(l.total == BigDecimal("0.17"))
    assert(l.totalFor(SpendActivity.VectorLoad) == BigDecimal("0.15"))
    assert(l.totalFor(SpendActivity.Retrieval) == BigDecimal("0.02"))
    val again = SpendLedger.open(p).toOption.get
    assert(
      again.total == BigDecimal("0.17"),
      "a new instance, a new out-dir: the total is not reset"
    )
    assert(again.remaining == BigDecimal("0.33"))
  }

  test("admit refuses what would pass the cap, counting everything recorded; it writes nothing") {
    val p = tmp()
    val l = SpendLedger.open(p).toOption.get
    l.record(rec(SpendActivity.Retrieval, "0.45"))
    val size = Files.size(p)
    assert(l.admit(BigDecimal("0.05")).isRight, "exactly the cap is allowed")
    val no = l.admit(BigDecimal("0.0500001"))
    assert(no.isLeft && no.left.toOption.get.contains(SpendBudget.Id))
    assert(l.admit(BigDecimal("-1")).isLeft)
    assert(Files.size(p) == size)
  }

  test(
    "record never refuses spend that already happened, even over the cap; then admit refuses all"
  ) {
    val l = SpendLedger.open(tmp()).toOption.get
    assert(l.record(rec(SpendActivity.VectorLoad, "0.60")).isRight)
    assert(l.total == BigDecimal("0.60") && l.remaining == BigDecimal(0))
    assert(l.admit(BigDecimal("0.000001")).isLeft)
  }

  test("a record is validated: no negative amount, tokens or calls; a plain tag; a run directory") {
    val l = SpendLedger.open(tmp()).toOption.get
    val ok = rec(SpendActivity.VectorLoad, "0.01")
    assert(l.record(ok.copy(usd = BigDecimal("-0.01"))).isLeft)
    assert(l.record(ok.copy(tokens = -1L)).isLeft)
    assert(l.record(ok.copy(calls = -1L)).isLeft)
    assert(l.record(ok.copy(kind = "Bad Kind")).isLeft)
    assert(l.record(ok.copy(runDir = " ")).isLeft)
    assert(l.total == BigDecimal(0))
  }

  test(
    "every line names the budget, the activity, the kind, the run directory, tokens, calls, usd"
  ) {
    val p = tmp()
    val l = SpendLedger.open(p, now = () => "2026-11-26T00:00:00Z").toOption.get
    l.record(rec(SpendActivity.Retrieval, "0.000002", "/o", Some("k")))
    val o = ujson.read(new String(Files.readAllBytes(p), UTF_8).trim).obj
    assert(o("budgetId").str == "phase16-v2" && o("activity").str == "retrieval")
    assert(o("kind").str == "titan-billed" && o("runDir").str == "/o" && o("loadKey").str == "k")
    assert(o("tokens").num == 100 && o("calls").num == 1 && o("usd").str == "0.000002")
    assert(o("at").str == "2026-11-26T00:00:00Z")
  }

  test("loadDirs and titanTokensOf answer per load key and per directory") {
    val l = SpendLedger.open(tmp()).toOption.get
    l.record(rec(SpendActivity.VectorLoad, "0.01", "/a", Some("K")))
    l.record(rec(SpendActivity.VectorLoad, "0.01", "/b", Some("K")))
    l.record(rec(SpendActivity.VectorLoad, "0.01", "/c", Some("OTHER")))
    assert(l.loadDirs("K") == Set("/a", "/b") && l.loadDirs("none").isEmpty)
    assert(l.titanTokensOf("/a") == 100L && l.titanTokensOf("/zzz") == 0L)
  }

  test("a damaged ledger is refused, never read as nothing spent; a cut last line is tolerated") {
    val p = tmp()
    Files.createDirectories(p.getParent)
    val good =
      """{"budgetId":"phase16-v2","activity":"vector-load","kind":"titan-billed","runDir":"/a","tokens":1,"calls":1,"usd":"0.01","at":"t"}"""
    Files.write(p, ("{bad\n" + good + "\n").getBytes(UTF_8))
    assert(SpendLedger.open(p).isLeft)
    Files.write(p, (good + "\n" + good.take(40)).getBytes(UTF_8))
    assert(SpendLedger.open(p).toOption.get.total == BigDecimal("0.01"))
    Files.write(p, (good + "\n" + good.take(40) + "\n").getBytes(UTF_8))
    assert(SpendLedger.open(p).isLeft, "a complete but damaged last line is not a crash cut")
  }

  test("a line of another budget or an unknown activity is refused") {
    val p = tmp()
    Files.createDirectories(p.getParent)
    val other =
      """{"budgetId":"other","activity":"vector-load","kind":"titan-billed","runDir":"/a","tokens":1,"calls":1,"usd":"0.01","at":"t"}"""
    Files.write(p, (other + "\n").getBytes(UTF_8))
    assert(SpendLedger.open(p).isLeft)
    val magic = other.replace("other", "phase16-v2").replace("vector-load", "magic")
    Files.write(p, (magic + "\n").getBytes(UTF_8))
    assert(SpendLedger.open(p).isLeft)
  }

  test("refresh picks up what another process wrote") {
    val p = tmp()
    val a = SpendLedger.open(p).toOption.get
    val b = SpendLedger.open(p).toOption.get
    b.record(rec(SpendActivity.Retrieval, "0.2"))
    assert(a.total == BigDecimal(0))
    assert(a.refresh().isRight && a.total == BigDecimal("0.2"))
  }

  test("a path that is a directory is refused") {
    assert(SpendLedger.open(Files.createTempDirectory("sc-spend-dir-")).isLeft)
  }

  private val goodLine =
    """{"budgetId":"phase16-v2","activity":"vector-load","kind":"titan-billed","runDir":"/a","tokens":1,"calls":1,"usd":"0.01","at":"t"}"""

  test("a cut-off last line is moved to a .corrupt sidecar before the next record; reopen works") {
    val p = tmp()
    Files.createDirectories(p.getParent)
    val fragment = goodLine.take(40)
    Files.write(p, (goodLine + "\n" + fragment).getBytes(UTF_8))
    val l = SpendLedger.open(p).toOption.get
    assert(l.total == BigDecimal("0.01"), "the fragment is not counted (it never parsed)")
    assert(l.record(rec(SpendActivity.Retrieval, "0.02")).isRight)
    val again = SpendLedger.open(p)
    assert(again.isRight, "the next open does not fail on a glued line")
    assert(again.toOption.get.total == BigDecimal("0.03"))
    val sidecars = Files.list(p.getParent).iterator().asScala
      .filter(_.getFileName.toString.startsWith("spend.jsonl.corrupt-")).toVector
    assert(sidecars.size == 1)
    assert(new String(Files.readAllBytes(sidecars.head), UTF_8) == fragment)
    val kept = new String(Files.readAllBytes(p), UTF_8).linesIterator.toVector
    assert(kept.size == 2 && !kept.contains(fragment) && kept.head == goodLine)
  }

  test("a complete last line that only lacks its line break gets one; nothing is moved aside") {
    val p = tmp()
    Files.createDirectories(p.getParent)
    Files.write(p, goodLine.getBytes(UTF_8))
    val l = SpendLedger.open(p).toOption.get
    assert(l.total == BigDecimal("0.01"), "the complete line is counted")
    assert(l.record(rec(SpendActivity.Retrieval, "0.02")).isRight)
    assert(SpendLedger.open(p).toOption.get.total == BigDecimal("0.03"))
    assert(Files.list(p.getParent).iterator().asScala.size == 1, "no sidecar")
  }

  test("the default paths are absolute, anchored at the repository root from any subdirectory") {
    val root = Files.createTempDirectory("sc-root-")
    Files.write(root.resolve("build.sbt"), Array.emptyByteArray)
    Files.createDirectories(root.resolve(".git"))
    val deep = Files.createDirectories(root.resolve("modules/storage/src"))
    val a = SpendPaths.defaultLedger(root).toOption.get
    val b = SpendPaths.defaultLedger(deep).toOption.get
    assert(a == b && a.isAbsolute)
    assert(a == root.toAbsolutePath.normalize.resolve(SpendBudget.DefaultPath))
    assert(
      SpendPaths.defaultLock(deep).toOption.get ==
        root.toAbsolutePath.normalize.resolve(QuotaLock.DefaultPath)
    )
    // the real default is absolute too (the test runs inside the repository)
    assert(SpendBudget.defaultPath.isAbsolute && QuotaLock.defaultPath.isAbsolute)
  }

  test("with no repository root above, the default is refused, never the working directory") {
    val lone = Files.createTempDirectory("sc-noroot-")
    // an ancestor of the temp directory could hold a repository; only assert when none does
    if SpendPaths.findRepoRoot(lone).isLeft then
      assert(SpendPaths.defaultLedger(lone).left.toOption.get.contains("repository root"))
      assert(SpendPaths.defaultLock(lone).isLeft)
  }

  test("an explicit relative path is refused; an absolute one is accepted") {
    assert(SpendPaths.resolveExplicit("a/ledger.jsonl").isLeft)
    assert(SpendPaths.resolveExplicit("").isLeft)
    val abs = Files.createTempDirectory("sc-abs-").resolve("l.jsonl")
    assert(SpendPaths.resolveExplicit(abs.toString) == Right(abs.normalize))
  }
