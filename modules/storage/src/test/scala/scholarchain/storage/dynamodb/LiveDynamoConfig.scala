package scholarchain.storage.dynamodb

/** The opt-in and the settings of the live DynamoDB spec ([[DynamoStoreLiveSpec]]), read from
  * environment variables passed in as a function so the rules can be tested without an environment.
  *
  * Nothing is hardcoded and nothing runs by default:
  *   - `SCHOLARCHAIN_LIVE_DYNAMO` must be exactly `1` (the explicit opt-in);
  *   - `SCHOLARCHAIN_AWS_REGION` is the Region (the core configuration key);
  *   - `SCHOLARCHAIN_LIVE_DYNAMO_ORDERS_TABLE`: a table with string partition key `pk` and string
  *     sort key `sk`;
  *   - `SCHOLARCHAIN_LIVE_DYNAMO_FLAT_TABLE`: a table with string partition key `id` and no sort
  *     key;
  *   - optional `SCHOLARCHAIN_LIVE_DYNAMO_TIMEOUT_MS` (default 10000, in [100, 600000]);
  *   - optional `SCHOLARCHAIN_LIVE_DYNAMO_COSTLY=1` also runs the two cases that write about 2.5
  *     MB.
  *
  * Both table names must contain `test`, so that the spec can never be pointed at a ledger or
  * session table by a typo. The tables are provisioned by infra-engineer (Terraform); this spec
  * never creates, alters or deletes a table. Credentials come from the default provider chain, not
  * from a variable.
  */
object LiveDynamoConfig:
  val OptIn = "SCHOLARCHAIN_LIVE_DYNAMO"
  val Region = "SCHOLARCHAIN_AWS_REGION"
  val OrdersTable = "SCHOLARCHAIN_LIVE_DYNAMO_ORDERS_TABLE"
  val FlatTable = "SCHOLARCHAIN_LIVE_DYNAMO_FLAT_TABLE"
  val TimeoutMs = "SCHOLARCHAIN_LIVE_DYNAMO_TIMEOUT_MS"
  val Costly = "SCHOLARCHAIN_LIVE_DYNAMO_COSTLY"

  final case class Config(region: String, orders: String, flat: String, timeoutMs: Int)

  def enabled(env: String => Option[String]): Boolean = env(OptIn).contains("1")

  def costly(env: String => Option[String]): Boolean = enabled(env) && env(Costly).contains("1")

  /** The settings, or every reason the spec must not run (variable names only, never values). */
  def load(env: String => Option[String]): Either[Vector[String], Config] =
    if !enabled(env) then Left(Vector(s"$OptIn is not set to 1: the live DynamoDB spec is opt-in"))
    else
      def required(name: String): Either[String, String] =
        env(name).map(_.trim).filter(_.nonEmpty).toRight(s"$name is not set")
      def table(name: String): Either[String, String] =
        required(name).flatMap { t =>
          DynamoRules.checkTableName(t).left.map(_ => s"$name is not a valid table name").flatMap {
            _ =>
              Either.cond(t.toLowerCase.contains("test"), t, s"$name must contain 'test'")
          }
        }
      val timeout: Either[String, Int] = env(TimeoutMs) match
        case None => Right(10000)
        case Some(t) =>
          t.trim.toIntOption
            .filter(n =>
              n >= DynamoAdapters.MinCallTimeoutMs && n <= DynamoAdapters.MaxCallTimeoutMs
            )
            .toRight(s"$TimeoutMs must be a whole number in [100, 600000]")
      val region = required(Region)
      val orders = table(OrdersTable)
      val flat = table(FlatTable)
      val problems =
        Vector(region, orders, flat).collect { case Left(p) => p } ++ timeout.left.toOption
      val result =
        for
          r <- region
          o <- orders
          f <- flat
          t <- timeout
          _ <- Either.cond(o != f, (), s"$OrdersTable and $FlatTable must name different tables")
        yield Config(r, o, f, t)
      result.left.map(first => if problems.nonEmpty then problems else Vector(first))
