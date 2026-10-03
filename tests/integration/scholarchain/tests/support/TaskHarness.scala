package scholarchain.tests.support

import java.io.ByteArrayInputStream
import java.lang.reflect.{InvocationHandler, InvocationTargetException, Method, Proxy}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{Path => HPath}
import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.{
  Counters as HCounters,
  JobID,
  MapContext,
  Mapper,
  ReduceContext,
  Reducer,
  TaskAttemptID,
  TaskID,
  TaskType
}
import org.apache.hadoop.mapreduce.lib.input.FileSplit
import org.apache.hadoop.mapreduce.lib.map.WrappedMapper
import org.apache.hadoop.mapreduce.lib.reduce.WrappedReducer
import org.apache.hadoop.mapreduce.task.TaskAttemptContextImpl

import scholarchain.hadoop.common.{CommonSettings, Counters, InputRoot, JobNames, JobSupport}
import scholarchain.hadoop.dblp.DblpRecordScanner

/** Drives the real hadoop mappers and reducers outside the LocalJobRunner (test-engineer, Phase 4
  * repair-05 finding #7).
  *
  * LocalJobRunner merges the values of one key in a deterministic order, so a job-level rerun can
  * never show a reducer whose output depends on value order. Here the test chooses the value order:
  * a mapper's output is captured, grouped by key, and fed to a reducer with the values of every key
  * in any order the test gives. Keys are delivered in Hadoop's sort order (Text byte order). As in
  * Hadoop, the value iterable hands out ONE reused Text object and can be iterated only once, so a
  * reducer that keeps references to values, or reads them twice, is exposed too.
  *
  * The contexts are dynamic proxies over Hadoop's MapContext and ReduceContext; every call that is
  * not modelled falls through to a TaskAttemptContextImpl over the job configuration, or fails
  * loudly (never silently). Reducer output goes through the reducer's own MultipleOutputs into a
  * FileOutputCommitter work directory below the given directory, and is read back as files.
  */
