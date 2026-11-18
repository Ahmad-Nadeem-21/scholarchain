package scholarchain.storage.cli

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths, StandardOpenOption}

import scala.util.control.NonFatal

import scholarchain.core.config.{AwsSettings, ConfigError, ConfigLoader, ConfigValues, Settings}
import scholarchain.core.model.RunScope
import scholarchain.storage.StorageError
import scholarchain.storage.aws.S3Adapters
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.neptune.GraphRowSource
import scholarchain.storage.s3.{LocalDirObjectStore, ObjectRef, ObjectStore, S3Location}
import scholarchain.storage.tables.ParquetGraphRowSource
import scholarchain.storage.vectors.{
  KeyAllowlist,
  PriorityFile,
  PriorityHeader,
  PriorityPolicy,
  PrioritySelector,
  RecordSelection,
  S3VectorsRunReader
}

/** The arguments of the priority-keys program.
  *
  * {{{
  * --output-root <s3://bucket/prefix/run=... | local run directory>   the Spark run (required)
  * --output <s3://bucket/key.txt | local file path>                  the keys file (required)
  * --holdout-modulus <2..1000000>                                    hold-out rule's modulus (default 11)
  * }}}
  */
final case class PriorityArgs(outputRoot: String, output: String, modulus: Int)

object PriorityArgs:
  val DefaultModulus: Int = 11
  val Flags: Map[String, Boolean] =
    Map("--output-root" -> false, "--output" -> false, "--holdout-modulus" -> false)

  def isS3(location: String): Boolean = location.regionMatches(true, 0, "s3://", 0, 5)

  def parse(args: Seq[String]): Either[String, PriorityArgs] =
    for
      m <- FlagArgs.parse(args, Flags, LoaderArgs.MaxArgChars)
      root <- m.get("--output-root").filter(r => !isS3(r) || S3Location.parse(r).isRight)
        .toRight("--output-root is required: an s3://bucket/prefix location or a directory")
      out <- m.get("--output")
        .filter(o => !isS3(o) || S3Location.parse(o).toOption.exists(_.prefix.nonEmpty))
        .toRight("--output is required: an s3://bucket/key or a local file path")
      mod <- m.get("--holdout-modulus") match
        case None => Right(DefaultModulus)
        case Some(v) =>
          v.toIntOption.filter(n => RecordSelection.holdoutProblem(n).isEmpty)
            .toRight(
              s"--holdout-modulus must be a whole number in ${RecordSelection.MinHoldoutModulus}.." +
                RecordSelection.MaxHoldoutModulus
            )
    yield PriorityArgs(root, out, mod)

/** A run read from a local directory: its read-only store, its table reader, and the location the
  * run's manifest names (`outputRoot`), which the load gate compares with the root it is given.
  */
final case class LocalRun(store: ObjectStore, rows: GraphRowSource, root: S3Location)

/** Entry point of the PRIORITY KEYS program (D-09): chooses the vector keys to embed first in the
  * S1 session and writes them as a [[KeyAllowlist]] file for `VectorLoaderMain` and `EnqueueMain`
  * (`--only-keys-file`, `start-loaders --vector-only-keys-uri`). It reads and writes nothing else.
  *
  * {{{
  * java -cp /app/app.jar scholarchain.storage.cli.PriorityKeysMain --output-root s3://<curated>/graph/env=<env>/scope=<scope>/run=<run dir> --output s3://<curated>/graph/env=<env>/scope=<scope>/priority/<run id>.txt
  * }}}
  *
  * The run is read exactly as the vector loader reads it ([[S3VectorsRunReader]]: manifest, load
  * gate, the declared row count, the strict record decoder); records the decoder rejects are
  * counted and never selected. The selection is the pure [[PrioritySelector]] under the versioned
  * policy resource ([[PriorityPolicy]]); held-out keys (`--holdout-modulus`, the same rule the
  * loader uses) are removed BEFORE the cap. Summary text is untrusted data: see [[ProfileText]].
  *
  * Output: the keys file, `#` header lines (format, policy version and SHA-256, run ID, snapshot
  * ID, table path and content digest, modulus, counts per document type and bucket, matches per
  * theme, held-out drops) then one key per line in score-then-key order, and a `.sha256` sidecar.
  * The same input always gives the same bytes. The write is conditional: an existing object or file
  * with the same content is a no-op, with other content it is refused (never overwritten). A file
  * with no key is not written. The keys are valid for exactly this run's texts.
  *
  * Bounds: the table's declared row count (the decoder), a 10-minute total budget (checked before
  * anything is written), at most [[KeyAllowlist.MaxKeys]] keys.
  *
  * Exit codes ([[LoaderExit]]): 0 written (or already there); 2 configuration; 3 arguments, paths
  * or a local run directory that is not one; 4 a store client could not be built; 5 refused (the
  * load gate, a decode failure of the run, no key selected, too many keys, an output that differs);
  * 6 a transient fault or the time budget; 9 unexpected.
  */
