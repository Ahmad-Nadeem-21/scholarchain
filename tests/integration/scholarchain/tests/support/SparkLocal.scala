package scholarchain.tests.support

import org.apache.spark.sql.{DataFrame, Row, SparkSession}
import org.apache.spark.sql.types.*

/** One local Spark session per forked test JVM for the tests/ tree (test-engineer).
  *
  * Modeled on modules/spark's test-only LocalSpark (not on this project's classpath). On Windows
  * without Hadoop native binaries, LocalMr.init() initializes Hadoop's Shell on its portable code
  * paths, and the permission-less local FileSystem from LocalMr is installed for `file:`.
  * Production code never uses this object.
  */
object SparkLocal:
  private val isWindows: Boolean =
    Option(System.getProperty("os.name")).exists(_.startsWith("Windows"))

  lazy val session: SparkSession =
    LocalMr.init()
    val b = SparkSession.builder()
      .master("local[2]")
      .appName("scholarchain-cross-module-spark-tests")
      .config("spark.ui.enabled", "false")
      .config("spark.sql.shuffle.partitions", "4")
      .config("spark.default.parallelism", "4")
      .config("spark.sql.session.timeZone", "UTC")
      .config("spark.driver.host", "127.0.0.1")
      .config("spark.driver.bindAddress", "127.0.0.1")
      // Spark 4 session artifact isolation gives each task an ExecutorClassLoader that asks the
      // driver's artifact file server for every class Janino probes (for example
      // `...expressions.Object`). On Windows that loopback stream intermittently never completes
      // and a task hangs forever (observed in this tree, Phase 6 follow-up). No test here adds
      // session artifacts, so isolation is switched off for the local test session only.
      .config("spark.sql.artifact.isolation.enabled", "false")
    val withFs =
      if isWindows then
        b.config("spark.hadoop.fs.file.impl", classOf[TestPermissionlessLocalFs].getName)
          .config("spark.hadoop.fs.file.impl.disable.cache", "true")
      else b
    val s = withFs.getOrCreate()
    s.sparkContext.setLogLevel("WARN")
    s

/** Small hand-written graphs as DataFrames, in the conventions of scholarchain.spark.graph:
  * vertices (gk, id), edges (gk, a, b, w). Collecting these few-row results is how tests check
  * them.
  */
object SparkGraphs:
  private def spark = SparkLocal.session

  val VertexSchema: StructType =
    StructType(Seq(StructField("gk", StringType, false), StructField("id", StringType, false)))

  val EdgeSchema: StructType = StructType(Seq(
    StructField("gk", StringType, false),
    StructField("a", StringType, false),
    StructField("b", StringType, false),
    StructField("w", LongType, false)
  ))

  val QuerySchema: StructType = StructType(Seq(
    StructField("queryId", StringType, false),
    StructField("gk", StringType, false),
    StructField("source", StringType, false),
    StructField("target", StringType, false)
  ))

  val CommunitySchema: StructType = StructType(Seq(
    StructField("gk", StringType, false),
    StructField("id", StringType, false),
    StructField("community", StringType, false)
  ))

  def of(schema: StructType, rows: Seq[Row], partitions: Int = 2): DataFrame =
    spark.createDataFrame(spark.sparkContext.parallelize(rows, partitions), schema)

  def vertices(gk: String, ids: Seq[String], partitions: Int = 2): DataFrame =
    of(VertexSchema, ids.map(Row(gk, _)), partitions)

  /** Weighted undirected edges (x, y, w), one row per vertex pair. */
  def edges(gk: String, es: Seq[(String, String, Long)], partitions: Int = 2): DataFrame =
    of(EdgeSchema, es.map((x, y, w) => Row(gk, x, y, w)), partitions)

  /** Unit-weight edges. */
  def unit(gk: String, es: Seq[(String, String)], partitions: Int = 2): DataFrame =
    edges(gk, es.map((x, y) => (x, y, 1L)), partitions)

  def communities(gk: String, cs: Seq[(String, String)]): DataFrame =
    of(CommunitySchema, cs.map((id, c) => Row(gk, id, c)))

  /** (gk, id) -> value of `column`. */
  def byVertex[A](df: DataFrame, column: String): Map[(String, String), A] =
    df.select("gk", "id", column).collect()
      .map(r => (r.getString(0), r.getString(1)) -> r.get(2).asInstanceOf[A]).toMap
