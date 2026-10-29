package scholarchain.core.config

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

import scala.util.Try

import scholarchain.core.ids.IdSyntax
import scholarchain.core.model.{EmbeddingDistanceMetric, RunScope, SchemaVersions, YearWindow}

final case class ConfigError(key: String, message: String):
  override def toString: String = s"$key: $message"

/** Where an effective value came from. Later layers win (see ConfigLoader). */
enum ConfigSource:
  case Reference, File, Environment

/** One effective configuration entry. `value = None` means "not set". */
final case class ConfigEntry(value: Option[String], source: ConfigSource)

/** The configuration contract, version 1.
  *
  * Every key is declared here with the environment variable that overrides it. The reference file
  * `scholarchain/config/reference-v1.yaml` (classpath) must declare exactly these keys and may give
  * a value only to `config_version`, `environment`, `run.scope` (default `bounded`, the safe small
  * scope; Phase 7, D-04 m2), and `graph.max_windows` (the window-count cap; Phase 7, D-06 a); every
  * bucket, endpoint, threshold, model ID, account ID, graph window, and bridge parameter is `null`
  * there and must come from a deployment file or the environment. A contract test enforces this.
  *
  * Every value, in every layer, is subject to ConfigText: surrounding U+0020 is removed and a
  * forbidden (control or other non-printable) character is an error, never stripped.
  *
  * No key holds a secret. Secrets come from AWS Secrets Manager at run time, never from here.
  */
