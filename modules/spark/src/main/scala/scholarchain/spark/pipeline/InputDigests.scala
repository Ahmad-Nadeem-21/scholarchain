package scholarchain.spark.pipeline

import java.io.{ObjectInputStream, ObjectOutputStream}
import java.security.MessageDigest

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.apache.spark.broadcast.Broadcast
import org.apache.spark.sql.SparkSession

import scholarchain.core.config.ConfigText
import scholarchain.core.ids.{Digest, InputKind, InputSnapshot}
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

  /** The visible files under `root`, sorted. Listing stops once `stopAfter` files are found, so the
    * result never holds more than `stopAfter` names (the caller treats a full result as possibly
    * truncated).
    */
  def files(
      conf: Configuration,
      root: String,
      stopAfter: Int,
      label: String = "inputs"
  ): Vector[String] =
    val p = new Path(root)
    val fs = p.getFileSystem(conf)
    if !fs.exists(p) then
      throw new IllegalArgumentException(s"$label: a configured input path does not exist")
    val st = fs.getFileStatus(p)
    if st.isFile then Vector(st.getPath.toString)
    else
      val it = fs.listFiles(p, true)
      val out = Vector.newBuilder[String]
      var found = 0
      while found < stopAfter && it.hasNext do
        val f = it.next().getPath
        // Skip hidden files and anything under a hidden directory.
        val rel = f.toString.stripPrefix(st.getPath.toString)
        if visible(f) && !rel.split("/").exists(s => s.startsWith("_") || s.startsWith("."))
        then
          out += f.toString
          found += 1
      out.result().sorted

  /** Input kinds whose path may be absent. Only `oversize-teams`: Hadoop's TeamPairJob creates its
    * `oversize-teams/` directory (LazyOutputFormat + MultipleOutputs) only when at least one
    * oversize team exists, so a run with none leaves no directory or S3 prefix. Every other kind is
    * required and a missing path stays an error (`files`). A missing optional path is an empty
    * input, counted as `input.<kind>.paths_missing` (Inputs.load) and visible in the run manifest
    * as a configured input with zero files.
    */
  val OptionalKinds: Set[String] = Set("oversize-teams")

  /** True when `kind` is optional and `root` does not exist (checked on the path's own Hadoop
    * FileSystem: file:// locally, s3:// on EMR).
    */
  def missingOptional(conf: Configuration, kind: String, root: String): Boolean =
    OptionalKinds.contains(kind) && {
      val p = new Path(root)
      !p.getFileSystem(conf).exists(p)
    }

  /** One configured input with its listed files: (input kind, configured path, files). */
  type Listed = (InputKind, String, Vector[String])

  /** The core InputKind of a Spark input kind string (InputPaths.all), by exact core parse
    * (`InputKind.parse`, case-sensitive wire value). There is no default: an unmapped kind is a
    * Left, which `list` reports before any file is listed or the run ID exists (Phase 7 D-13 item
    * 1). InputSnapshotRenderSpec checks that InputPaths.all uses exactly the InputKind wire values.
    */
  def inputKind(kind: String): Either[String, InputKind] =
    InputKind.parse(kind).left.map(e =>
      s"inputs: unmapped input kind ${ConfigText.escape(kind)}: $e"
    )

  /** Lists the files of every configured input and enforces the per-run file limit
    * (SparkJobSettings.maxInputFiles, Phase 6 backlog NIT-3). The limit counts files over all
    * configured paths together, as listed (a file reachable from two configured paths counts
    * twice), so it bounds both the driver-side file list and the (path, hash) pairs `compute`
    * collects. Listing stops at the first file past the limit: the driver never holds more than
    * `maxFiles + 1` names. Over the limit is a Left (a configuration error, exit 2); it is checked
    * before the run ID exists, so nothing is written.
    */
  def list(
      conf: Configuration,
      inputs: Vector[(String, String)],
      maxFiles: Int
  ): Either[Vector[String], Vector[Listed]] =
    val unmapped = inputs.map(_._1).distinct.flatMap(k => inputKind(k).left.toOption)
    if unmapped.nonEmpty then Left(unmapped)
    else
      val out = Vector.newBuilder[Listed]
      var total = 0
      var overAt: Option[String] = None
      val it = inputs.iterator
      while overAt.isEmpty && it.hasNext do
        val (kind, root) = it.next()
        val fs =
          if missingOptional(conf, kind, root) then Vector.empty[String]
          else files(conf, root, maxFiles - total + 1, s"inputs.$kind")
        total += fs.size
        if total > maxFiles then overAt = Some(s"inputs.$kind")
        else out += ((inputKind(kind).toOption.get, root, fs))
      overAt match
        case Some(at) =>
          Left(Vector(
            s"inputs: more than maxInputFiles = $maxFiles input files (limit passed while " +
              s"listing $at)"
          ))
        case None => Right(out.result())

  /** The task function for one run: a FileHasher over a broadcast of the driver's configuration.
    */
  def hasher(spark: SparkSession): FileHasher =
    val hconf = spark.sparkContext.hadoopConfiguration
    FileHasher(spark.sparkContext.broadcast(SerializableHadoopConf(new Configuration(hconf))))

  /** Digests of the inputs `list` returned (so at most `maxInputFiles` files in total). */
  def compute(
      spark: SparkSession,
      listed: Vector[Listed],
      snapshot: String,
      parallelism: Int
  ): Vector[RunInput] =
    val hconf = spark.sparkContext.hadoopConfiguration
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
      // Core render (D-13 item 1): byte-identical to the former `s"$snapshot#$kind"`, because
      // `kind` is InputKind.parse of that same wire string (InputSnapshotRenderSpec).
      RunInput(SourceType.Scholarchain, InputSnapshot.render(snapshot, kind), root, digest)
    }

  /** Source version of the semantic summaries (review m5): `ssv:v1:` + Digest.fields over the
    * logical config digest WITHOUT the run scope (EffectiveConfig.summaryConfigDigest, Phase 7) and
    * each input's (rendered input snapshot `<label>#<kind>`, content digest), sorted, as the lines
    * `<RunInput.snapshot>\t<RunInput.sha256>`. It is not the run ID: it does not change with the
    * code version, the attempt, the run scope, or the operational settings
    * (EffectiveConfig.OperationalJobKeys: output root, checkpoint directory and interval, shuffle
    * partitions, limits). It changes with any logical config change (including the metric version),
    * with any change to any input file's content or relative name, or to the snapshot label (the
    * `<label>` part of each rendered input snapshot), AND with any change to the configured input
    * paths: summaryConfigDigest includes the `job.inputs` section, so moving the same input bytes
    * to another location gives a new value (and a new run ID); summaryId is unaffected (D-02).
    * Content-only identity is an open backlog decision before Phase 12 (Phase 7 decisions.md D-14
    * item 2).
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
