package scholarchain.storage.s3

import scholarchain.core.config.{DataPlaneSettings, DeploymentEnvironment, StorageSettings}
import scholarchain.core.ids.{BundleId, ChunkId, RunId}
import scholarchain.core.model.RunScope
import scholarchain.storage.StorageError

/** A parsed `s3://bucket/prefix` location. Hadoop's `s3a://` and `s3n://` schemes (what EMR and
  * Spark write) are accepted and normalized to `s3`. A location is a bucket plus a key prefix
  * without a trailing slash; `child` appends a validated relative path.
  */
final case class S3Location(bucket: String, prefix: String):
  def uri: String = if prefix.isEmpty then s"s3://$bucket" else s"s3://$bucket/$prefix"

  def child(relative: String): Either[StorageError, ObjectRef] =
    KeySegments.relative(relative).flatMap { rel =>
      ObjectRef.of(bucket, if prefix.isEmpty then rel else s"$prefix/$rel")
    }

object S3Location:
  private val Scheme = "^(s3|s3a|s3n)://([^/]+)(?:/(.*))?$".r

  def parse(uri: String): Either[StorageError, S3Location] =
    if uri == null then Left(StorageError.InvalidArgument("S3 location is missing"))
    else
      uri match
        case Scheme(_, bucket, rest) =>
          val prefix = Option(rest).getOrElse("").stripSuffix("/")
          for
            _ <- ObjectStoreRules.checkBucket(bucket)
            _ <-
              if prefix.isEmpty then Right(())
              else ObjectStoreRules.checkKey(prefix, ObjectStoreLimits.Default)
          yield S3Location(bucket, prefix)
        case _ =>
          Left(
            StorageError.InvalidArgument(
              s"${ObjectStoreRules.show(uri)} is not an s3://, s3a:// or s3n:// location"
            )
          )

/** Rules for the path segments ScholarChain puts into object keys. They are deliberately narrower
  * than what S3 accepts: ASCII letters, digits, `.`, `_`, `-` and `=` (Hive-style `name=value`
  * segments), never `.` or `..` alone.
  */
object KeySegments:
  private val Segment = "^[A-Za-z0-9_][A-Za-z0-9._=-]*$".r

  def isSafe(segment: String): Boolean =
    segment != null && Segment.matches(segment) && segment.length <= 255

  /** A relative path of safe segments joined by `/`, with no leading or trailing slash. */
  def relative(path: String): Either[StorageError, String] =
    if path == null || path.isEmpty then
      Left(StorageError.InvalidArgument("relative path is empty"))
    else
      val segs = path.split("/", -1).toVector
      segs.find(!isSafe(_)) match
        case Some(bad) =>
          Left(
            StorageError.InvalidArgument(
              s"relative path ${ObjectStoreRules.show(path)} has unsafe segment " +
                ObjectStoreRules.show(bad)
            )
          )
        case None => Right(path)

  /** Turns a core ID (`run:v1:<hex>`, `chk:v1:<hex>`) into one safe segment. This is the same `:`
    * to `_` replacement Spark uses for run directories (`run=run_v1_<hex>`), and it is injective
    * for valid core IDs.
    */
  def idSegment(id: String): String = id.replace(':', '_')

/** The storage zones (prefix families) of the ordinary-S3 layout.
  *
  * Bucket mapping (from core `storage.*` configuration; a deployment that wants fewer buckets
  * simply configures the same name twice):
  *
  *   - `raw` goes to `storage.raw_bucket`;
  *   - `curated`, `graph` and `semantic-context` go to `storage.curated_bucket`;
  *   - `reports`, `logs` and `runs` (run manifests and load records) go to
  *     `storage.artifact_bucket`.
  */
enum StorageZone(val wire: String):
  case Raw extends StorageZone("raw")
  case Curated extends StorageZone("curated")
  case Graph extends StorageZone("graph")
  case SemanticContext extends StorageZone("semantic-context")
  case Reports extends StorageZone("reports")
  case Logs extends StorageZone("logs")
  case Runs extends StorageZone("runs")

