package scholarchain.hadoop.common

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{FileSystem, Path}
import org.apache.hadoop.io.{NullWritable, Text, WritableComparator}
import org.apache.hadoop.mapreduce.{Job, Partitioner, TaskInputOutputContext}
import org.apache.hadoop.mapreduce.lib.input.FileInputFormat
import org.apache.hadoop.mapreduce.lib.output.{
  FileOutputFormat,
  LazyOutputFormat,
  MultipleOutputs,
  TextOutputFormat
}

import scholarchain.core.model.SourceType

/** Shuffle keys are `Text` of the form `<kind>\t<id>[\t<more>]`. The kind selects the reducer
  * branch; the remainder identifies the entity. Values are JSON documents (`Text`).
  */
object Keys:
  val Sep = '\t'
  def of(kind: String, parts: String*): Text = new Text((kind +: parts).mkString(Sep.toString))
  def kind(k: Text): String =
    val s = k.toString
    val i = s.indexOf(Sep)
    if i < 0 then s else s.substring(0, i)

  /** Zero-padded offset, so offsets sort numerically inside text keys. */
  def offset(o: Long): String = f"$o%020d"

/** Explicit partition strategy for every job: a stable hash of the complete shuffle key, modulo the
  * configured reducer count. `WritableComparator.hashBytes` depends only on the key bytes, so a key
  * always lands in the same partition for the same reducer count, on any JVM and any run.
  */
class StableKeyPartitioner extends Partitioner[Text, Text]:
  override def getPartition(key: Text, value: Text, numPartitions: Int): Int =
    (WritableComparator.hashBytes(key.getBytes, key.getLength) & Int.MaxValue) % numPartitions

/** Writes JSON lines under named subdirectories of the job output directory. Every file is
  * `<dir>/part-r-NNNNN` (reducers) or `<dir>/part-m-NNNNN` (mappers).
  */
final class JsonOutputs(ctx: TaskInputOutputContext[?, ?, NullWritable, Text]):
  private val mos = new MultipleOutputs[NullWritable, Text](ctx)
  private val line = new Text()
  def write(dir: String, json: String): Unit =
    line.set(json)
    mos.write(JobSupport.NamedOutput, NullWritable.get(), line, dir + "/part")
  def close(): Unit = mos.close()

object OutputDirs:
  /** `<kind>/dataset=<source>/snapshot=<snapshot>`: the partitioned layout Spark reads. */
  def of(kind: String, ds: SourceType, snapshot: String): String =
    s"$kind/dataset=${ds.wire}/snapshot=$snapshot"

/** Counter values of one finished job. */
final case class JobResult(
    jobName: String,
    outputDir: String,
    skipped: Boolean,
    counters: Map[String, Long]
)

object JobSupport:
  val NamedOutput = "records"

  /** Run IDs contain ':' (`run:v1:<hex>`), which Hadoop paths do not allow in a segment. */
  def runSegment(runId: String): String = "run=" + runId.replace(':', '_')

  /** `<output-root>/run=<run id>/<job name>`. Dataset and snapshot partition directories sit below
    * it (see OutputDirs). One run ID names one immutable set of inputs (core RunId), so the path is
    * idempotent: the same run always writes the same directory.
    */
  def outputDir(common: CommonSettings, jobName: String): Path =
    new Path(runDir(common), jobName)

  /** `<output-root>/run=<run id>`: the run directory holding every job directory of the run. */
  def runDir(common: CommonSettings): Path =
    new Path(common.outputRoot, runSegment(common.runId))

  enum GuardResult:
    case Run, AlreadyComplete

  /** Idempotency rule. A directory with `_SUCCESS` was written by a completed run with the same run
    * ID (hence the same inputs): the job is skipped. A directory without `_SUCCESS` is a partial
    * output: the job fails and a human decides; nothing is deleted or overwritten automatically.
    */
  def guard(conf: Configuration, dir: Path): GuardResult =
    val fs = dir.getFileSystem(conf)
    if !fs.exists(dir) then GuardResult.Run
    else if fs.exists(new Path(dir, "_SUCCESS")) then GuardResult.AlreadyComplete
    else
      throw new IllegalStateException(
        s"output directory $dir exists without _SUCCESS (partial output of an earlier attempt); " +
          "refusing to overwrite. Inspect it and remove it through the approved cleanup path, " +
          "or start a new attempt (new run ID)."
      )

  /** Creates a job with the shared settings: compressed intermediate output with the configured
    * codec, the stable partitioner, the configured reducer count, and lazy JSON-lines outputs.
    */
  def newJob(
      conf: Configuration,
      jobName: String,
      common: CommonSettings,
      reducers: Int,
      out: Path
  ): Job =
    val job = Job.getInstance(conf, s"scholarchain-$jobName")
    job.setJarByClass(classOf[StableKeyPartitioner])
    val jc = job.getConfiguration
    jc.setBoolean("mapreduce.map.output.compress", true)
    jc.set("mapreduce.map.output.compress.codec", common.intermediateCodec)
    jc.setBoolean("mapreduce.input.fileinputformat.input.dir.recursive", true)
    job.setMapOutputKeyClass(classOf[Text])
    job.setMapOutputValueClass(classOf[Text])
    job.setOutputKeyClass(classOf[NullWritable])
    job.setOutputValueClass(classOf[Text])
    job.setPartitionerClass(classOf[StableKeyPartitioner])
    job.setNumReduceTasks(reducers)
    LazyOutputFormat.setOutputFormatClass(job, classOf[TextOutputFormat[NullWritable, Text]])
    MultipleOutputs.addNamedOutput(
      job,
      NamedOutput,
      classOf[TextOutputFormat[NullWritable, Text]],
      classOf[NullWritable],
      classOf[Text]
    )
    FileOutputFormat.setOutputPath(job, out)
    job

  def run(job: Job, jobName: String, out: Path): JobResult =
    if !job.waitForCompletion(true) then
      throw new IllegalStateException(s"job $jobName failed: ${job.getStatus.getFailureInfo}")
    val group = job.getCounters.getGroup(Counters.Group)
    val counters = group.iterator().asScala.map(c => c.getName -> c.getValue).toMap
    JobResult(jobName, out.toString, skipped = false, counters)

  def skipped(jobName: String, out: Path): JobResult =
    JobResult(jobName, out.toString, skipped = true, Map.empty)

  /** Adds the job's input paths and stores their input root (InputRoot), which mappers use to
    * locate rejects.
    */
  def addInputs(job: Job, inputs: Seq[String]): Unit =
    val paths = inputs.map(new Path(_))
    paths.foreach(p => FileInputFormat.addInputPath(job, p))
    InputRoot.set(job.getConfiguration, paths)

  /** Lists the input directories that exist (for chaining jobs on earlier outputs). */
  def existing(conf: Configuration, paths: Seq[Path]): Seq[Path] =
    paths.filter(p => FileSystem.get(p.toUri, conf).exists(p))
