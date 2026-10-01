package scholarchain.core.config

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

import scala.util.Try

import scholarchain.core.ids.IdSyntax
import scholarchain.core.model.{SchemaVersions, YearWindow}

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
  * a value only to `config_version` and `environment`; every bucket, endpoint, threshold, model ID,
  * account ID, graph window, and bridge parameter is `null` there and must come from a deployment
  * file or the environment. A contract test enforces this.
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

  /** Keys whose reference value may be non-null. */
  val ReferenceValueAllowed: Set[String] = Set(VersionKey, "environment")

  val keys: Vector[Key] = Vector(
    Key("environment", "SCHOLARCHAIN_ENV", true, "dev or staging"),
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
            .map(e =>
              Vector(ConfigError(
                ConfigContract.ConfigFileEnvVar,
                s"cannot read '$p': ${e.getMessage}"
              ))
            )
            .map(t => Some(p -> t))
      values <- load(env, ref, file)
    yield values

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
    YamlSubset.parse(text, origin).flatMap { pairs =>
      val m = pairs.toMap
      val version = m.get(ConfigContract.VersionKey).flatten
      val versionErr =
        if version.flatMap(_.toIntOption).exists(ConfigContract.SupportedVersions.contains) then
          Vector.empty
        else
          Vector(
            ConfigError(
              s"$origin:${ConfigContract.VersionKey}",
              s"unsupported or missing config_version '${version.getOrElse("")}' " +
                s"(supported: ${ConfigContract.SupportedVersions.mkString(", ")})"
            )
          )
      val unknown =
        m.keySet.filterNot(k => k == ConfigContract.VersionKey || ConfigContract.byName.contains(k))
          .toVector.sorted.map(k => ConfigError(s"$origin:$k", "unknown configuration key"))
      val missing =
        if !requireAllKeys then Vector.empty
        else
          ConfigContract.keys.map(_.name).filterNot(m.contains)
            .map(k => ConfigError(s"$origin:$k", "reference file does not declare this key"))
      val es = versionErr ++ unknown ++ missing
      if es.isEmpty then Right(m - ConfigContract.VersionKey) else Left(es)
    }

  private def environment(env: Map[String, String])
      : Either[Vector[ConfigError], Map[String, String]] =
    val found = ConfigContract.keys.flatMap(k => env.get(k.envVar).map(v => k -> v))
    val blank =
      found.collect { case (k, v) if v.trim.isEmpty => ConfigError(k.envVar, "is set but blank") }
    if blank.nonEmpty then Left(blank) else Right(found.map((k, v) => k.name -> v.trim).toMap)

// ---------------------------------------------------------------- typed sections

enum DeploymentEnvironment(val wire: String):
  case Dev extends DeploymentEnvironment("dev")
  case Staging extends DeploymentEnvironment("staging")

final case class AwsSettings(region: String, accountId: String)
final case class StorageSettings(rawBucket: String, curatedBucket: String, artifactBucket: String)
final case class StoreSettings(
    neptuneEndpoint: String,
    dynamodbTablePrefix: String,
    vectorBucket: String,
    opensearchEndpoint: Option[String]
)
final case class GraphSettings(
    windows: Vector[YearWindow],
    policyVersion: String,
    identityPolicyVersion: String
)
final case class MatchSettings(
    policyVersion: String,
    acceptThreshold: Double,
    rejectThreshold: Double
)
final case class BridgeSettings(algorithm: String, sampleSize: Int, randomSeed: Long)
final case class ModelSettings(embeddingModelId: String, synthesisModelId: String)
final case class QueryBounds(maxGraphLimit: Int, maxVectorLimit: Int, maxPathDepth: Int)

/** Collects every error of one section instead of stopping at the first. */
private final class SectionReader(values: ConfigValues):
  private val errs = Vector.newBuilder[ConfigError]
  private def fail(k: String, m: String): Unit = errs += ConfigError(k, m)

  def str(k: String): String = values.get(k) match
    case Some(v) if v.trim.nonEmpty => v.trim
    case _ =>
      val env = ConfigContract.byName.get(k).fold("")(key => s" (env ${key.envVar})")
      fail(k, s"required value is not set$env"); ""

  def optStr(k: String): Option[String] = values.get(k).map(_.trim).filter(_.nonEmpty)

  def matching(k: String, pattern: String, what: String): String =
    val v = str(k)
    if v.nonEmpty && !v.matches(pattern) then fail(k, s"must be $what, got '$v'")
    v

  def version(k: String): String =
    val v = str(k)
    if v.nonEmpty && !IdSyntax.isVersionToken(v) then fail(k, s"malformed version '$v'")
    v

  def posInt(k: String): Int =
    val v = str(k)
    v.toIntOption match
      case Some(n) if n > 0 => n
      case _ if v.isEmpty => 0
      case _ => fail(k, s"must be a positive integer, got '$v'"); 0

  def long(k: String): Long =
    val v = str(k)
    v.toLongOption.getOrElse { if v.nonEmpty then fail(k, s"must be an integer, got '$v'"); 0L }

  def unit(k: String): Double =
    val v = str(k)
    v.toDoubleOption match
      case Some(d) if d >= 0.0 && d <= 1.0 => d
      case _ if v.isEmpty => 0.0
      case _ => fail(k, s"must be a number in [0, 1], got '$v'"); 0.0

  def check(cond: Boolean, k: String, m: => String): Unit = if !cond then fail(k, m)

  def result[A](a: => A): Either[Vector[ConfigError], A] =
    val es = errs.result()
    if es.isEmpty then Right(a) else Left(es)

object Settings:
  private val Bucket = "^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$"
  private val Host = "^[A-Za-z0-9.-]+(:[0-9]{1,5})?$"
  private val Window = "^([0-9]{4})-([0-9]{4})$".r

  def environment(v: ConfigValues): Either[Vector[ConfigError], DeploymentEnvironment] =
    val r = SectionReader(v)
    val s = r.str("environment")
    val env = DeploymentEnvironment.values.find(_.wire == s)
    r.check(s.isEmpty || env.isDefined, "environment", s"must be dev or staging, got '$s'")
    r.result(env.get)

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

  def stores(v: ConfigValues): Either[Vector[ConfigError], StoreSettings] =
    val r = SectionReader(v)
    val neptune = r.matching("stores.neptune_endpoint", Host, "a host name with optional port")
    val prefix =
      r.matching("stores.dynamodb_table_prefix", "^[A-Za-z0-9_.-]{1,64}$", "a table prefix")
    val vector = r.matching("stores.vector_bucket", Bucket, "a bucket name")
    val os = r.optStr("stores.opensearch_endpoint")
    os.foreach(h => r.check(h.matches(Host), "stores.opensearch_endpoint", s"malformed host '$h'"))
    r.result(StoreSettings(neptune, prefix, vector, os))

  def graph(v: ConfigValues): Either[Vector[ConfigError], GraphSettings] =
    val r = SectionReader(v)
    val raw = r.str("graph.windows")
    val windows = raw.split(",").toVector.map(_.trim).filter(_.nonEmpty).flatMap {
      case Window(a, b) =>
        val w = YearWindow(a.toInt, b.toInt)
        r.check(
          w.startYear <= w.endYear,
          "graph.windows",
          s"window ${w.key}: start year exceeds end year"
        )
        Some(w)
      case other =>
        r.check(false, "graph.windows", s"malformed window '$other' (expected YYYY-YYYY)"); None
    }
    r.check(raw.isEmpty || windows.nonEmpty, "graph.windows", "no window given")
    r.check(windows.distinct.size == windows.size, "graph.windows", "duplicate windows")
    val policy = r.version("graph.policy_version")
    val identity = r.version("identity.policy_version")
    r.result(GraphSettings(windows, policy, identity))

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

  def queryBounds(v: ConfigValues): Either[Vector[ConfigError], QueryBounds] =
    val r = SectionReader(v)
    val graphLimit = r.posInt("query.max_graph_limit")
    val vectorLimit = r.posInt("query.max_vector_limit")
    val depth = r.posInt("query.max_path_depth")
    r.result(QueryBounds(graphLimit, vectorLimit, depth))
