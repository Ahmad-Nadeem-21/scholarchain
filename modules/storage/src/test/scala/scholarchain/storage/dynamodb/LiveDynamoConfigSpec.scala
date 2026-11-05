package scholarchain.storage.dynamodb

import org.scalatest.funsuite.AnyFunSuite

/** The live DynamoDB spec refuses to run without an explicit opt-in and environment-supplied table
  * names. This checks the refusal rules without any environment, network or credential.
  */
class LiveDynamoConfigSpec extends AnyFunSuite:
  import LiveDynamoConfig.*

  private def env(kvs: (String, String)*): String => Option[String] = kvs.toMap.get

  private val good = Seq(
    OptIn -> "1",
    Region -> "us-east-1",
    OrdersTable -> "sc-dev-test-orders",
    FlatTable -> "sc-dev-test-flat"
  )

  test("without the opt-in nothing runs, whatever else is set") {
    assert(!enabled(env()) && load(env()).isLeft)
    assert(load(env(good.filterNot(_._1 == OptIn)*)).isLeft)
    assert(load(env(good.map((k, v) => if k == OptIn then k -> "true" else k -> v)*)).isLeft)
    assert(load(env((good :+ (OptIn -> "0")).toMap.toSeq*)).isLeft)
  }

  test("with the opt-in, the Region and both table names are required, and listed by name") {
    val e = load(env(OptIn -> "1")).left.getOrElse(Vector.empty)
    assert(e.exists(_.contains(Region)) && e.exists(_.contains(OrdersTable)) && e.exists(
      _.contains(FlatTable)
    ))
    assert(load(env(good*)) == Right(Config(
      "us-east-1",
      "sc-dev-test-orders",
      "sc-dev-test-flat",
      10000
    )))
  }

  test("a table name must be valid, contain test, and the two must differ") {
    def with_(k: String, v: String) = env(good.map((a, b) => if a == k then a -> v else a -> b)*)
    assert(load(with_(OrdersTable, "sc-dev-run-ledger")).isLeft)
    assert(load(with_(FlatTable, "sc dev test")).isLeft)
    assert(load(with_(FlatTable, "sc-dev-test-orders")).isLeft)
    assert(load(with_(OrdersTable, "ab")).isLeft)
  }

  test("the timeout is bounded and defaults only when absent") {
    def withTimeout(t: String) = env((good :+ (TimeoutMs -> t))*)
    assert(load(withTimeout("2500")).map(_.timeoutMs) == Right(2500))
    assert(load(withTimeout("99")).isLeft && load(withTimeout("600001")).isLeft)
    assert(load(withTimeout("fast")).isLeft)
  }

  test("the costly cases need the opt-in too") {
    assert(!costly(env(Costly -> "1")))
    assert(costly(env(OptIn -> "1", Costly -> "1")))
    assert(!costly(env(OptIn -> "1")))
  }

  test("the live spec class is tagged so that sbt check excludes it") {
    val spec = new DynamoStoreLiveSpec
    val tagged = spec.tags
    assert(spec.testNames.nonEmpty, "the live spec registers cases")
    assert(
      spec.testNames.forall(n => tagged.get(n).exists(_.contains("scholarchain.RequiresAws"))),
      "every live case carries the tag"
    )
  }