/** Deterministic object keys. Nothing here reads a clock, a random source or the environment;
  * buckets come from configuration (`StorageSettings`), and environment and run scope are
  * arguments.
  *
  * Key schema (`<env>` is `dev` or `staging`, `<scope>` is `bounded` or `full`, `<runDir>` is the
  * run ID with `:` replaced by `_`, exactly Spark's `run=<runDir>` directory name):
  *
  *   - raw (source data, immutable, shared by scopes; matches the dataset manifest):
  *     `raw/<datasetId>/snapshot_date=<YYYY-MM-DD>/<relative>`
  *   - run-scoped (one run; carries `runScope` and the run ID):
  *     `<zone>/env=<env>/scope=<scope>/run=<runDir>/<relative>` for every zone but raw
  *   - stable (content that must keep one key across runs, so it is keyed by IDs and never by
  *     `runScope`, `snapshotId` or a run ID): `<zone>/env=<env>/<kind>/<name>`, for example the
  *     text of a semantic summary at
  *     `semantic-context/env=<env>/summaries/<summaryId with ':' as '_'>.txt`
  *   - target scope marker (one per bucket and environment, see [[TargetScope]]):
  *     `scholarchain-target/env=<env>/scope.json`
  *
  * D-05: `runScope` is part of run-scoped paths (because it is part of the run ID) and of the scope
  * marker, and it is never part of a stable key. `snapshotId` appears in no key at all.
  */
