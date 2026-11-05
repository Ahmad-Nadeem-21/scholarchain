package scholarchain.storage.dynamodb

import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

import org.scalatest.exceptions.TestCanceledException

import scholarchain.core.config.{AwsSettings, DeploymentEnvironment}
import scholarchain.core.model.RunScope
import scholarchain.storage.contract.*
import scholarchain.storage.dynamodb.AttrValue.*

/** The DynamoDB port contract run against the REAL adapter ([[SdkDynamoStore]]) in AWS.
  *
  * It is tagged `scholarchain.RequiresAws`, which `sbt check` excludes (`-l`), and it refuses to
  * run unless `SCHOLARCHAIN_LIVE_DYNAMO=1` and the table names come from the environment
  * ([[LiveDynamoConfig]]). It is NOT run by the work order that wrote it; a human enables it for a
  * bounded dev run, for example (the build's `Test / testOptions` excludes the tag with `-l`, and
  * an exclusion beats an inclusion, so the run replaces that option for one session):
  * {{{
  * export SCHOLARCHAIN_LIVE_DYNAMO=1 SCHOLARCHAIN_AWS_REGION=&lt;region&gt;
  * export SCHOLARCHAIN_LIVE_DYNAMO_ORDERS_TABLE=&lt;orders test table&gt;
  * export SCHOLARCHAIN_LIVE_DYNAMO_FLAT_TABLE=&lt;flat test table&gt;
  * sbt 'set storage / Test / testOptions := Seq(Tests.Argument(TestFrameworks.ScalaTest, "-n", "scholarchain.RequiresAws", "-oD"))' "storage/testOnly *DynamoStoreLiveSpec"
  * }}}
  *
  * Required tables (infra-engineer; no TTL needed, billing on-demand): `orders` with string key
  * `pk` and string sort key `sk`, `flat` with string key `id` only. They are scratch test tables in
  * `dev`, not the ledger tables.
  *
  * What it leaves behind. The contract deletes nothing (the port has no delete). Every item is
  * written under a partition key that starts with the run's unique prefix
  * `live-<epoch millis>-<random hex>-h<n>|c<k>|`, so runs and cases never touch each other's items.
  * A full run leaves roughly 100 to 200 small items in each table (plus two ~400 KB / ~1 MB cases
  * only when `SCHOLARCHAIN_LIVE_DYNAMO_COSTLY=1`). Removing them is a human decision with a
  * resource inventory (escalation rule 2), or a Terraform replacement of the scratch tables.
  *
  * Capabilities, honestly. It declares only [[Capability.OversizeUpdateOrder]]: the live run is
  * what settles D-22 Q-A (does the service report an oversize merged `UpdateItem` before or after
  * it evaluates the condition?). It does NOT declare `Counters` (the adapter does not count),
  * `FaultInjection` (a real service cannot be told to fail), `ControllableClock`, `TinyLimits`,
  * `Inspection`, `SeededFixture`; those cases are listed as IGNORED by name. `PureRules` cases
  * touch no store and run in `sbt check` against the fake, so they are not repeated here. `Costly`
  * is declared only with `SCHOLARCHAIN_LIVE_DYNAMO_COSTLY=1`.
  *
  * Also here: the QueryRef item-equality round trip (review-report-05 Q3), and the atomic pair
  * write.
  */