object PriorityKeysMain:
  val Name = "priority-keys"

  /** The time budget of one run. */
  val BudgetMillis: Long = 600000L

  def main(args: Array[String]): Unit =
    sys.exit(
      run(args.toSeq, ConfigLoader.loadFromSystem(), () => new AwsLoaderAdapters, LoaderOut.system)
    )

  /** The local run at `dir`: it must hold `load-manifests/s3vectors.json`, whose `outputRoot` names
    * the virtual root the gate checks.
    */
  def localRunOf(dir: Path): Either[String, LocalRun] =
    val manifest = dir.resolve("load-manifests/s3vectors.json")
    if !Files.isDirectory(dir) || !Files.isRegularFile(manifest) then
      Left("--output-root is not a run directory (no load-manifests/s3vectors.json)")
    else
      try
        val named = ujson.read(Files.readAllBytes(manifest)).obj("outputRoot").str
        S3Location.parse(named).left.map(_ => "the manifest's outputRoot is not an s3 location")
          .map { root =>
            val store = new LocalDirObjectStore(dir, root.bucket, root.prefix)
            LocalRun(store, new ParquetGraphRowSource(store), root)
          }
      catch case NonFatal(_) => Left("the local run manifest could not be read")

  def run(
      args: Seq[String],
      config: Either[Vector[ConfigError], ConfigValues],
      adapters: () => LoaderAdapters,
      out: LoaderOut,
      retry: RetryPolicy = RetryPolicy.Default,
      clock: () => Long = () => System.nanoTime() / 1000000L,
      localRun: Path => Either[String, LocalRun] = localRunOf
  ): Int =
    LoaderRunner.guarded(Name, out) {
      PriorityArgs.parse(args) match
        case Left(message) =>
          out.error(Name, message)
          LoaderExit.Usage
        case Right(a) =>
          val settings =
            for
              v <- config
              e <- Settings.environment(v)
              s <- Settings.runScope(v)
              aws <- Settings.aws(v)
              rt <- Settings.runtimeBounds(v)
            yield (e, s, aws, rt.stageTimeoutMs)
          settings match
            case Left(errors) =>
              out.error(
                Name,
                "invalid configuration for keys: " + errors.map(_.key).distinct.mkString(", ")
              )
              LoaderExit.Config
            case Right((_, scope, aws, callMs)) =>
              PriorityPolicy.load() match
                case Left(problem) =>
                  out.error(Name, problem)
                  LoaderExit.Unexpected
                case Right((policy, policySha)) =>
                  val needS3 = PriorityArgs.isS3(a.outputRoot) || PriorityArgs.isS3(a.output)
                  val built = if needS3 then Some(adapters()) else None
                  try execute(
                      a,
                      scope,
                      aws,
                      callMs,
                      policy,
                      policySha,
                      built,
                      out,
                      retry,
                      clock,
                      localRun
                    )
                  finally built.foreach(_.close())
    }

  private def execute(
      a: PriorityArgs,
      scope: RunScope,
      aws: AwsSettings,
      callMs: Int,
      policy: PriorityPolicy,
      policySha: String,
      ad: Option[LoaderAdapters],
      out: LoaderOut,
      retry: RetryPolicy,
      clock: () => Long,
      localRun: Path => Either[String, LocalRun]
  ): Int =
    val start = clock()
    def overBudget: Boolean = clock() - start > BudgetMillis

    // the S3 client, built once, only when an s3:// location is named
    val s3: Either[Fail, Option[ObjectStore]] = ad match
      case None => Right(None)
      case Some(adapters) =>
        adapters.objects(aws, callMs).left.map(LoaderRunner.adapterProblems("the S3 client", _))
          .map(o => Some(S3Adapters.retrying(o, retry)))

    val source: Either[Fail, (ObjectStore, GraphRowSource, S3Location)] =
      if PriorityArgs.isS3(a.outputRoot) then
        for
          store <- s3.flatMap(_.toRight(Fail(LoaderExit.Adapters, "no S3 client")))
          rows <- ad.toRight(Fail(LoaderExit.Adapters, "no adapters")).flatMap(
            _.tableReader().left.map(Fail(LoaderExit.NoTableReader, _))
          )
          root <- S3Location.parse(a.outputRoot).left.map(e => Fail(LoaderExit.Usage, e.message))
        yield (store, rows, root)
      else
        localRun(Paths.get(a.outputRoot)).left.map(Fail(LoaderExit.Usage, _)).map(r =>
          (r.store, r.rows, r.root)
        )

    source match
      case Left(f) => LoaderRunner.refuse(Name, out, f)
      case Right((store, rows, root)) =>
        S3VectorsRunReader.read(store, rows, root, scope) match
          case Left(e) =>
            out.storageError(Name, e)
            LoaderExit.of(e)
          case Right(run) =>
            val records = run.summaries.records
            val result = PrioritySelector.select(records, policy, a.modulus)
            val header = PriorityHeader(
              run.manifest.header.runId,
              run.manifest.snapshotId,
              run.manifest.header.outputRoot.stripSuffix("/") + "/" + run.manifest.summaries.path,
              PriorityFile.tableSha256(records),
              policySha,
              a.modulus,
              records.size,
              run.summaries.rejectedTotal
            )
            val body = PriorityFile.render(policy, header, result).getBytes(StandardCharsets.UTF_8)
            val sha = PriorityPolicy.sha256Hex(body)
            if overBudget then
              out.error(Name, "the 10-minute time budget is used up; nothing was written")
              LoaderExit.Transient
            else if result.entries.isEmpty then
              out.error(Name, "no key was selected; nothing was written")
              LoaderExit.Refused
            else if result.entries.size > KeyAllowlist.MaxKeys then
              out.error(Name, s"more than ${KeyAllowlist.MaxKeys} keys; nothing was written")
              LoaderExit.Refused
            else
              val sidecar =
                (sha + "  " + sidecarName(a.output) + "\n").getBytes(StandardCharsets.UTF_8)
              write(a.output, body, sidecar, s3.toOption.flatten) match
                case Left(f) => LoaderRunner.refuse(Name, out, f)
                case Right(_) =>
                  report(out, result, header, sha)
                  LoaderExit.Ok

  private def sidecarName(location: String): String =
    location.substring(math.max(location.lastIndexOf('/'), location.lastIndexOf('\\')) + 1)

  private def write(
      output: String,
      body: Array[Byte],
      sidecar: Array[Byte],
      s3: Option[ObjectStore]
  ): Either[Fail, Unit] =
    if PriorityArgs.isS3(output) then
      for
        store <- s3.toRight(Fail(LoaderExit.Adapters, "no S3 client"))
        loc <- S3Location.parse(output).left.map(e => Fail(LoaderExit.Usage, e.message))
        file <-
          ObjectRef.of(loc.bucket, loc.prefix).left.map(e => Fail(LoaderExit.Usage, e.message))
        side <- ObjectRef.of(loc.bucket, loc.prefix + ".sha256")
          .left.map(e => Fail(LoaderExit.Usage, e.message))
        _ <- store.putIfAbsent(file, body, "text/plain", Map.empty).left.map(failOf(_, "keys file"))
        _ <-
          store.putIfAbsent(side, sidecar, "text/plain", Map.empty).left.map(failOf(_, "sidecar"))
      yield ()
    else writeLocal(Paths.get(output), body, sidecar)

  private def failOf(e: StorageError, what: String): Fail =
    // the store's own text is not repeated: it can quote the key
    Fail(LoaderExit.of(e), s"the $what was not written (${e.getClass.getSimpleName})")

  private def writeLocal(path: Path, body: Array[Byte], sidecar: Array[Byte]): Either[Fail, Unit] =
    def put(p: Path, bytes: Array[Byte], what: String): Either[Fail, Unit] =
      try
        if Files.exists(p) then
          if java.util.Arrays.equals(Files.readAllBytes(p), bytes) then Right(())
          else
            Left(Fail(LoaderExit.Refused, s"the $what exists with other content; not overwritten"))
        else
          Files.write(p, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
          Right(())
      catch case NonFatal(_) => Left(Fail(LoaderExit.Usage, s"the $what could not be written"))
    for
      _ <- put(path, body, "keys file")
      _ <- put(path.resolveSibling(path.getFileName.toString + ".sha256"), sidecar, "sidecar")
    yield ()

  /** Counts and identifiers only. */
  private def report(
      out: LoaderOut,
      r: scholarchain.storage.vectors.PriorityResult,
      h: PriorityHeader,
      sha: String
  ): Unit =
    out.info(
      Name,
      s"selected=${r.entries.size} run=${h.runId} modulus=${h.modulus} " +
        s"heldOutDropped=${r.heldOut} unparsedProfiles=${r.unparsedProfiles} " +
        s"decodeRejects=${h.decodeRejects} truncatedByCap=${r.truncatedByCap} sha256=$sha"
    )
    out.info(Name, "matches " + r.themeMatches.map((t, n) => s"$t=$n").mkString(" "))
    out.info(Name, "buckets " + r.bucketCounts.map((b, n) => s"$b=$n").mkString(" "))
    out.info(Name, "types " + r.typeCounts.map((t, n) => s"$t=$n").mkString(" "))