object TaskHarness:

  /** Captured output of one mapper run. */
  final case class MapOutput(pairs: Vector[(String, String)], counters: Map[String, Long]):
    /** Values grouped by key, keys in first-emission order, values in emission order. */
    def grouped: Vector[(String, Vector[String])] =
      val keys = pairs.map(_._1).distinct
      val by = pairs.groupMap(_._1)(_._2)
      keys.map(k => k -> by(k))

  /** Files written by one reducer run (path below the task work directory to bytes) and its
    * counters (group `scholarchain`).
    */
  final case class ReduceOutput(files: Map[String, Array[Byte]], counters: Map[String, Long]):
    def sameAs(o: ReduceOutput): Boolean =
      files.keySet == o.files.keySet &&
        files.forall((k, v) => java.util.Arrays.equals(v, o.files(k))) && counters == o.counters

    def describeDiff(o: ReduceOutput): String =
      val missing = files.keySet.diff(o.files.keySet)
      val extra = o.files.keySet.diff(files.keySet)
      val differ = files.keySet.intersect(o.files.keySet)
        .filter(k => !java.util.Arrays.equals(files(k), o.files(k)))
      val cdiff = (counters.keySet ++ o.counters.keySet).filter(k =>
        counters.get(k) != o.counters.get(k)
      ).map(k => s"$k ${counters.get(k)} vs ${o.counters.get(k)}")
      s"missing=$missing extra=$extra differing=$differ counters=$cdiff"

    /** Non-empty lines of every file whose path starts with `prefix`, in path order. */
    def lines(prefix: String): Vector[String] =
      files.toVector.filter(_._1.startsWith(prefix)).sortBy(_._1)
        .flatMap((_, b) => new String(b, UTF_8).split("\n").toVector.filter(_.nonEmpty))

  private val loader = classOf[ReduceContext[?, ?, ?, ?]].getClassLoader

  private def proxy[T](iface: Class[T], fallback: AnyRef)(
      handle: PartialFunction[(String, Array[AnyRef]), AnyRef]
  ): T =
    val h = new InvocationHandler:
      def invoke(self: AnyRef, m: Method, args0: Array[AnyRef]): AnyRef =
        val args = if args0 == null then Array.empty[AnyRef] else args0
        val k = (m.getName, args)
        if handle.isDefinedAt(k) then handle(k)
        else if m.getDeclaringClass.isInstance(fallback) then
          try m.invoke(fallback, args*)
          catch case e: InvocationTargetException => throw e.getCause
        else
          m.getName match
            case "toString" => "TaskHarness context"
            case "hashCode" => Int.box(System.identityHashCode(self))
            case "equals" => Boolean.box(self eq args(0))
            case n =>
              throw new UnsupportedOperationException(s"TaskHarness context does not model $n")
    Proxy.newProxyInstance(loader, Array[Class[?]](iface), h).asInstanceOf[T]

  private def attempt(t: TaskType): TaskAttemptID =
    new TaskAttemptID(new TaskID(new JobID("harness", 1), t, 0), 0)

  private def counterMap(c: HCounters): Map[String, Long] =
    c.getGroup(Counters.Group).iterator().asScala.map(x => x.getName -> x.getValue).toMap

  /** The configuration a real job of `jobName` would hand its tasks (JobSupport.newJob), with its
    * output directory at `out`.
    */
  def jobConf(base: Configuration, jobName: String, out: Path): Configuration =
    val common = CommonSettings.orThrow(CommonSettings.read(base))
    val job = JobSupport.newJob(base, jobName, common, 1, new HPath(out.toUri))
    val c = job.getConfiguration
    c.set(JobNames.Key, jobName)
    c

  /** Runs `mapper` over the given (offset, value bytes) records of `file`, as one split. */
  def map(
      mapper: Mapper[LongWritable, Text, Text, Text],
      conf: Configuration,
      file: Path,
      records: Vector[(Long, Array[Byte])]
  ): MapOutput =
    val hpath = new HPath(file.toUri)
    InputRoot.set(conf, Seq(hpath))
    val split = new FileSplit(hpath, 0L, Files.size(file), Array.empty[String])
    val counters = new HCounters()
    val out = Vector.newBuilder[(String, String)]
    val key = new LongWritable()
    val value = new Text()
    var i = -1
    val fallback = new TaskAttemptContextImpl(conf, attempt(TaskType.MAP))
    val ctx = proxy(classOf[MapContext[LongWritable, Text, Text, Text]], fallback) {
      case ("getConfiguration", _) => conf
      case ("getInputSplit", _) => split
      case ("getTaskAttemptID", _) => attempt(TaskType.MAP)
      case ("nextKeyValue", _) =>
        i += 1
        if i < records.size then
          key.set(records(i)._1)
          value.set(records(i)._2)
          java.lang.Boolean.TRUE
        else java.lang.Boolean.FALSE
      case ("getCurrentKey", _) => key
      case ("getCurrentValue", _) => value
      case ("write", Array(k, v)) =>
        out += (k.toString -> v.toString)
        null
      case ("getCounter", Array(g: String, n: String)) => counters.findCounter(g, n)
      case ("getCounter", Array(e: java.lang.Enum[?])) => counters.findCounter(e)
      case ("progress", _) => null
      case ("setStatus", _) => null
      case ("getStatus", _) => ""
      case ("getProgress", _) => java.lang.Float.valueOf(0f)
    }
    val wrapped = new WrappedMapper[LongWritable, Text, Text, Text]().getMapContext(ctx)
    mapper.run(wrapped)
    MapOutput(out.result(), counterMap(counters))

  /** Text-line records of a file as TextInputFormat gives them: offset of each line, line bytes. */
  def textLines(file: Path): Vector[(Long, Array[Byte])] =
    val bytes = Files.readAllBytes(file)
    val b = Vector.newBuilder[(Long, Array[Byte])]
    def emit(start: Int, end0: Int): Unit =
      val end = if end0 > start && bytes(end0 - 1) == '\r'.toByte then end0 - 1 else end0
      b += (start.toLong -> java.util.Arrays.copyOfRange(bytes, start, end))
    var start = 0
    bytes.indices.foreach { i =>
      if bytes(i) == '\n'.toByte then
        emit(start, i)
        start = i + 1
    }
    if start < bytes.length then emit(start, bytes.length)
    b.result()

  /** DBLP records of a whole file as DblpXmlInputFormat gives them for a single split. */
  def dblpRecords(file: Path, elements: Set[String], maxRecordBytes: Int)
      : Vector[(Long, Array[Byte])] =
    val bytes = Files.readAllBytes(file)
    val s = DblpRecordScanner.forSplit(
      new ByteArrayInputStream(bytes),
      0L,
      bytes.length.toLong,
      elements,
      maxRecordBytes
    )
    val rs = Iterator.continually(s.next()).takeWhile(_.isDefined).flatten.toVector
    (rs ++ s.unterminatedMarkup.toVector).map(r => r.offset -> r.bytes)

  /** Runs `reducer` over `groups` (key → values in the order to deliver them). Keys are delivered
    * in Text byte order whatever their order in `groups`. Output goes below `outDir`, which must
    * not exist yet.
    */
  def reduce(
      reducer: Reducer[Text, Text, NullWritable, Text],
      jobConfiguration: Configuration,
      groups: Vector[(String, Vector[String])],
      outDir: Path
  ): ReduceOutput =
    val conf = new Configuration(jobConfiguration)
    conf.set("mapreduce.output.fileoutputformat.outputdir", outDir.toUri.toString)
    val sorted = groups.sortWith((a, b) => new Text(a._1).compareTo(new Text(b._1)) < 0)
    val counters = new HCounters()
    val key = new Text()
    val value = new Text()
    var g = -1
    var current: java.util.Iterator[Text] = null
    val id = attempt(TaskType.REDUCE)
    val fallback = new TaskAttemptContextImpl(conf, id)
    def iteratorOf(vs: Vector[String]): java.util.Iterator[Text] =
      new java.util.Iterator[Text]:
        private var j = 0
        def hasNext: Boolean = j < vs.size
        def next(): Text =
          if j >= vs.size then throw new NoSuchElementException("values exhausted")
          value.set(vs(j))
          j += 1
          value
    val ctx = proxy(classOf[ReduceContext[Text, Text, NullWritable, Text]], fallback) {
      case ("getConfiguration", _) => conf
      case ("getTaskAttemptID", _) => id
      case ("nextKey", _) =>
        g += 1
        if g < sorted.size then
          key.set(sorted(g)._1)
          current = iteratorOf(sorted(g)._2)
          java.lang.Boolean.TRUE
        else java.lang.Boolean.FALSE
      case ("getCurrentKey", _) => key
      // Hadoop's value iterable returns the same single-pass iterator on every call.
      case ("getValues", _) =>
        val it = current
        new java.lang.Iterable[Text]:
          def iterator(): java.util.Iterator[Text] = it
      case ("write", _) =>
        throw new IllegalStateException("reducers must write through JsonOutputs only")
      case ("getCounter", Array(gr: String, n: String)) => counters.findCounter(gr, n)
      case ("getCounter", Array(e: java.lang.Enum[?])) => counters.findCounter(e)
      case ("progress", _) => null
      case ("setStatus", _) => null
      case ("getStatus", _) => ""
      case ("getProgress", _) => java.lang.Float.valueOf(0f)
    }
    val wrapped = new WrappedReducer[Text, Text, NullWritable, Text]().getReducerContext(ctx)
    reducer.run(wrapped)
    val attemptSegment = id.toString
    val files =
      if !Files.exists(outDir) then Map.empty[String, Array[Byte]]
      else
        val w = Files.walk(outDir)
        try
          w.iterator().asScala.filter(Files.isRegularFile(_))
            .filterNot(_.getFileName.toString.endsWith(".crc"))
            .map { p =>
              val rel = outDir.relativize(p).toString.replace('\\', '/')
              val i = rel.indexOf(attemptSegment + "/")
              val shown = if i < 0 then rel else rel.substring(i + attemptSegment.length + 1)
              shown -> Files.readAllBytes(p)
            }.toMap
        finally w.close()
    ReduceOutput(files, counterMap(counters))
