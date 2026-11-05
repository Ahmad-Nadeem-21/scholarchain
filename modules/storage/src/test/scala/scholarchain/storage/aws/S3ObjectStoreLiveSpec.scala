package scholarchain.storage.aws

import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

import org.scalatest.exceptions.TestCanceledException

import scholarchain.core.config.AwsSettings
import scholarchain.storage.contract.*
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.s3.{ObjectStore, ObjectStoreLimits}

/** The object-store contract run against the REAL adapter ([[SdkObjectStore]]) in AWS.
  *
  * It is tagged `scholarchain.RequiresAws`, which `sbt check` excludes (`-l`), and it refuses to
  * run unless `SCHOLARCHAIN_LIVE_S3=1` and the Region and bucket come from the environment
  * ([[LiveAwsConfig]]). It is NOT run by the work order that wrote it; a human enables it for a
  * bounded dev run, for example (the build's `Test / testOptions` excludes the tag with `-l`, and
  * an exclusion beats an inclusion, so the run replaces that option for one session):
  * {{{
  * export SCHOLARCHAIN_LIVE_S3=1 SCHOLARCHAIN_AWS_REGION=&lt;region&gt;
  * export SCHOLARCHAIN_LIVE_S3_BUCKET=&lt;scratch test bucket&gt;
  * sbt 'set storage / Test / testOptions := Seq(Tests.Argument(TestFrameworks.ScalaTest, "-n", "scholarchain.RequiresAws", "-oD"))' "storage/testOnly *S3ObjectStoreLiveSpec"
  * }}}
  *
  * Required (infra-engineer): one scratch bucket in `dev` whose name contains `test`, with its
  * default encryption (the adapter sends no SSE header) and the caller's role holding
  * `s3:GetObject`, `s3:PutObject` and `s3:ListBucket` on it (no delete). The spec never creates a
  * bucket.
  *
  * What it leaves behind. The contract deletes nothing (the port has no delete, and the role has no
  * delete permission). Every key is written under the run's unique prefix
  * `live-<epoch millis>-<random hex>-h<n>/c<k>/`, so runs and cases never touch each other's
  * objects. A full run leaves about 150 small objects (each a few bytes). With bucket versioning
  * on, nothing is overwritten either, so there are no old versions. Removing them is a human
  * decision with an inventory (escalation rule 2), or a lifecycle rule on the scratch bucket's
  * `live-` prefix (infra-engineer).
  *
  * Capabilities, honestly. It declares NONE: a real bucket cannot be given a tiny object limit
  * (`TinyLimits`), cannot be told to fail (`FaultInjection`), is not counted by the adapter
  * (`Counters`). Those cases are listed as IGNORED by name. `PureRules` cases touch no store and
  * run in `sbt check` against the fake and against the adapter over a wire model, so they are not
  * repeated here. The adapter is wrapped in the bounded retry ([[S3Adapters.retrying]]) exactly
  * once, as a service would.
  */
class S3ObjectStoreLiveSpec extends ObjectStoreContract:
  import S3ObjectStoreLiveSpec.*

  override def contractTags: Seq[org.scalatest.Tag] = Seq(RequiresAws)

  override def capabilities: Set[Capability] = Set.empty

  protected def newHarness(limits: ObjectStoreLimits): ObjectHarness = harness()

object S3ObjectStoreLiveSpec:
  private val cases = new AtomicInteger(0)
  private val runId: String =
    val bytes = new Array[Byte](4)
    new SecureRandom().nextBytes(bytes)
    s"live-${System.currentTimeMillis}-${bytes.map(b => f"$b%02x").mkString}"

  /** One shared adapter for the whole run. Built only after the opt-in and the settings have been
    * checked; building it makes no call (credentials are resolved lazily by the SDK).
    */
  private lazy val adapter: Either[Vector[String], (LiveAwsConfig.Config, SdkObjectStore)] =
    LiveAwsConfig.s3(sys.env.get).flatMap { cfg =>
      S3Adapters.fromConfig(AwsSettings(cfg.region, ""), cfg.timeoutMs).map { s =>
        sys.addShutdownHook(s.close())
        (cfg, s)
      }
    }

  /** A fresh harness with its own key prefix; cancels the case (never fails, never runs) when the
    * opt-in or a setting is missing.
    */
  def harness(): ObjectHarness =
    adapter match
      case Left(problems) =>
        throw new TestCanceledException("live S3 spec not run: " + problems.mkString("; "), 0)
      case Right((cfg, sdk)) =>
        new ObjectHarness:
          val bucket: String = cfg.bucket
          override val prefix: String = s"$runId-h${cases.incrementAndGet()}/"
          val store: ObjectStore = S3Adapters.retrying(sdk, RetryPolicy.Default)
          def implementationClass: Class[?] = classOf[SdkObjectStore]