object ConfigContract:
  final case class Key(name: String, envVar: String, required: Boolean, description: String)

  /** Environment variable naming an override file (absolute or working-directory-relative). */
  val ConfigFileEnvVar: String = "SCHOLARCHAIN_CONFIG_FILE"

  /** Classpath resource holding the reference (lowest-precedence) layer. */
  val ReferenceResource: String = "scholarchain/config/reference-v1.yaml"

  val VersionKey: String = "config_version"

  val SupportedVersions: Set[Int] = Set(SchemaVersions.ConfigContract)

  /** Key of the configured cap on the number of graph windows (Phase 6 NIT-3, Phase 7 D-06 a). */
  val MaxWindowsKey: String = "graph.max_windows"

  /** Contract ceiling for `graph.max_windows` itself, so the configurable cap is bounded too. It is
    * not the cap: the cap is the configured value, which must lie in [1, MaxWindowsCeiling].
    */
  val MaxWindowsCeiling: Int = 1024

  /** Contract ceiling for `models.embedding_dimension`: the current Amazon S3 Vectors limit on the
    * dimension of a vector index (1 to 4096; agent-report-18, storage S4a, open question 1). It is
    * a bound, not a value: the dimension itself comes from configuration.
    */
  val MaxEmbeddingDimension: Int = 4096

  /** Key of the vector loader's reject tolerance (Phase 7 D-40 item 1). */
  val VectorMaxRejectsKey: String = "storage.vector_max_rejects"

  /** Contract ceiling for `storage.vector_max_rejects`. The storage module refuses to retain more
    * than 100 decode rejects (its MaxDecodeRejects), so a tolerance above 100 could never be
    * reported in full. It is a bound, not the value: the value comes from configuration.
    */
  val MaxVectorRejectsCeiling: Int = 100

  /** Keys whose reference value may be non-null. */
  val ReferenceValueAllowed: Set[String] =
    Set(VersionKey, "environment", "run.scope", MaxWindowsKey, VectorMaxRejectsKey)

  val keys: Vector[Key] = Vector(
    Key("environment", "SCHOLARCHAIN_ENV", true, "dev or staging"),
    // Phase 7, D-04 m2. Exact lowercase wire value of scholarchain.core.model.RunScope.
    Key("run.scope", "SCHOLARCHAIN_RUN_SCOPE", true, "bounded or full"),
    Key("aws.region", "SCHOLARCHAIN_AWS_REGION", true, "AWS Region"),
    Key("aws.account_id", "SCHOLARCHAIN_AWS_ACCOUNT_ID", true, "12-digit AWS account ID"),
    // Name fixed by datasets/dataset-manifest.yaml s3_layout.bucket_variable (dataset-engineer).
    Key("storage.raw_bucket", "SCHOLARCHAIN_RAW_BUCKET", true, "raw source-data bucket"),
    Key(
      "storage.curated_bucket",
      "SCHOLARCHAIN_CURATED_BUCKET",
      true,
      "curated stage-output bucket"
    ),
    Key("storage.artifact_bucket", "SCHOLARCHAIN_ARTIFACT_BUCKET", true, "job and run artifacts"),
    // Phase 7 D-40 item 1 (additive, D-05 item 2: config_version stays 1). Reference default 0
    // (fail closed, D-39 item 3). Read by Settings.vectorLoad.
    Key(
      "storage.vector_max_rejects",
      "SCHOLARCHAIN_VECTOR_MAX_REJECTS",
      true,
      "maximum rejected records (decode, metadata, embed, put) a vector load may have and still " +
        "advance the shared current-run pointer; integer in [0, MaxVectorRejectsCeiling]"
    ),
    Key("stores.neptune_endpoint", "SCHOLARCHAIN_NEPTUNE_ENDPOINT", true, "Neptune endpoint host"),
    Key(
      "stores.dynamodb_table_prefix",
      "SCHOLARCHAIN_DYNAMODB_TABLE_PREFIX",
      true,
      "prefix for run, audit, and idempotency tables"
    ),
    Key("stores.vector_bucket", "SCHOLARCHAIN_VECTOR_BUCKET", true, "S3 Vectors bucket"),
    Key("stores.opensearch_endpoint", "SCHOLARCHAIN_OPENSEARCH_ENDPOINT", false, "optional tier"),
    Key("graph.windows", "SCHOLARCHAIN_GRAPH_WINDOWS", true, "comma-separated YYYY-YYYY windows"),
    // Phase 6 NIT-3 / Phase 7 D-06 a. Reference default in reference-v1.yaml.
    Key(
      "graph.max_windows",
      "SCHOLARCHAIN_GRAPH_MAX_WINDOWS",
      true,
      "maximum number of graph.windows entries, in [1, MaxWindowsCeiling]"
    ),
    Key("graph.policy_version", "SCHOLARCHAIN_GRAPH_POLICY_VERSION", true, "graph-build policy"),
    Key(
      "identity.policy_version",
      "SCHOLARCHAIN_IDENTITY_POLICY_VERSION",
      true,
      "identity (researcher ID) policy"
    ),
    Key("match.policy_version", "SCHOLARCHAIN_MATCH_POLICY_VERSION", true, "match policy"),
    Key("match.accept_threshold", "SCHOLARCHAIN_MATCH_ACCEPT_THRESHOLD", true, "in [0, 1]"),
    Key("match.reject_threshold", "SCHOLARCHAIN_MATCH_REJECT_THRESHOLD", true, "in [0, accept]"),
    Key("bridge.algorithm", "SCHOLARCHAIN_BRIDGE_ALGORITHM", true, "documented bridge measure"),
    Key("bridge.sample_size", "SCHOLARCHAIN_BRIDGE_SAMPLE_SIZE", true, "positive integer"),
    Key("bridge.random_seed", "SCHOLARCHAIN_BRIDGE_RANDOM_SEED", true, "64-bit integer"),
    Key("models.embedding_model_id", "SCHOLARCHAIN_EMBEDDING_MODEL_ID", true, "embedding model"),
    // Phase 7 D-39 item 4 Q1: the rest of the embedding model's identity (additive keys, D-05
    // item 2: config_version stays 1). Read together by Settings.embedding.
    Key(
      "models.embedding_model_version",
      "SCHOLARCHAIN_EMBEDDING_MODEL_VERSION",
      true,
      "embedding model version"
    ),
    Key(
      "models.embedding_dimension",
      "SCHOLARCHAIN_EMBEDDING_DIMENSION",
      true,
      "integer in [1, MaxEmbeddingDimension]"
    ),
    Key(
      "models.embedding_distance_metric",
      "SCHOLARCHAIN_EMBEDDING_DISTANCE_METRIC",
      true,
      "cosine or euclidean"
    ),
    Key("models.synthesis_model_id", "SCHOLARCHAIN_SYNTHESIS_MODEL_ID", true, "synthesis model"),
    Key("query.max_graph_limit", "SCHOLARCHAIN_QUERY_MAX_GRAPH_LIMIT", true, "positive integer"),
    Key("query.max_vector_limit", "SCHOLARCHAIN_QUERY_MAX_VECTOR_LIMIT", true, "positive integer"),
    Key("query.max_path_depth", "SCHOLARCHAIN_QUERY_MAX_PATH_DEPTH", true, "positive integer")
  )

  val byName: Map[String, Key] = keys.map(k => k.name -> k).toMap

