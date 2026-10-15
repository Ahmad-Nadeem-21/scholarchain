package scholarchain.spark.pipeline

import java.io.{ObjectInputStream, ObjectOutputStream}
import java.security.MessageDigest

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.apache.spark.broadcast.Broadcast
import org.apache.spark.sql.SparkSession

import scholarchain.core.ids.Digest
import scholarchain.core.model.{RunInput, SourceType}

/** A Hadoop Configuration that can be broadcast (Configuration itself is not Serializable). It is
  * written with Hadoop's own Writable form and read back on the executor.
  */
final class SerializableHadoopConf(@transient var value: Configuration) extends Serializable:
  // Called reflectively by Java serialization (hence "unused" to the compiler).
  @scala.annotation.nowarn("msg=unused private member")
  private def writeObject(out: ObjectOutputStream): Unit =
    out.defaultWriteObject()
    value.write(out)

  @scala.annotation.nowarn("msg=unused private member")
  private def readObject(in: ObjectInputStream): Unit =
    in.defaultReadObject()
    value = new Configuration(false)
    value.readFields(in)

/** The per-file task of InputDigests: SHA-256 of one file's bytes. It holds only a broadcast
  * handle, never the configuration itself, so serializing a task (closure) carries no Hadoop
  * setting: credentials passed as `spark.hadoop.*` keys are not embedded in task binaries (review
  * m7). Executors fetch the broadcast value once.
  */
final class FileHasher(conf: Broadcast[SerializableHadoopConf]) extends Serializable:
  def apply(file: String): (String, String) =
    val p = new Path(file)
    val in = p.getFileSystem(conf.value.value).open(p)
    val md = MessageDigest.getInstance("SHA-256")
    try
      val buf = new Array[Byte](1 << 16)
      var n = in.read(buf)
      while n >= 0 do
        if n > 0 then md.update(buf, 0, n)
        n = in.read(buf)
    finally in.close()
    (file, md.digest().map(b => f"${b & 0xff}%02x").mkString)

/** Content digests of the run inputs, for the run manifest (the provenance root).
  *
  * Files are listed on the driver (metadata only; names starting with `_` or `.` are skipped, as
  * Spark skips them when reading). Each file is hashed by an executor task that streams its bytes
  * through SHA-256; only (path, hash) pairs return to the driver. The digest of one configured
  * input path is SHA-256 over the sorted lines `<path relative to the input>\t<file hash>`, so it
  * changes when any byte, file name, or file set changes.
  *
  * The executors read files with the driver's Hadoop configuration, shipped once as a broadcast
  * (FileHasher); no task closure contains it.
  */
object InputDigests:
  private def visible(p: Path): Boolean =
    val n = p.getName
    !n.startsWith("_") && !n.startsWith(".")

  def files(conf: Configuration, root: String): Vector[String] =
    val p = new Path(root)
    val fs = p.getFileSystem(conf)
    if !fs.exists(p) then throw new IllegalArgumentException(s"input path does not exist: $root")
    val st = fs.getFileStatus(p)
    if st.isFile then Vector(st.getPath.toString)
    else
      val it = fs.listFiles(p, true)
      val out = Vector.newBuilder[String]
      while it.hasNext do
        val f = it.next().getPath
        // Skip hidden files and anything under a hidden directory.
        val rel = f.toString.stripPrefix(st.getPath.toString)
        if visible(f) && !rel.split("/").exists(s => s.startsWith("_") || s.startsWith("."))
        then out += f.toString
      out.result().sorted

  /** The task function for one run: a FileHasher over a broadcast of the driver's configuration.
    */
  def hasher(spark: SparkSession): FileHasher =
    val hconf = spark.sparkContext.hadoopConfiguration
    FileHasher(spark.sparkContext.broadcast(SerializableHadoopConf(new Configuration(hconf))))

  def compute(
      spark: SparkSession,
      inputs: Vector[(String, String)],
      snapshot: String,
      parallelism: Int
  ): Vector[RunInput] =
    val hconf = spark.sparkContext.hadoopConfiguration
    val listed = inputs.map((kind, root) => (kind, root, files(hconf, root)))
    val all = listed.flatMap(_._3).distinct
    val hashes: Map[String, String] =
      if all.isEmpty then Map.empty
      else
        val hash = hasher(spark)
        // One (path, hash) pair per input file: bounded by the file count, not the data.
        spark.sparkContext.parallelize(all, math.max(1, math.min(parallelism, all.size)))
          .map(f => hash(f)).collect().toMap
    listed.map { (kind, root, fs) =>
      val rootPath = new Path(root)
      val qualified = rootPath.getFileSystem(hconf).makeQualified(rootPath).toString
      val lines = fs.map(f => s"${f.stripPrefix(qualified).stripPrefix("/")}\t${hashes(f)}")
      val digest = "sha256:" + Digest.sha256Hex(lines.mkString("\n").getBytes("UTF-8"))
      RunInput(SourceType.Scholarchain, s"$snapshot#$kind", root, digest)
    }

  /** Source version of the semantic summaries (review m5): `ssv:v1:` + Digest.fields over the
    * logical config digest and each input's (snapshot label, content digest), sorted. It is not the
    * run ID: it does not change with the code version, the attempt, input locations, or operational
    * settings. It changes with any logical config change (including the metric version) and with
    * any change to any input file's content or name, or to the snapshot label.
    *
    * It is metadata only (human decision D-02, Phase 6 repair-09): written per row as the
    * `sourceVersion` column (`<this>#<window>`) and in run metrics, and overwritten by the loader
    * on every load. It is NOT part of `summaryId` (Summaries.summaryId: entity ID, document type,
    * text hash, Summaries.FormatVersion), so a change here alone keeps every summary ID and needs
    * no re-embedding; only a changed summary text (or a FormatVersion bump) gives a new ID.
    */
  def summarySourceVersion(configDigest: String, inputs: Vector[RunInput]): String =
    val parts = inputs.map(i => s"${i.snapshot}\t${i.sha256}").sorted
    "ssv:v1:" + Digest.fields("scholarchain/spark/summary-source/v1", configDigest +: parts)
