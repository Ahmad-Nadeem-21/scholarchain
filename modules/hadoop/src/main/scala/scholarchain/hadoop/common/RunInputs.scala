package scholarchain.hadoop.common

import java.nio.charset.StandardCharsets

import scala.jdk.CollectionConverters.*
import scala.util.Try

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path

import upickle.default.ReadWriter

import scholarchain.core.ids.ContentHash
import scholarchain.core.model.SourceType

/** One configured input kind and its paths (relative to the run's input root, sorted). */
final case class RunInputPaths(kind: String, paths: Vector[String]) derives ReadWriter

/** One source dataset's snapshot label. */
final case class RunSnapshot(dataset: String, snapshot: String) derives ReadWriter

/** The inputs a run directory was written from (`hadoop-run-inputs-v1`, owned by hadoop-engineer).
  * Human-approved decision (Phase 4, repair-05): inputs check plus documentation.
  *
  * @param inputs
  *   every `scholarchain.hadoop.input.<kind>` setting the caller gave, plus `dblp.dtd-path`, by
  *   kind; each path relative to the input root (InputRoot.compute over all of them), so the record
  *   holds no machine-specific absolute path
  * @param snapshots
  *   every configured `scholarchain.hadoop.snapshot.<dataset>` label
  * @param settingsDigest
  *   ContentHash over the settings in `digestedSettings` (`key=value`, or `key` when unset)
  * @param digestedSettings
  *   the setting keys that decide the logical output. Run ID, output root, reducer counts, the
  *   intermediate codec, and Hadoop split sizes are execution parameters: they do not change the
  *   logical output (reducer-count independence is tested), so they are not part of the record.
  */
final case class RunInputsRecord(
    recordSchemaVersion: String,
    runId: String,
    inputs: Vector[RunInputPaths],
    snapshots: Vector[RunSnapshot],
    settingsDigest: String,
    digestedSettings: Vector[String]
) derives ReadWriter

/** Rerun safety for a run directory (Phase 4 repair-05, finding #4).
  *
  * A run ID names one immutable input set, but nothing stopped a rerun with the same run ID and
  * other inputs from skipping completed jobs and mixing outputs. The first pipeline run into a run
  * directory writes `<run dir>/_RUN_INPUTS.json`; every later run into it compares its own record
  * with that file before any job is skipped or started, and fails on a difference.
  *
  * Byte-identity across output roots and machines: input paths are recorded relative to the input
  * root (the deepest directory containing every input path, the rule of InputRoot and D12), never
  * as absolute paths, and the run directory's own location is not recorded. Consequence (residual
  * risk, documented): the same relative input layout under a different input root is accepted as
  * the same inputs; the run ID, derived from the run manifest with content hashes, is what names
  * the input content. Inputs on different file systems share no root and are recorded as full URIs.
  */
