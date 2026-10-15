package scholarchain.spark.testkit

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.types.*

/** Small hand-written graphs as DataFrames (test only). Collecting results of these few-row frames
  * to the driver is how the tests check them; production code never does that.
  */
object Frames:
  private def spark = LocalSpark.session

  def of(schema: StructType, rows: Seq[Row]): DataFrame =
    spark.createDataFrame(spark.sparkContext.parallelize(rows, 2), schema)

  val VertexSchema: StructType =
    StructType(Seq(StructField("gk", StringType, false), StructField("id", StringType, false)))

  val EdgeSchema: StructType = StructType(Seq(
    StructField("gk", StringType, false),
    StructField("a", StringType, false),
    StructField("b", StringType, false),
    StructField("w", LongType, false)
  ))

  def vertices(gk: String, ids: String*): DataFrame = of(VertexSchema, ids.map(Row(gk, _)))

  /** Undirected edges "x-y" with weight 1, or (x, y, w) tuples. */
  def edges(gk: String, es: String*): DataFrame =
    of(
      EdgeSchema,
      es.map { e =>
        val Array(x, y) = e.split("-")
        Row(gk, x, y, 1L)
      }
    )

  def weighted(gk: String, es: (String, String, Long)*): DataFrame =
    of(EdgeSchema, es.map((x, y, w) => Row(gk, x, y, w)))

  /** (gk, id) -> value of `column` from a result frame. */
  def byVertex[A](df: DataFrame, column: String): Map[(String, String), A] =
    df.select("gk", "id", column).collect()
      .map(r => (r.getString(0), r.getString(1)) -> r.get(2).asInstanceOf[A]).toMap
