package scholarchain.storage.aws

import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

import org.scalatest.exceptions.TestCanceledException

import scholarchain.core.config.{AwsSettings, DeploymentEnvironment, VectorLoadSettings}
import scholarchain.core.model.RunScope
import scholarchain.core.modelcall.DeterministicTextEmbedder
import scholarchain.storage.Fixtures
import scholarchain.storage.contract.*
import scholarchain.storage.dynamodb.{RetryPolicy, LedgerLayout}
import scholarchain.storage.neptune.CredentialRef
import scholarchain.storage.s3.ObjectRef
import scholarchain.storage.vectors.*
import scholarchain.storage.vectors.VectorFixtures.*

/** Shared state of the live S3 Vectors specs: the settings, one client pair for the whole run, and
  * the layout of the scratch deployment. Nothing is built before the opt-in and the settings pass,
  * and building a client makes no call (credentials are resolved lazily by the SDK).
  *
  * The scratch deployment is a vector bucket whose name contains `test`, holding the five indexes
  * of `(dev, bounded)` created by Terraform to `VectorIndexSpec.all(layout, VectorFixtures.Model)`:
  * float32, dimension 8, cosine, non-filterable keys `evidenceIds` and `textHash`, and the four
  * claim tags. The specs never create an index.
  */
private[aws] object LiveVectors:
  val Reader: ReadOnlyVectorConnection = new ReadOnlyVectorConnection(
    VectorReaderCredential(CredentialRef.parse("arn:aws:iam::123456789012:role/read").toOption.get)
  )

  private val cases = new AtomicInteger(0)
  val runId: String =
    val bytes = new Array[Byte](4)
    new SecureRandom().nextBytes(bytes)
    s"live-${System.currentTimeMillis}-${bytes.map(b => f"$b%02x").mkString}"

  def nextCase(): Int = cases.incrementAndGet()

  final case class Sides(
      cfg: LiveAwsConfig.Config,
      layout: VectorLayout,
      write: SdkVectorWriteSide,
      read: SdkVectorReadSide
  )

  lazy val sides: Either[Vector[String], Sides] =
    for
      cfg <- LiveAwsConfig.vectors(sys.env.get)
      l <- VectorLayout
        .checked(cfg.bucket, DeploymentEnvironment.Dev, RunScope.Bounded)
        .left.map(e => Vector(e.message))
      aws = AwsSettings(cfg.region, "")
      w <- VectorAdapters.writeSide(aws, SdkVectorFixtures.WriterConnection, cfg.timeoutMs)
      r <- VectorAdapters.readSide(aws, Reader, cfg.timeoutMs)
    yield
      sys.addShutdownHook { w.close(); r.close() }
      Sides(cfg, l, w, r)

  def require(): Sides =
    sides match
      case Left(problems) =>
        throw new TestCanceledException(
          "live S3 Vectors spec not run: " + problems.mkString("; "),
          0
        )
      case Right(s) => s

/** The vector write-port contract run against the REAL adapter ([[SdkVectorWritePort]]) in AWS.
  *
  * It is tagged `scholarchain.RequiresAws` (excluded by `sbt check`) and refuses to run unless
  * `SCHOLARCHAIN_LIVE_VECTORS=1` and the Region and the vector bucket come from the environment
  * ([[LiveAwsConfig]]). It is NOT run by the work order that wrote it. A human enables it for a
  * bounded dev run:
  * {{{
  * export SCHOLARCHAIN_LIVE_VECTORS=1 SCHOLARCHAIN_AWS_REGION=&lt;region&gt;
  * export SCHOLARCHAIN_LIVE_VECTORS_BUCKET=&lt;scratch test vector bucket&gt;
  * sbt 'set storage / Test / testOptions := Seq(Tests.Argument(TestFrameworks.ScalaTest, "-n", "scholarchain.RequiresAws", "-oD"))' "storage/testOnly *S3VectorsLiveSpec *S3VectorsQueryLiveSpec"
  * }}}
  *
  * What it leaves behind. The port has no delete (law 10): every vector is written under the run's
  * unique key prefix `live-<epoch millis>-<random hex>-h<n>-c<k>-`, a few vectors per case (about
  * 15 per run in the topic-and-institution index). Removing them is a human decision with an
  * inventory (escalation rule 2), or a Terraform replacement of the scratch indexes. Note the list
  * case pages through the whole index, so leftovers from earlier runs make it slower.
  *
  * Capabilities, honestly: `Costly` only with `SCHOLARCHAIN_LIVE_VECTORS_COSTLY=1` (the 501-vector
  * case, which the adapter refuses before any call). Not declared: `FaultInjection`, `PureRules`.
  */