/** Effective configuration after layering. Section readers below turn it into typed settings. */
final case class ConfigValues(entries: Map[String, ConfigEntry]):
  def get(key: String): Option[String] = entries.get(key).flatMap(_.value)
  def source(key: String): Option[ConfigSource] = entries.get(key).map(_.source)

/** Loads configuration. Precedence, lowest to highest:
  *
  *   1. reference layer: classpath `scholarchain/config/reference-v1.yaml` (placeholders only);
  *   2. file layer: the YAML-subset file named by `SCHOLARCHAIN_CONFIG_FILE`, if set;
  *   3. environment layer: each key's declared environment variable (for example
  *      `SCHOLARCHAIN_RAW_BUCKET` overrides `storage.raw_bucket`).
  *
  * A higher layer replaces a lower one per key. Both files must declare a supported
  * `config_version`; unknown keys, blank environment values, and malformed files are errors.
  * Nothing is guessed: a required key that no layer sets is reported by the section reader.
  *
  * Value hygiene (Phase 7, N1): the loader removes only leading and trailing U+0020 from a value
  * and keeps every other character. The typed section readers (Settings) reject a value that
  * contains a forbidden character (ConfigText) with an error naming the key and its environment
  * variable; Settings.checkAllValues checks every contract key at once.
  */