class DynamoStoreLiveSpec extends DynamoStoreContract:
  import DynamoStoreLiveSpec.*

  override def contractTags: Seq[org.scalatest.Tag] = Seq(RequiresAws)

  override def capabilities: Set[Capability] =
    Set(Capability.OversizeUpdateOrder) ++
      Option.when(LiveDynamoConfig.costly(sys.env.get))(Capability.Costly)

  protected def newHarness(): DynamoHarness = harness()

  test(
    "QueryRef-shaped item: a real round trip returns an item equal to the one written (Q3)",
    RequiresAws
  ) {
    val h = harness()
    val queryId = s"${h.prefix}qi:v1:" + "a" * 64
    val ref = QueryRef(
      queryId,
      s"${h.prefix}qs:v1:" + "b" * 64,
      RunScope.Bounded,
      DeploymentEnvironment.Dev,
      createdAt = 1730000000L,
      expiresAt = 1730086400L
    )
    // The same attribute names, types and values as the query-session table's QueryRef item, in the
    // pk/sk key attributes of the scratch table.
    val written = DynamoItem(
      ref.toItem.attributes - QuerySessions.PartitionKey - QuerySessions.SortKey ++ Map(
        "pk" -> S(queryId),
        "sk" -> S(QueryRef.Sort)
      )
    )
    assert(ok(h.store.putIfAbsent(h.orders, written)) == WriteResult.Applied(written))
    val back = ok(h.store.get(h.orders, ItemKey(queryId, Some(QueryRef.Sort))))
    assert(back.contains(written), "the stored item must equal the written item (numbers, strings)")
    assert(back.map(_.contentHash) == Some(written.contentHash))
    // A repeat is a failed condition whose ALL_OLD item equals the item (how QueryRefs recognises
    // its own earlier write)
    assert(ok(h.store.putIfAbsent(h.orders, written)) == WriteResult.ConditionFailed(Some(written)))
  }

  test(
    "the atomic pair write: both items in one transaction, a second try writes nothing",
    RequiresAws
  ) {
    val h = harness()
    val store = h.store match
      case a: AtomicPairWrite => a
      case other => fail(s"the live store must offer AtomicPairWrite, got ${other.getClass}")
    val a = DynamoItem(Map("pk" -> S(h.prefix + "pair-a"), "sk" -> S("x"), "v" -> S("1")))
    val b = DynamoItem(Map("pk" -> S(h.prefix + "pair-b"), "sk" -> S("x"), "v" -> S("1")))
    assert(ok(store.putPairIfAbsent(h.orders, a, b)))
    assert(ok(h.store.get(h.orders, ItemKey(h.prefix + "pair-a", Some("x")))).contains(a))
    assert(ok(h.store.get(h.orders, ItemKey(h.prefix + "pair-b", Some("x")))).contains(b))
    val c = DynamoItem(Map("pk" -> S(h.prefix + "pair-c"), "sk" -> S("x"), "v" -> S("1")))
    assert(!ok(store.putPairIfAbsent(h.orders, a, c)), "an existing item cancels the transaction")
    assert(
      ok(h.store.get(h.orders, ItemKey(h.prefix + "pair-c", Some("x")))).isEmpty,
      "all or nothing"
    )
  }

object DynamoStoreLiveSpec:
  private val cases = new AtomicInteger(0)
  private val runId: String =
    val bytes = new Array[Byte](4)
    new SecureRandom().nextBytes(bytes)
    s"live-${System.currentTimeMillis}-${bytes.map(b => f"$b%02x").mkString}"

  /** One shared adapter for the whole run (closed at JVM exit). Built only after the opt-in and the
    * settings have been checked; building it makes no call (credentials are resolved lazily by the
    * SDK on the first request).
    */
  private lazy val adapter: Either[Vector[String], (LiveDynamoConfig.Config, SdkDynamoStore)] =
    LiveDynamoConfig.load(sys.env.get).flatMap { cfg =>
      DynamoAdapters.fromConfig(AwsSettings(cfg.region, ""), cfg.timeoutMs).map { s =>
        sys.addShutdownHook(s.close())
        (cfg, s)
      }
    }

  /** A fresh harness with its own key prefix; cancels the case (never fails, never runs) when the
    * opt-in or a setting is missing.
    */
  def harness(): DynamoHarness =
    adapter match
      case Left(problems) =>
        throw new TestCanceledException(
          "live DynamoDB spec not run: " + problems.mkString("; "),
          0
        )
      case Right((cfg, sdk)) =>
        new DynamoHarness:
          val orders: TableDef = TableDef(cfg.orders, KeySchema("pk", Some("sk")))
          val flat: TableDef = TableDef(cfg.flat, KeySchema("id", None))
          def store: DynamoStore = sdk
          override val prefix: String = s"$runId-h${cases.incrementAndGet()}|"
