package scholarchain.storage.aws

import java.io.{ByteArrayOutputStream, PrintStream}

import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import software.amazon.awssdk.core.exception.SdkClientException

import scholarchain.storage.StorageError
import scholarchain.storage.cli.LoaderOut

class CauseChainSpec extends AnyFunSuite with BeforeAndAfterEach:

  override def beforeEach(): Unit = FailureRedaction.clear()
  override def afterEach(): Unit = FailureRedaction.clear()

  private val Bucket = "planted-vector-bucket-529607358843"
  private val Account = "529607358843"

  private def nested(): SdkClientException =
    val root = new IllegalStateException(
      s"Could not load SSO token for $Bucket; arn:aws:iam::$Account:role/planted-role " +
        s"at https://portal.sso.us-east-1.amazonaws.com/token accessToken=AAAABBBBCCCCDDDD"
    )
    val mid = new RuntimeException(
      s"Profile 'scholarchain' requires the SSO module on the classpath, account $Account"
    )
    SdkClientException.create(
      "Unable to load credentials from any of the providers in the chain",
      new RuntimeException("DefaultCredentialsProvider failed", mid.initCause(root))
    )

  // the laptop-main opt-in is process-wide: every test starts and ends with it OFF (beforeEach and
  // afterEach call clear); forked test JVMs run suites one after another (testForkedParallel off)
  private def message(e: Throwable): String =
    val f = AwsFailures.describe(e, Set.empty)
    AwsFailures.error(f, AwsFailures.text("s3vectors GetIndex", "idx", f)).message

  test("opt-in OFF: a client-side SdkClientException shows no exception text through any adapter") {
    FailureRedaction.register(Seq(Bucket))
    val e = nested()
    assert(!FailureRedaction.causeChainEnabled)
    val msg = message(e)
    assert(msg.contains("SdkClientException, status none, code \"client-side\""), msg)
    assert(!msg.contains(CauseChain.Sep) && !msg.contains("Unable to load credentials"), msg)
    // the same through the S3, vector, and a queue-style resource mapping
    val f = AwsFailures.describe(e, Set.empty)
    Vector(
      AwsFailures.text("s3 GetObject", Bucket, f, display = Some("<bucket>")),
      AwsFailures.text(
        "s3vectors GetIndex",
        s"$Bucket/idx",
        f,
        display = Some("<vector-bucket>/idx"),
        hide = Seq(Bucket)
      ),
      AwsFailures.text("sqs ReceiveMessage", "queue-a", f),
      AwsFailures.text("secretsmanager GetSecretValue", "secret-a", f)
    ).foreach { t =>
      assert(!t.contains("Unable to load") && !t.contains("DefaultCredentialsProvider"), t)
      assert(!t.contains(CauseChain.Sep) && !t.contains(Bucket), t)
    }
  }

  test("the head line masks the bucket and any account ID, with the opt-in off or on") {
    val f = AwsFailures.describe(nested(), Set.empty)
    val vec = AwsFailures.text(
      "s3vectors GetIndex",
      s"$Bucket/idx",
      f,
      display = Some("<vector-bucket>/idx"),
      hide = Seq(Bucket)
    )
    assert(vec.startsWith("s3vectors GetIndex on \"<vector-bucket>/idx\" failed: "), vec)
    val s3 = AwsFailures.text("s3 PutObject", Bucket, f, display = Some("<bucket>"))
    assert(s3.startsWith("s3 PutObject on \"<bucket>\" failed: "), s3)
    // a resource with no display still has a 12-digit account ID and a registered value masked
    FailureRedaction.register(Seq("my-queue-name"))
    val q = AwsFailures.text("sqs Send", s"my-queue-name-$Account", f)
    assert(!q.contains(Account) && !q.contains("my-queue-name"), q)
    assert(q.contains("<configured-value>"), q)
    FailureRedaction.enableForLaptopMain()
    val on = AwsFailures.text("s3 PutObject", Bucket, f, display = Some("<bucket>"))
    assert(on.startsWith("s3 PutObject on \"<bucket>\" failed: "), on)
  }

  test("opt-in ON: a client-side SdkClientException prints its class and cause chain, redacted") {
    FailureRedaction.enableForLaptopMain(register = Seq(Bucket))
    val msg = message(nested())
    assert(msg.contains("SdkClientException, status none, code \"client-side\""), msg)
    assert(msg.contains("Unable to load credentials from any of the providers"), msg)
    assert(msg.contains("RuntimeException: DefaultCredentialsProvider failed"), msg)
    assert(msg.contains("requires the SSO module on the classpath"), msg)
    assert(msg.contains("IllegalStateException: Could not load SSO token"), msg)
    // nothing planted survives
    Vector(Bucket, Account, "planted-role", "AAAABBBBCCCCDDDD", "portal.sso").foreach(v =>
      assert(!msg.contains(v), s"leaked $v in: $msg")
    )
    assert(msg.contains("<configured-value>") && msg.contains("<account-id>"), msg)
  }

  test("the chain is at most 5 levels of 1000 characters, and a cycle ends it") {
    var t: Throwable = new RuntimeException("x y " * 1000)
    (1 to 9).foreach(i => t = new RuntimeException("level" + i, t))
    val levels = CauseChain.levels(SdkClientException.create("top", t))
    assert(levels.size == 5)
    assert(levels.forall(_.length <= 1000))
    assert(CauseChain.MaxLevelChars == 1000 && CauseChain.MaxLevels == 5)
    val a = new RuntimeException("a")
    val b = new RuntimeException("b", a)
    a.initCause(b)
    assert(CauseChain.levels(a).size == 2)
  }

  test("an IO-caused client fault and non-SDK exceptions still echo no exception text") {
    FailureRedaction.enableForLaptopMain()
    val io = SdkClientException.builder().message("SECRET-DETAIL")
      .cause(new java.io.IOException("SECRET-DETAIL")).build()
    assert(!message(io).contains("SECRET-DETAIL"))
    assert(!message(new IllegalStateException("SECRET-DETAIL")).contains("SECRET-DETAIL"))
  }

  test("a long level keeps its head and its tail, where the per-provider reasons are") {
    val long = "Unable to load credentials from any of the providers in the chain " +
      "Chain(credentialsProviders=[" + (1 to 100).map(i => s"Provider$i()").mkString(
        ", "
      ) + "]) : [" +
      "ProviderA(): reason-alpha, ProviderZ(): reason-omega-REAL]"
    assert(long.length > CauseChain.MaxLevelChars)
    val line = CauseChain.levels(SdkClientException.create(long)).head
    assert(line.length <= CauseChain.MaxLevelChars, line.length.toString)
    assert(line.startsWith("SdkClientException: Unable to load credentials"), line)
    assert(line.contains(CauseChain.Gap) && line.endsWith("reason-omega-REAL]"), line)
  }

  /** The real SDK shape: DefaultCredentialsProvider over a temp SSO profile and an empty token
    * cache. No network: IMDS is disabled, the home directory (which holds the SSO cache) is a temp
    * directory, and no SSO token exists, so the SDK fails before any call. Skipped (cancelled) on a
    * machine whose environment variables resolve credentials anyway.
    */
  test("a real credentials provider failure shows the provider's specific reason") {
    val dir = java.nio.file.Files.createTempDirectory("sc-sso")
    val cfg = dir.resolve("config")
    java.nio.file.Files.writeString(
      cfg,
      """[profile scholarchain]
        |sso_session = sc
        |sso_account_id = 111122223333
        |sso_role_name = ReadOnly
        |region = us-east-1
        |
        |[sso-session sc]
        |sso_region = us-east-1
        |sso_start_url = https://example-portal.awsapps.com/start
        |sso_registration_scopes = sso:account:access
        |""".stripMargin
    )
    val props = Seq("user.home", "aws.disableEc2Metadata")
    val saved = props.map(p => p -> Option(System.getProperty(p)))
    var thrown: Option[Throwable] = None
    try
      System.setProperty("user.home", dir.toString)
      System.setProperty("aws.disableEc2Metadata", "true")
      val file = software.amazon.awssdk.profiles.ProfileFile
        .builder()
        .content(cfg)
        .`type`(software.amazon.awssdk.profiles.ProfileFile.Type.CONFIGURATION)
        .build()
      val provider = software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider
        .builder()
        .profileFile(file)
        .profileName("scholarchain")
        .build()
      try provider.resolveCredentials()
      catch case e: SdkClientException => thrown = Some(e)
      finally provider.close()
    finally
      saved.foreach((p, v) => v.fold(System.clearProperty(p))(System.setProperty(p, _)))
    val e = thrown.getOrElse(cancel("the environment resolves credentials; cannot reproduce"))
    FailureRedaction.enableForLaptopMain(register = Seq(dir.toString))
    val msg = message(e)
    val lines = msg.split(java.util.regex.Pattern.quote(CauseChain.Sep)).toVector
    info(lines.mkString("\n"))
    assert(lines.size >= 2, msg)
    assert(msg.contains("The SSO session associated with this profile has expired"), msg)
    assert(msg.contains("ContainerCredentialsProvider(): Cannot fetch credentials"), msg)
    assert(lines.tail.forall(_.length < 1100), msg)
    assert(!msg.contains("example-portal") && !msg.contains("111122223333"), msg)
  }

  test("the loader prints each cause level on its own line and keeps it redacted") {
    FailureRedaction.enableForLaptopMain(register = Seq(Bucket))
    val e = StorageError.InvalidArgument(message(nested()))
    val err = new ByteArrayOutputStream()
    val out = new LoaderOut(new PrintStream(new ByteArrayOutputStream()), new PrintStream(err))
    out.storageError("local-vector-load", e)
    val lines = err.toString("UTF-8").linesIterator.toVector
    assert(
      lines.head.startsWith("scholarchain-local-vector-load: InvalidArgument: "),
      lines.toString
    )
    assert(lines.head.contains("client-side"))
    assert(lines.count(_.contains("  cause ")) == 4, lines.toString)
    assert(lines.exists(_.contains("1: SdkClientException: Unable to load credentials")))
    assert(lines.forall(l => !l.contains(Bucket) && !l.contains(Account)), lines.toString)
  }

  test("known patterns are redacted even when nothing is registered") {
    FailureRedaction.enableForLaptopMain()
    val e = SdkClientException.create(
      "ARN arn:aws:sts::123456789012:assumed-role/x/y key AKIAABCDEFGHIJKLMNOP " +
        "secret=hunter2 token: abc " + "Z" * 60
    )
    val msg = message(e)
    Vector("123456789012", "AKIAABCDEFGHIJKLMNOP", "hunter2", "ZZZZZZZZ").foreach(v =>
      assert(!msg.contains(v), msg)
    )
  }