object ConfigLoader:
  def load(
      env: Map[String, String],
      referenceText: String,
      fileLayer: Option[(String, String)]
  ): Either[Vector[ConfigError], ConfigValues] =
    for
      ref <- layer("reference", referenceText, requireAllKeys = true)
      file <-
        fileLayer.fold[Either[Vector[ConfigError], Map[String, Option[String]]]](Right(Map.empty))(
          (origin, text) => layer(origin, text, requireAllKeys = false)
        )
      envLayer <- environment(env)
    yield
      val merged = ConfigContract.keys.map { k =>
        val entry =
          envLayer.get(k.name).map(v => ConfigEntry(Some(v), ConfigSource.Environment))
            .orElse(file.get(k.name).map(v => ConfigEntry(v, ConfigSource.File)))
            .getOrElse(ConfigEntry(ref.getOrElse(k.name, None), ConfigSource.Reference))
        k.name -> entry
      }
      ConfigValues(merged.toMap)

  /** Reads the real process environment, the classpath reference, and the optional file. */
  def loadFromSystem(): Either[Vector[ConfigError], ConfigValues] =
    val env = sys.env
    for
      ref <- readReference()
      file <- env.get(ConfigContract.ConfigFileEnvVar) match
        case None => Right(None)
        case Some(p) =>
          Try(new String(Files.readAllBytes(Paths.get(p)), UTF_8)).toEither.left
            .map(e => Vector(ConfigError(ConfigContract.ConfigFileEnvVar, cannotRead(p, e))))
            .map(t => Some(p -> t))
      values <- load(env, ref, file)
    yield values

  /** Error text for an unreadable configuration file (Phase 7 D-09, m2). The path and the exception
    * message (which usually repeats the path) are shown only in escaped form.
    */
  private[config] def cannotRead(path: String, e: Throwable): String =
    val detail = Option(e.getMessage).getOrElse("")
    s"cannot read configuration file ${ConfigText.escape(path)}: " +
      s"${e.getClass.getSimpleName} ${ConfigText.escape(detail)}"

  /** ASCII decimal digits only (Phase 7 D-09, Q1). The JDK and Scala parsers also accept every
    * other Unicode decimal digit (for example Arabic-Indic, Devanagari, or fullwidth digits), so
    * every numeric reader checks this pattern before parsing.
    */
  private[config] val AsciiDigits: String = "^[0-9]+$"

  /** Parses `config_version`: ASCII digits only, then a supported version. */
  private[config] def parseVersion(v: String): Option[Int] =
    if v.matches(AsciiDigits) then v.toIntOption.filter(ConfigContract.SupportedVersions.contains)
    else None

  def readReference(): Either[Vector[ConfigError], String] =
    Option(getClass.getClassLoader.getResourceAsStream(ConfigContract.ReferenceResource)) match
      case None =>
        Left(Vector(ConfigError(ConfigContract.ReferenceResource, "reference file missing")))
      case Some(in) =>
        try Right(new String(in.readAllBytes(), UTF_8))
        finally in.close()

  private def layer(
      origin: String,
      text: String,
      requireAllKeys: Boolean
  ): Either[Vector[ConfigError], Map[String, Option[String]]] =
    // The origin (for example a configuration file path) appears in error keys only as a label:
    // unchanged when printable ASCII, otherwise escaped (Phase 7 D-09, m2).
    val o = ConfigText.label(origin)
    YamlSubset.parse(text, origin).flatMap { pairs =>
      val m = pairs.toMap
      val version = m.get(ConfigContract.VersionKey).flatten
      val versionErr =
        if version.flatMap(parseVersion).isDefined then Vector.empty
        else
          Vector(
            ConfigError(
              s"$o:${ConfigContract.VersionKey}",
              "unsupported or missing config_version " +
                s"${ConfigText.escape(version.getOrElse(""))} " +
                s"(supported: ${ConfigContract.SupportedVersions.mkString(", ")}, " +
                "written with ASCII digits 0-9)"
            )
          )
      val unknown =
        m.keySet.filterNot(k => k == ConfigContract.VersionKey || ConfigContract.byName.contains(k))
          .toVector.sorted.map(k => ConfigError(s"$o:$k", "unknown configuration key"))
      val missing =
        if !requireAllKeys then Vector.empty
        else
          ConfigContract.keys.map(_.name).filterNot(m.contains)
            .map(k => ConfigError(s"$o:$k", "reference file does not declare this key"))
      val es = versionErr ++ unknown ++ missing
      if es.isEmpty then Right(m - ConfigContract.VersionKey) else Left(es)
    }

  /** Environment layer. A variable whose value has no character above U+0020 (empty, spaces, or
    * only control whitespace such as TAB or LF) is a blank error here. Otherwise only surrounding
    * U+0020 is removed: any other character, visible or not, is kept so that the typed reader
    * rejects a forbidden one (ConfigText) instead of it being silently trimmed (Phase 7, N1).
    */
  private def environment(env: Map[String, String])
      : Either[Vector[ConfigError], Map[String, String]] =
    val found = ConfigContract.keys.flatMap(k => env.get(k.envVar).map(v => k -> v))
    val blank =
      found.collect {
        case (k, v) if v.forall(_ <= ' ') =>
          ConfigError(k.envVar, "is set but blank (only spaces or control characters)")
      }
    if blank.nonEmpty then Left(blank)
    else Right(found.map((k, v) => k.name -> ConfigText.stripSpaces(v)).toMap)

// ---------------------------------------------------------------- typed sections

enum DeploymentEnvironment(val wire: String):
  case Dev extends DeploymentEnvironment("dev")
  case Staging extends DeploymentEnvironment("staging")

final case class AwsSettings(region: String, accountId: String)
final case class StorageSettings(rawBucket: String, curatedBucket: String, artifactBucket: String)

/** Vector loader tolerance (Phase 7 D-40 item 1), read by [[Settings.vectorLoad]].
  *
  * @param maxRejects
  *   the maximum number of rejected records (decode, metadata, embed or put) a vector load may have
  *   and still advance the shared current-run pointer; in [0,
  *   ConfigContract.MaxVectorRejectsCeiling].
  */