object RunInputs:
  val SchemaVersion = "hadoop-run-inputs-v1"
  val FileName = "_RUN_INPUTS.json"

  /** Settings that change the logical output (other than inputs and snapshots). */
  val DigestedSettings: Vector[String] = Vector(
    SettingKeys.DblpRecordElements,
    SettingKeys.DblpSelectedTypes,
    SettingKeys.DblpMaxRecordBytes,
    SettingKeys.DblpMaxPrologueBytes,
    SettingKeys.MaxTeamSize,
    SettingKeys.MaxBlockSize,
    SettingKeys.BlockingFamilies,
    SettingKeys.MaxIdentifierGroupSize
  )

  private val InputPrefix = SettingKeys.Prefix + "input."

  private def list(v: String): Vector[String] = v.split(",").toVector.map(_.trim).filter(_.nonEmpty)

  /** The record of `conf` (the caller's configuration, before the pipeline adds defaults). */
  def of(conf: Configuration, common: CommonSettings): RunInputsRecord =
    val configured = conf.getPropsWithPrefix(InputPrefix).asScala.toVector
      .map((k, v) => k -> list(v)).filter(_._2.nonEmpty)
    val dtd = Option(conf.get(SettingKeys.DblpDtdPath)).map(list).filter(_.nonEmpty)
      .map("dblp.dtd-path" -> _)
    val kinds = (configured ++ dtd.toVector).sortBy(_._1)
    val root = InputRoot.compute(conf, kinds.flatMap(_._2).map(new Path(_)))
    val inputs = kinds.map((k, ps) =>
      RunInputPaths(k, ps.map(p => InputRoot.relativeTo(conf, root, new Path(p))).sorted)
    )
    val snapshots = SourceType.values.toVector.flatMap(ds =>
      Option(conf.get(SettingKeys.snapshot(ds))).map(_.trim).filter(_.nonEmpty)
        .map(RunSnapshot(ds.wire, _))
    ).sortBy(_.dataset)
    val settings = DigestedSettings.map(k =>
      Option(conf.get(k)).map(_.trim).filter(_.nonEmpty).fold(k)(v => s"$k=$v")
    )
    RunInputsRecord(
      SchemaVersion,
      common.runId,
      inputs,
      snapshots,
      ContentHash.of(settings.mkString("\n")),
      DigestedSettings
    )

  def encode(r: RunInputsRecord): String = upickle.default.write(r, indent = 2) + "\n"

  /** Field-by-field differences of two records (empty when they are equal). */
  def differences(recorded: RunInputsRecord, now: RunInputsRecord): Vector[String] =
    def d[A](name: String, a: A, b: A) =
      Option.when(a != b)(s"$name: recorded ${render(a)}, now ${render(b)}")
    Vector(
      d("recordSchemaVersion", recorded.recordSchemaVersion, now.recordSchemaVersion),
      d("runId", recorded.runId, now.runId),
      d("inputs", recorded.inputs, now.inputs),
      d("snapshots", recorded.snapshots, now.snapshots),
      d("settingsDigest", recorded.settingsDigest, now.settingsDigest),
      d("digestedSettings", recorded.digestedSettings, now.digestedSettings)
    ).flatten

  private def render(a: Any): String = a match
    case v: Vector[?] => v.map {
        case RunInputPaths(k, ps) => s"$k=${ps.mkString(",")}"
        case RunSnapshot(ds, s) => s"$ds=$s"
        case x => x.toString
      }.mkString("[", "; ", "]")
    case x => x.toString

  /** Writes the record into a new run directory, or checks it against the one already there. Fails
    * (IllegalStateException) when the recorded inputs differ, when the record is unreadable, or
    * when the run directory already holds job output but no record (written before this check
    * existed, or by direct job invocations): such a directory cannot be shown to match.
    */
  def checkOrWrite(conf: Configuration, common: CommonSettings, jobNames: Seq[String]): Unit =
    val runDir = JobSupport.runDir(common)
    val file = new Path(runDir, FileName)
    val fs = file.getFileSystem(conf)
    val now = of(conf, common)
    if fs.exists(file) then
      val in = fs.open(file)
      val text =
        try new String(in.readAllBytes(), StandardCharsets.UTF_8)
        finally in.close()
      val recorded = Try(upickle.default.read[RunInputsRecord](text)).toEither.left.map(e =>
        new IllegalStateException(s"$file is not a readable $SchemaVersion record: ${e.getMessage}")
      ).fold(e => throw e, identity)
      val diffs = differences(recorded, now)
      if diffs.nonEmpty then
        throw new IllegalStateException(
          s"run directory $runDir was written from different inputs than this run; nothing was " +
            s"skipped or started. ${diffs.mkString("; ")}. A run ID names one immutable input " +
            "set: use a new run ID (a new run manifest) for new inputs or settings."
        )
    else
      val existingJobs =
        if !fs.exists(runDir) then Vector.empty
        else fs.listStatus(runDir).toVector.map(_.getPath.getName).filter(jobNames.contains)
      if existingJobs.nonEmpty then
        throw new IllegalStateException(
          s"run directory $runDir holds output of ${existingJobs.sorted.mkString(", ")} but no " +
            s"$FileName, so its inputs cannot be checked; nothing was skipped or started. " +
            "Use a new run ID, or inspect the directory and remove it through the approved " +
            "cleanup path."
        )
      val out = fs.create(file, false)
      try out.write(encode(now).getBytes(StandardCharsets.UTF_8))
      finally out.close()