final class KeyLayout(
    val buckets: StorageSettings,
    val environment: DeploymentEnvironment,
    val runScope: RunScope
) extends RuntimeKeys:
  def bucketFor(zone: StorageZone): String = zone match
    case StorageZone.Raw => buckets.rawBucket
    case StorageZone.Curated | StorageZone.Graph | StorageZone.SemanticContext =>
      buckets.curatedBucket
    case StorageZone.Reports | StorageZone.Logs | StorageZone.Runs => buckets.artifactBucket

  private def zoneEnvPrefix(zone: StorageZone): String = s"${zone.wire}/env=${environment.wire}"

  private def ref(zone: StorageZone, key: String): Either[StorageError, ObjectRef] =
    ObjectRef.of(bucketFor(zone), key)

  /** `raw/<datasetId>/snapshot_date=<date>/<relative>` in the raw bucket. */
  def raw(
      datasetId: String,
      snapshotDate: String,
      relative: String
  ): Either[StorageError, ObjectRef] =
    for
      d <- KeySegments.relative(datasetId)
      _ <- Either.cond(
        !d.contains("/") && snapshotDate != null && snapshotDate.matches(
          "^[0-9]{4}-[0-9]{2}-[0-9]{2}$"
        ),
        (),
        StorageError.InvalidArgument("dataset ID must be one segment and snapshot date YYYY-MM-DD")
      )
      rel <- KeySegments.relative(relative)
      r <- ref(StorageZone.Raw, s"raw/$d/snapshot_date=$snapshotDate/$rel")
    yield r

  /** Key prefix (with trailing slash) of everything one run wrote in a zone. */
  def runPrefix(zone: StorageZone, runId: String): Either[StorageError, String] =
    if zone == StorageZone.Raw then
      Left(StorageError.InvalidArgument("the raw zone has no run-scoped keys"))
    else if !RunId.isValid(runId) then
      Left(StorageError.InvalidArgument(s"malformed run ID ${ObjectStoreRules.show(runId)}"))
    else
      Right(
        s"${zoneEnvPrefix(zone)}/scope=${runScope.wire}/run=${KeySegments.idSegment(runId)}/"
      )

  /** A run-scoped object key in a zone other than raw. */
  def runScoped(
      zone: StorageZone,
      runId: String,
      relative: String
  ): Either[StorageError, ObjectRef] =
    for
      p <- runPrefix(zone, runId)
      rel <- KeySegments.relative(relative)
      r <- ref(zone, p + rel)
    yield r

  /** A stable key `<zone>/env=<env>/<kind>/<name>`; no scope, no run ID, no snapshot. */
  def stable(zone: StorageZone, kind: String, name: String): Either[StorageError, ObjectRef] =
    for
      _ <- Either.cond(
        zone != StorageZone.Raw,
        (),
        StorageError.InvalidArgument("use raw(...) for the raw zone")
      )
      k <- KeySegments.relative(kind)
      n <- KeySegments.relative(name)
      r <- ref(zone, s"${zoneEnvPrefix(zone)}/$k/$n")
    yield r

  /** Text of one semantic summary. The key is derived from the summary ID (core `ChunkId`), which
    * already contains the text hash, so one key can only ever hold one text. A conditional put of
    * different text to an existing key is refused ([[StorageError.ConflictingContent]]).
    */
  def summaryText(summaryId: String): Either[StorageError, ObjectRef] =
    if !ChunkId.isValid(summaryId) then
      Left(
        StorageError.InvalidArgument(s"malformed summary ID ${ObjectStoreRules.show(summaryId)}")
      )
    else
      stable(StorageZone.SemanticContext, "summaries", s"${KeySegments.idSegment(summaryId)}.txt")

  /** The full evidence bundle (JSON, with the evidence text) of one answer. The key is derived from
    * the bundle ID (core `BundleId`), which hashes the query and its evidence IDs, so the key is
    * stable across runs and scopes (D-05) and can only be written once with one content.
    */
  def evidenceBundle(bundleId: String): Either[StorageError, ObjectRef] =
    if !BundleId.isValid(bundleId) then
      Left(
        StorageError.InvalidArgument(s"malformed bundle ID ${ObjectStoreRules.show(bundleId)}")
      )
    else
      stable(
        StorageZone.Reports,
        "evidence-bundles",
        s"${KeySegments.idSegment(bundleId)}.json"
      )

  /** The scope marker of the bucket that holds `zone`, for this environment. */
  def scopeMarker(zone: StorageZone): Either[StorageError, ObjectRef] =
    ObjectRef.of(bucketFor(zone), s"scholarchain-target/env=${environment.wire}/scope.json")

  // The runtime view: the same code path as above, restricted to the runtime zones.
  def bucketFor(zone: RuntimeZone): String = bucketFor(zone.storageZone)

  def runPrefix(zone: RuntimeZone, runId: String): Either[StorageError, String] =
    runPrefix(zone.storageZone, runId)

  def runScoped(
      zone: RuntimeZone,
      runId: String,
      relative: String
  ): Either[StorageError, ObjectRef] = runScoped(zone.storageZone, runId, relative)

  def stable(zone: RuntimeZone, kind: String, name: String): Either[StorageError, ObjectRef] =
    stable(zone.storageZone, kind, name)

  def scopeMarker(zone: RuntimeZone): Either[StorageError, ObjectRef] =
    scopeMarker(zone.storageZone)

/** The zones a runtime service (a reader or the API) may address: `semantic-context` (summary
  * text), `reports` (evidence bundles and answers) and `runs` (run manifests and load records, for
  * reading). There is no `Raw`, `Curated`, `Graph` or `Logs` case: a runtime key for those zones
  * cannot be written, so the refusal is made by the compiler.
  */
enum RuntimeZone(val storageZone: StorageZone):
  case SemanticContext extends RuntimeZone(StorageZone.SemanticContext)
  case Reports extends RuntimeZone(StorageZone.Reports)
  case Runs extends RuntimeZone(StorageZone.Runs)