final case class VectorLoadSettings(maxRejects: Int)
final case class StoreSettings(
    neptuneEndpoint: String,
    dynamodbTablePrefix: String,
    vectorBucket: String,
    opensearchEndpoint: Option[String]
)

/** @param maxWindows
  *   the validated cap `graph.max_windows` (Phase 6 NIT-3); `windows.size <= maxWindows` always.
  */
final case class GraphSettings(
    windows: Vector[YearWindow],
    policyVersion: String,
    identityPolicyVersion: String,
    maxWindows: Int
)
final case class MatchSettings(
    policyVersion: String,
    acceptThreshold: Double,
    rejectThreshold: Double
)
final case class BridgeSettings(algorithm: String, sampleSize: Int, randomSeed: Long)
final case class ModelSettings(embeddingModelId: String, synthesisModelId: String)

/** The full identity of the embedding model (Phase 7 D-39 item 4 Q1), read by
  * [[Settings.embedding]] for a vector loader (storage) and the retriever (rag), which share this
  * type through core. `modelId` is the same value as [[ModelSettings.embeddingModelId]].
  * `dimension` is in [1, ConfigContract.MaxEmbeddingDimension].
  */
final case class EmbeddingModelSettings(
    modelId: String,
    modelVersion: String,
    dimension: Int,
    distanceMetric: EmbeddingDistanceMetric
)
final case class QueryBounds(maxGraphLimit: Int, maxVectorLimit: Int, maxPathDepth: Int)

/** Collects every error of one section instead of stopping at the first. */
private final class SectionReader(values: ConfigValues):
  private val errs = Vector.newBuilder[ConfigError]
  private def fail(k: String, m: String): Unit = errs += ConfigError(k, m)

  private def envNote(k: String): String =
    ConfigContract.byName.get(k).fold("")(key => s" (env ${key.envVar})")

  private def forbidden(k: String, m: String): Unit =
    val notes = ConfigContract.byName.get(k).map(key => s"env ${key.envVar}").toVector ++
      values.source(k).map(s => s"source ${s.toString.toLowerCase}")
    fail(k, if notes.isEmpty then m else s"$m (${notes.mkString(", ")})")

  /** Every value passes ConfigText.clean first (Phase 7, N1): surrounding U+0020 is removed, and a
    * forbidden character anywhere is an error naming the key; it is never stripped or defaulted.
    */
  def str(k: String): String =
    values.get(k).map(ConfigText.clean) match
      case Some(Left(m)) => forbidden(k, m); ""
      case Some(Right(v)) if v.nonEmpty => v
      case _ => fail(k, s"required value is not set${envNote(k)}"); ""

  def optStr(k: String): Option[String] =
    values.get(k).map(ConfigText.clean) match
      case Some(Left(m)) => forbidden(k, m); None
      case Some(Right(v)) if v.nonEmpty => Some(v)
      case _ => None

  def matching(k: String, pattern: String, what: String): String =
    val v = str(k)
    if v.nonEmpty && !v.matches(pattern) then fail(k, s"must be $what, got ${ConfigText.escape(v)}")
    v

  def version(k: String): String =
    val v = str(k)
    if v.nonEmpty && !IdSyntax.isVersionToken(v) then
      fail(k, s"malformed version ${ConfigText.escape(v)}")
    v

  // Numeric readers (Phase 7 D-09, Q1): the value must match an ASCII-only pattern before it is
  // parsed, because toIntOption, toLongOption, and toDoubleOption accept non-ASCII decimal digits.

  def posInt(k: String): Int =
    val v = str(k)
    (if v.matches(ConfigLoader.AsciiDigits) then v.toIntOption else None) match
      case Some(n) if n > 0 => n
      case _ if v.isEmpty => 0
      case _ =>
        fail(
          k,
          s"must be a positive integer written with ASCII digits 0-9, got ${ConfigText.escape(v)}"
        )
        0

  /** A positive ASCII-digit integer no larger than `max`; 0 when invalid or unset (an error is
    * recorded in both cases).
    */
  def boundedInt(k: String, max: Int): Int =
    val n = posInt(k)
    if n > max then
      fail(k, s"must be at most $max, got $n")
      0
    else n

  /** A non-negative ASCII-digit integer no larger than `max`; 0 when invalid or unset (an error is
    * recorded in both cases). Unlike posInt, 0 is valid.
    */
  def nonNegInt(k: String, max: Int): Int =
    val v = str(k)
    if v.isEmpty then 0
    else
      (if v.matches(ConfigLoader.AsciiDigits) then v.toIntOption else None) match
        case Some(n) if n <= max => n
        case Some(n) =>
          fail(k, s"must be at most $max, got $n")
          0
        case None =>
          fail(
            k,
            "must be a non-negative integer written with ASCII digits 0-9, got " +
              ConfigText.escape(v)
          )
          0

  def long(k: String): Long =
    val v = str(k)
    (if v.matches(SectionReader.AsciiSignedInt) then v.toLongOption else None).getOrElse {
      if v.nonEmpty then
        fail(
          k,
          "must be a 64-bit integer written with ASCII digits 0-9 and an optional leading '-', " +
            s"got ${ConfigText.escape(v)}"
        )
      0L
    }

  def unit(k: String): Double =
    val v = str(k)
    (if v.matches(SectionReader.AsciiDecimal) then v.toDoubleOption else None) match
      case Some(d) if d >= 0.0 && d <= 1.0 => d
      case _ if v.isEmpty => 0.0
      case _ =>
        fail(
          k,
          "must be a number in [0, 1] written with ASCII digits 0-9 and an optional '.' " +
            s"fraction (for example 0.85), got ${ConfigText.escape(v)}"
        )
        0.0

  def check(cond: Boolean, k: String, m: => String): Unit = if !cond then fail(k, m)

  def result[A](a: => A): Either[Vector[ConfigError], A] =
    val es = errs.result()
    if es.isEmpty then Right(a) else Left(es)

