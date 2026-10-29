package scholarchain.storage

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{DeploymentEnvironment, StoreSettings}
import scholarchain.core.model.RunScope
import scholarchain.storage.dynamodb.*

/** D-18 item 3: composed table names `<prefix>-<env>-<scope>-<table>` are validated against the
  * DynamoDB naming rules (3 to 255 characters from `[a-zA-Z0-9_.-]`) when the layout is built, so a
  * bad prefix fails before any store call. Shared by every table.
  */
class TableLayoutSpec extends AnyFunSuite:
  import Fixtures.*

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private val Dev = DeploymentEnvironment.Dev
  private val Staging = DeploymentEnvironment.Staging

  test("a table name of 3 characters is accepted and of 2 or 0 is refused") {
    assert(DynamoRules.checkTableName("abc").isRight)
    assert(err(DynamoRules.checkTableName("ab")).message.contains("outside [3, 255]"))
    assert(err(DynamoRules.checkTableName("")).isInstanceOf[StorageError.InvalidArgument])
    assert(err(DynamoRules.checkTableName(null)).isInstanceOf[StorageError.InvalidArgument])
  }

  test("a table name of 255 characters is accepted and of 256 is refused") {
    assert(DynamoRules.checkTableName("a" * 255).isRight)
    val e = err(DynamoRules.checkTableName("a" * 256))
    assert(
      e.message.contains("256 characters") && e.message.length < 400,
      "long names are shortened"
    )
  }

  test("only ASCII letters, digits, underscore, dot and hyphen are allowed in a table name") {
    "aZ09_.-".foreach(c => assert(DynamoRules.checkTableName(s"ab$c").isRight, s"char $c"))
    val e = new String(Character.toChars(0x00e9))
    val illegal = List(" ", "/", "#", ":", "$", "\n", "\u0000", e, "a=b", "a\"b")
    illegal.foreach { c =>
      val r = err(DynamoRules.checkTableName(s"abc${c}def"))
      assert(r.isInstanceOf[StorageError.InvalidArgument], s"char ${c.map(_.toInt)}")
      assert(r.message.forall(ch => ch >= 0x20 && ch <= 0x7e), "the message is plain ASCII")
    }
  }

  test("a prefix with an illegal character fails when the layout is built, before any store call") {
    val s = ledgerStore()
    val calls = s.callCount
    val e = err(LedgerLayout.checked("bad prefix", Dev, RunScope.Bounded))
    assert(e.isInstanceOf[StorageError.InvalidArgument] && e.message.contains("letters, digits"))
    assert(err(LedgerLayout.checked(
      "a/b",
      Dev,
      RunScope.Full
    )).isInstanceOf[StorageError.InvalidArgument])
    val accent = new String(Character.toChars(0x00e9))
    assert(LedgerLayout.checked(s"pre${accent}fix", Dev, RunScope.Full).isLeft)
    assert(s.callCount == calls, "validation touches no store")
  }

  test("an empty or null prefix is refused") {
    assert(LedgerLayout.checked("", Dev, RunScope.Bounded).isLeft)
    assert(LedgerLayout.checked(null, Dev, RunScope.Bounded).isLeft)
    assert(err(TableNames.of("", Dev, RunScope.Bounded, "run-ledger")).message.contains("prefix"))
  }

  test("the longest accepted prefix depends on the longest table name, not only the first") {
    // dev + bounded: '-dev-bounded-' is 13 characters; the longest logical names have 17
    assert(EntityLinkCache.LogicalName.length == 17 && ArtifactRegistry.LogicalName.length == 17)
    val longest = "p" * 225
    val l = ok(LedgerLayout.checked(longest, Dev, RunScope.Bounded))
    val names = ok(l.allTables).map(_.name)
    assert(names.map(_.length).max == 255 && names.forall(_.length <= 255))
    // one more character: the RunLedger name (shorter) is still valid, the others are not
    val over = new LedgerLayout("p" * 226, Dev, RunScope.Bounded)
    assert(over.runLedgerTable.isRight)
    assert(over.entityLinkCacheTable.isLeft && over.artifactRegistryTable.isLeft)
    assert(LedgerLayout.checked("p" * 226, Dev, RunScope.Bounded).isLeft)
  }

  test(
    "the boundary moves with the environment and scope (staging-bounded is 4 characters longer)"
  ) {
    assert(LedgerLayout.checked("p" * 221, Staging, RunScope.Bounded).isRight)
    assert(LedgerLayout.checked("p" * 222, Staging, RunScope.Bounded).isLeft)
  }

  test("from() validates the configured prefix and keeps the composed names distinct") {
    val good = StoreSettings("neptune.example", "acme_1", "vec-bucket", None)
    val names =
      for
        e <- DeploymentEnvironment.values.toVector
        s <- RunScope.values.toVector
        t <- ok(ok(LedgerLayout.from(good, e, s)).allTables)
      yield t.name
    assert(names.size == 20 && names.distinct.size == 20, "bounded and full never share a table")
    assert(names.contains("acme_1-dev-bounded-entity-link-cache"))
    assert(names.contains("acme_1-staging-full-artifact-registry"))
    val bad = StoreSettings("neptune.example", "bad prefix", "vec-bucket", None)
    assert(LedgerLayout.from(bad, Dev, RunScope.Full).isLeft)
  }

  test("every table has explicit string keys, and the sort key is sk") {
    val l = ok(LedgerLayout.checked("acme", Dev, RunScope.Bounded))
    val tables = ok(l.allTables)
    assert(tables.map(_.schema.sortKey).forall(_.contains("sk")))
    assert(
      tables.map(_.schema.partitionKey) == Vector(
        "runId",
        "entityId",
        "runId",
        "sessionId",
        "bundleId"
      ),
      "partition keys follow the access patterns of each table"
    )
  }

  test("the session and bundle tables follow the naming rule and fit the longest-prefix boundary") {
    val l = ok(LedgerLayout.checked("acme", Dev, RunScope.Bounded))
    assert(ok(l.querySessionTable).name == "acme-dev-bounded-query-session")
    assert(ok(l.evidenceBundleTable).name == "acme-dev-bounded-evidence-bundle")
    assert(QuerySessions.LogicalName.length <= 17 && EvidenceBundles.LogicalName.length <= 17)
    assert(ok(l.querySessionTable).schema == KeySchema("sessionId", Some("sk")))
    assert(ok(l.evidenceBundleTable).schema == KeySchema("bundleId", Some("sk")))
  }
