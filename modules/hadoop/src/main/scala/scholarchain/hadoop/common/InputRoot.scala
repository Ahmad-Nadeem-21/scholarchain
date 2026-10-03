package scholarchain.hadoop.common

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.apache.hadoop.mapreduce.InputSplit
import org.apache.hadoop.mapreduce.lib.input.FileSplit

/** The job's input root and the input-file locator written into rejects and flags (Phase 4
  * repair-03, D12).
  *
  * The input root is the deepest directory that contains every configured input path of the job:
  * the longest common prefix of their parent directories (a path with glob characters contributes
  * the directories before its first glob segment). A reject's `inputFile` is the path of its input
  * file relative to that root, for example `2024-01/dblp.xml` and `2024-02/dblp.xml` for two inputs
  * `in/2024-01/dblp.xml` and `in/2024-02/dblp.xml`, or `sample.xml` for one input file. So:
  *   - two input files never share a locator (each file has one relative path below the root);
  *   - the locator holds no machine-specific absolute path, so runs over the same input layout in
  *     another directory write byte-identical rejects.
  *
  * When the inputs share no root (different schemes or authorities, for example two buckets), the
  * locator is the file's full qualified URI: still unique, but location-dependent.
  *
  * The driver computes the root (`set`) and stores it in the job configuration; tasks read it
  * (`locator`). No task computes it, so every task of a job uses the same root.
  */
object InputRoot:
  /** Internal job setting holding the qualified root URI ("" when the inputs share no root). */
  val Key = "scholarchain.hadoop.internal.input-root"

  private val GlobChars = "*?[]{}\\"

  private final case class Loc(scheme: String, authority: String, segments: Vector[String])

  /** A path with a scheme is used as given; one without is qualified against its file system. */
  private def loc(conf: Configuration, p: Path): Loc =
    val q =
      if p.toUri.getScheme != null then p.toUri else p.getFileSystem(conf).makeQualified(p).toUri
    Loc(
      Option(q.getScheme).getOrElse(""),
      Option(q.getAuthority).getOrElse(""),
      Option(q.getPath).getOrElse("").split('/').toVector.filter(_.nonEmpty)
    )

  /** The directory part of an input path: its parent, or the segments before its first glob. */
  private def directoryOf(l: Loc): Loc =
    val firstGlob = l.segments.indexWhere(_.exists(c => GlobChars.indexOf(c) >= 0))
    val dirs = if firstGlob >= 0 then l.segments.take(firstGlob) else l.segments.dropRight(1)
    l.copy(segments = dirs)

  private def render(l: Loc): String =
    val auth = if l.authority.isEmpty then "" else "//" + l.authority
    val scheme = if l.scheme.isEmpty then "" else l.scheme + ":"
    scheme + auth + "/" + l.segments.mkString("/")

  /** The input root of `inputs` (qualified URI), or None when they share no scheme and authority.
    */
  def compute(conf: Configuration, inputs: Seq[Path]): Option[String] =
    val dirs = inputs.map(p => directoryOf(loc(conf, p))).toVector
    dirs.headOption.flatMap { first =>
      if !dirs.forall(d => d.scheme == first.scheme && d.authority == first.authority) then None
      else
        val common = dirs.map(_.segments).reduce { (a, b) =>
          a.zip(b).takeWhile((x, y) => x == y).map(_._1)
        }
        Some(render(first.copy(segments = common)))
    }

  /** Stores the input root of `inputs` in `conf` (the job's configuration). */
  def set(conf: Configuration, inputs: Seq[Path]): Unit =
    conf.set(Key, compute(conf, inputs).getOrElse(""))

  /** The locator of `file` given the stored root: its path relative to the root, or its qualified
    * URI when it does not lie below the root. Fails when the driver did not store a root.
    */
  def locator(conf: Configuration, file: Path): String =
    val stored = Option(conf.get(Key)).getOrElse(
      throw new IllegalStateException(s"$Key is not set; the job driver must call InputRoot.set")
    )
    relativeTo(conf, Option.when(stored.nonEmpty)(stored), file)

  /** `file` relative to `root` (a value of `compute`), or its qualified URI when it does not lie
    * below the root or there is no root. Used by `locator` and by the run-inputs record.
    */
  def relativeTo(conf: Configuration, root: Option[String], file: Path): String =
    val f = loc(conf, file)
    val relative =
      root.flatMap { stored =>
        val root = loc(conf, new Path(stored))
        val same = root.scheme == f.scheme && root.authority == f.authority &&
          f.segments.length > root.segments.length && f.segments.startsWith(root.segments)
        if same then Some(f.segments.drop(root.segments.length).mkString("/")) else None
      }
    relative.getOrElse(render(f))

  /** The file split behind `split`; MultipleInputs wraps it in a TaggedInputSplit. */
  def fileSplit(split: InputSplit): FileSplit =
    split match
      case f: FileSplit => f
      case other =>
        val m = other.getClass.getDeclaredMethod("getInputSplit")
        m.setAccessible(true)
        m.invoke(other).asInstanceOf[FileSplit]