private object SectionReader:
  /** `bridge.random_seed`: ASCII digits with an optional leading '-' (Phase 7 D-09, Q1). */
  val AsciiSignedInt: String = "^-?[0-9]+$"

  /** Thresholds in [0, 1]: ASCII digits with an optional ASCII '.' fraction, no sign, no exponent,
    * no type suffix (Phase 7 D-09, Q1).
    */
  val AsciiDecimal: String = "^[0-9]+(\\.[0-9]+)?$"

object Settings:
  private val Bucket = "^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$"
  private val Host = "^[A-Za-z0-9.-]+(:[0-9]{1,5})?$"
  private val Window = "^([0-9]{4})-([0-9]{4})$".r

  def environment(v: ConfigValues): Either[Vector[ConfigError], DeploymentEnvironment] =
    val r = SectionReader(v)
    val s = r.str("environment")
    val env = DeploymentEnvironment.values.find(_.wire == s)
    r.check(
      s.isEmpty || env.isDefined,
      "environment",
      s"must be dev or staging, got ${ConfigText.escape(s)}"
    )
    r.result(env.get)

  /** Run scope (D-04 m2). Like every key, the value first passes ConfigText.clean: leading and
    * trailing U+0020 spaces are removed, and nothing else is; a value containing a forbidden
    * character anywhere (control, format, line or paragraph separator, non-ASCII space, unpaired
    * surrogate, private-use, or unassigned code point; for example TAB, U+001F, U+0085, U+00A0,
    * U+200B, U+FEFF) is an error naming `run.scope`. The remaining value must then be exactly
    * `bounded` or `full`; anything else, including a different case or a look-alike letter, is an
    * error and never falls back to another scope. An empty or null value is reported as not set. In
    * the environment layer, a value with no character above U+0020 (for example TAB alone) is
    * already a loader error keyed by `SCHOLARCHAIN_RUN_SCOPE`.
    */
  def runScope(v: ConfigValues): Either[Vector[ConfigError], RunScope] =
    val r = SectionReader(v)
    val s = r.str("run.scope")
    val scope = if s.isEmpty then None else RunScope.parse(s).toOption
    r.check(
      s.isEmpty || scope.isDefined,
      "run.scope",
      s"must be exactly one of ${RunScope.values.map(_.wire).mkString(", ")}, " +
        s"got ${ConfigText.escape(s)}"
    )
    r.result(scope.get)

  def aws(v: ConfigValues): Either[Vector[ConfigError], AwsSettings] =
    val r = SectionReader(v)
    val region = r.matching("aws.region", "^[a-z]{2}(-[a-z]+)+-[0-9]$", "an AWS Region name")
    val account = r.matching("aws.account_id", "^[0-9]{12}$", "a 12-digit account ID")
    r.result(AwsSettings(region, account))

  def storage(v: ConfigValues): Either[Vector[ConfigError], StorageSettings] =
    val r = SectionReader(v)
    val raw = r.matching("storage.raw_bucket", Bucket, "an S3 bucket name")
    val curated = r.matching("storage.curated_bucket", Bucket, "an S3 bucket name")
    val artifact = r.matching("storage.artifact_bucket", Bucket, "an S3 bucket name")
    r.result(StorageSettings(raw, curated, artifact))

  /** Vector loader reject tolerance (Phase 7 D-40 item 1): `storage.vector_max_rejects`, ASCII
    * digits in [0, ConfigContract.MaxVectorRejectsCeiling]. The reference default is 0 (fail
    * closed). The real threshold is a human decision in Phase 14. Separate from [[storage]], which
    * is unchanged, so callers that need only the buckets are not made stricter.
    */
  def vectorLoad(v: ConfigValues): Either[Vector[ConfigError], VectorLoadSettings] =
    val r = SectionReader(v)
    val n = r.nonNegInt(ConfigContract.VectorMaxRejectsKey, ConfigContract.MaxVectorRejectsCeiling)
    r.result(VectorLoadSettings(n))

  def stores(v: ConfigValues): Either[Vector[ConfigError], StoreSettings] =
    val r = SectionReader(v)
    val neptune = r.matching("stores.neptune_endpoint", Host, "a host name with optional port")
    val prefix =
      r.matching("stores.dynamodb_table_prefix", "^[A-Za-z0-9_.-]{1,64}$", "a table prefix")
    val vector = r.matching("stores.vector_bucket", Bucket, "a bucket name")
    val os = r.optStr("stores.opensearch_endpoint")
    os.foreach(h =>
      r.check(
        h.matches(Host),
        "stores.opensearch_endpoint",
        s"malformed host ${ConfigText.escape(h)}"
      )
    )
    r.result(StoreSettings(neptune, prefix, vector, os))

  /** Graph windows, policy versions, and the window-count cap (Phase 6 NIT-3).
    *
    * `graph.max_windows` must be a positive integer no larger than
    * ConfigContract.MaxWindowsCeiling; its value comes from configuration (reference default in
    * `reference-v1.yaml`). More `graph.windows` entries than the cap is an error, reported once and
    * without parsing the entries.
    */
  def graph(v: ConfigValues): Either[Vector[ConfigError], GraphSettings] =
    val r = SectionReader(v)
    val maxWindows = r.posInt(ConfigContract.MaxWindowsKey)
    r.check(
      maxWindows <= ConfigContract.MaxWindowsCeiling,
      ConfigContract.MaxWindowsKey,
      s"must be at most ${ConfigContract.MaxWindowsCeiling}, got $maxWindows"
    )
    val capOk = maxWindows > 0 && maxWindows <= ConfigContract.MaxWindowsCeiling
    val raw = r.str("graph.windows")
    val entries = raw.split(",").toVector.map(ConfigText.stripSpaces).filter(_.nonEmpty)
    val overCap = capOk && entries.size > maxWindows
    r.check(
      !overCap,
      "graph.windows",
      s"${entries.size} windows exceed ${ConfigContract.MaxWindowsKey} = $maxWindows " +
        s"(env ${ConfigContract.byName(ConfigContract.MaxWindowsKey).envVar})"
    )
    val windows = (if overCap then Vector.empty else entries).flatMap {
      case Window(a, b) =>
        val w = YearWindow(a.toInt, b.toInt)
        r.check(
          w.startYear <= w.endYear,
          "graph.windows",
          s"window ${w.key}: start year exceeds end year"
        )
        Some(w)
      case other =>
        r.check(
          false,
          "graph.windows",
          s"malformed window ${ConfigText.escape(other)} (expected YYYY-YYYY)"
        )
        None
    }
    r.check(raw.isEmpty || overCap || windows.nonEmpty, "graph.windows", "no window given")
    r.check(windows.distinct.size == windows.size, "graph.windows", "duplicate windows")
    val policy = r.version("graph.policy_version")
    val identity = r.version("identity.policy_version")
    r.result(GraphSettings(windows, policy, identity, maxWindows))

  def matching(v: ConfigValues): Either[Vector[ConfigError], MatchSettings] =
    val r = SectionReader(v)
    val policy = r.version("match.policy_version")
    val accept = r.unit("match.accept_threshold")
    val reject = r.unit("match.reject_threshold")
    r.check(
      reject <= accept,
      "match.reject_threshold",
      s"reject threshold $reject exceeds accept threshold $accept"
    )
    r.result(MatchSettings(policy, accept, reject))

  def bridge(v: ConfigValues): Either[Vector[ConfigError], BridgeSettings] =
    val r = SectionReader(v)
    val algorithm = r.version("bridge.algorithm")
    val sample = r.posInt("bridge.sample_size")
    val seed = r.long("bridge.random_seed")
    r.result(BridgeSettings(algorithm, sample, seed))

  def models(v: ConfigValues): Either[Vector[ConfigError], ModelSettings] =
    val r = SectionReader(v)
    val embedding = r.str("models.embedding_model_id")
    val synthesis = r.str("models.synthesis_model_id")
    r.result(ModelSettings(embedding, synthesis))

  /** The embedding model's identity (Phase 7 D-39 item 4 Q1). All four keys are required, like
    * `models.embedding_model_id`: an unset one is an error naming the key and its environment
    * variable. Only consumers that need an embedding model call this; `models` is unchanged and
    * does not read the three added keys. The dimension is ASCII digits in [1,
    * ConfigContract.MaxEmbeddingDimension]; the metric is exactly `cosine` or `euclidean`
    * (case-sensitive, no padding, no default).
    */
  def embedding(v: ConfigValues): Either[Vector[ConfigError], EmbeddingModelSettings] =
    val r = SectionReader(v)
    val id = r.str("models.embedding_model_id")
    val version = r.str("models.embedding_model_version")
    val dimension = r.boundedInt("models.embedding_dimension", ConfigContract.MaxEmbeddingDimension)
    val metricText = r.str("models.embedding_distance_metric")
    val metric =
      if metricText.isEmpty then None else EmbeddingDistanceMetric.parse(metricText).toOption
    r.check(
      metricText.isEmpty || metric.isDefined,
      "models.embedding_distance_metric",
      s"must be exactly one of ${EmbeddingDistanceMetric.values.map(_.wire).mkString(", ")}, " +
        s"got ${ConfigText.escape(metricText)}"
    )
    r.result(EmbeddingModelSettings(id, version, dimension, metric.get))

  def queryBounds(v: ConfigValues): Either[Vector[ConfigError], QueryBounds] =
    val r = SectionReader(v)
    val graphLimit = r.posInt("query.max_graph_limit")
    val vectorLimit = r.posInt("query.max_vector_limit")
    val depth = r.posInt("query.max_path_depth")
    r.result(QueryBounds(graphLimit, vectorLimit, depth))

  /** Character hygiene of every contract key at once (Phase 7, N1): an error for each key whose
    * value contains a forbidden character (ConfigText). Unset values and format rules are left to
    * the section readers. A consumer that reads only some sections can call this to refuse a
    * configuration in which any key, read or not, carries a hidden character.
    */
  def checkAllValues(v: ConfigValues): Either[Vector[ConfigError], Unit] =
    val r = SectionReader(v)
    ConfigContract.keys.foreach(k => r.optStr(k.name))
    r.result(())