/** The keys a runtime service needs, and nothing else. It is a sealed trait with two
  * implementations: the batch [[KeyLayout]] (which is also usable wherever only runtime keys are
  * needed) and the runtime layout built by [[RuntimeKeys.from]] from core `DataPlaneSettings`,
  * which carries no raw bucket. Both produce keys through the same code, so a reader and a writer
  * cannot drift (pinned by `RuntimeKeysSpec`).
  */
sealed trait RuntimeKeys:
  def environment: DeploymentEnvironment
  def runScope: RunScope
  def bucketFor(zone: RuntimeZone): String
  def runPrefix(zone: RuntimeZone, runId: String): Either[StorageError, String]
  def runScoped(zone: RuntimeZone, runId: String, relative: String): Either[StorageError, ObjectRef]
  def stable(zone: RuntimeZone, kind: String, name: String): Either[StorageError, ObjectRef]
  def summaryText(summaryId: String): Either[StorageError, ObjectRef]
  def evidenceBundle(bundleId: String): Either[StorageError, ObjectRef]
  def scopeMarker(zone: RuntimeZone): Either[StorageError, ObjectRef]

  /** One archived answer, `reports/env=<env>/answers/<name>` (stable, written once per name). */
  final def answer(name: String): Either[StorageError, ObjectRef] =
    stable(RuntimeZone.Reports, "answers", name)

object RuntimeKeys:
  /** The runtime layout of a data plane. The curated and artifact buckets are checked here; the
    * environment and scope are the services' configured ones (they are not part of
    * `DataPlaneSettings`).
    */
  def from(
      data: DataPlaneSettings,
      environment: DeploymentEnvironment,
      runScope: RunScope
  ): Either[StorageError, RuntimeKeys] =
    for
      _ <- ObjectStoreRules.checkBucket(data.curatedBucket)
      _ <- ObjectStoreRules.checkBucket(data.artifactBucket)
    yield new RuntimeKeyLayout(data, environment, runScope)

/** Runtime layout. It delegates to a [[KeyLayout]] whose raw bucket is a placeholder that no
  * [[RuntimeZone]] maps to, so it can never appear in a runtime key (tested).
  */
private final class RuntimeKeyLayout(
    data: DataPlaneSettings,
    val environment: DeploymentEnvironment,
    val runScope: RunScope
) extends RuntimeKeys:
  private val inner = new KeyLayout(
    StorageSettings(RuntimeKeyLayout.NoRawBucket, data.curatedBucket, data.artifactBucket),
    environment,
    runScope
  )

  def bucketFor(zone: RuntimeZone): String = inner.bucketFor(zone)
  def runPrefix(zone: RuntimeZone, runId: String): Either[StorageError, String] =
    inner.runPrefix(zone, runId)
  def runScoped(
      zone: RuntimeZone,
      runId: String,
      relative: String
  ): Either[StorageError, ObjectRef] = inner.runScoped(zone, runId, relative)
  def stable(zone: RuntimeZone, kind: String, name: String): Either[StorageError, ObjectRef] =
    inner.stable(zone, kind, name)
  def summaryText(summaryId: String): Either[StorageError, ObjectRef] =
    inner.summaryText(summaryId)
  def evidenceBundle(bundleId: String): Either[StorageError, ObjectRef] =
    inner.evidenceBundle(bundleId)
  def scopeMarker(zone: RuntimeZone): Either[StorageError, ObjectRef] = inner.scopeMarker(zone)

private object RuntimeKeyLayout:
  val NoRawBucket: String = "runtime-has-no-raw-bucket"

object KeyLayout:
  /** The key prefix of every summary text object of an environment: what [[KeyLayout.summaryText]]
    * puts keys under (`semantic-context/env=<env>/summaries/`). A consumer that holds only the
    * curated bucket name (the embedder) uses it to refuse a `textRef` that points anywhere else.
    */
  def summaryTextPrefix(environment: DeploymentEnvironment): String =
    s"${StorageZone.SemanticContext.wire}/env=${environment.wire}/summaries/"
