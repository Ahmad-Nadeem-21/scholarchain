package scholarchain.spark.graph

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.spark.testkit.LocalSpark

/** Real-data rehearsal defect (Phase 15, local n10000): Components.run threw "BigInteger would
  * overflow supported range" inside Dataset.checkpoint. Spark keeps the pre-checkpoint plan's size
  * estimate on the checkpointed relation, and an equi-join's default estimate is the product of its
  * children's estimates, so a loop that joins the previous iteration's checkpoint with itself
  * squares the estimate each iteration (exponent doubles) and overflows after about thirty
  * iterations whatever the data size. Checkpointer must hand back a relation whose size estimate
  * does not carry the lineage's estimate.
  */
class CheckpointStatsSpec extends AnyFunSuite:
  private lazy val ckpt: Checkpointer =
    LocalSpark.session.sparkContext.setCheckpointDir(LocalSpark.tempDir("ckpt-stats").toString)
    Checkpointer(3)

  test("checkpointing 45 self-joining iterations keeps the plan size estimate bounded") {
    val spark = LocalSpark.session
    import org.apache.spark.sql.functions.col
    var cur = ckpt(spark.range(3).toDF("id").withColumn("v", col("id")), 0)
    for i <- 1 to 45 do
      val other = cur.withColumnRenamed("v", "v2")
      val joined = cur.join(other, "id").select(col("id"), col("v"))
      cur = ckpt(joined, i)
    val bits = cur.queryExecution.optimizedPlan.stats.sizeInBytes.bitLength
    assert(bits < 1024, s"size estimate has $bits bits")
    assert(cur.count() == 3L)
  }