class S3VectorsLiveSpec extends VectorWritePortContract:
  override def contractTags: Seq[org.scalatest.Tag] = Seq(RequiresAws)

  override def capabilities: Set[Capability] =
    Option.when(LiveAwsConfig.vectorsCostly(sys.env.get))(Capability.Costly).toSet

  protected def newHarness(): VectorStoreHarness =
    val s = LiveVectors.require()
    new VectorStoreHarness:
      val index: VectorIndexRef = s.layout.indexRef(VectorIndexType.TopicInstitutionSummary)
      val unknownIndex: VectorIndexRef = VectorIndexRef(s.cfg.bucket, "does-not-exist-test")
      val dimension: Int = Model.dimension
      override val prefix: String = s"${LiveVectors.runId}-h${LiveVectors.nextCase()}-"
      def store: VectorWritePort = s.write.port
      def implementationClass: Class[?] = classOf[SdkVectorWritePort]

/** The vector query-port contract run against the REAL adapters ([[SdkVectorQueryExecutor]] and
  * [[SdkVectorIndexAdmin]]) in AWS. The fixture run is loaded with the real loader through
  * [[SdkVectorWritePort]] into the scratch indexes (5 vectors, one per document type, with keys
  * that are the same on every run, so a re-run rewrites the same vectors), the ledger and the
  * pointer are in-memory fakes, and the query port is opened and queried through the real executor.
  * Same opt-in, same settings and same leftovers as [[S3VectorsLiveSpec]]. No capabilities are
  * declared.
  */
class S3VectorsQueryLiveSpec extends VectorQueryPortContract:
  override def contractTags: Seq[org.scalatest.Tag] = Seq(RequiresAws)

  override def capabilities: Set[Capability] = Set.empty

  protected def newHarness(): VectorQueryHarness =
    val s = LiveVectors.require()
    val l = s.layout
    val model = Model
    val keys = Fixtures.layout(l.runScope, l.environment)
    val ledgerLayout: LedgerLayout = Fixtures.ledgerLayout(l.runScope, l.environment)
    val dynamo = Fixtures.ledgerStore()
    val ledger = new DynamoVectorLoadLedger(dynamo, ledgerLayout, RetryPolicy.Default)
    val run = vectorRun(attempt = 1)
    val loader = new S3VectorsRunLoader(
      run.run.store,
      run.source,
      l,
      s.write.admin,
      s.write.port,
      new DeterministicTextEmbedder(model),
      dynamo,
      ledgerLayout,
      ledger,
      assumeTexts(l),
      RetryPolicy.Default,
      settings = VectorLoadSettings(0)
    )
    loader.load(run.run.outputRoot).result.fold(e => throw new AssertionError(e.message), identity)
    val bounds = VectorQueryBounds.of(50).toOption.get
    val opened = ExecutorVectorQueryPort
      .open(
        s.read.executor,
        new DynamoVectorPointerReader(dynamo, ledgerLayout, l),
        s.read.admin,
        l,
        keys,
        bounds,
        RetryPolicy.Default
      )
      .fold(e => throw new AssertionError(e.message), identity)
    new VectorQueryHarness:
      val port: VectorQueryPort = opened
      def runId: String = run.run.runId
      def keyOf(documentType: String): String =
        run.rows.find(_.value("documentType").str == documentType).get("summaryId").str
      def textRef(key: String): ObjectRef = keys.summaryText(key).toOption.get
      def vectorOf(text: String): Vector[Float] =
        DeterministicTextEmbedder.vectorFor(model, text, model.dimension)
      def maxTopK: Int = bounds.maxTopK
