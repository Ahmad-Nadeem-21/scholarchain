package scholarchain.storage.aws

import org.scalatest.exceptions.TestCanceledException
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.AwsSettings
import scholarchain.storage.StorageError
import scholarchain.storage.contract.RequiresAws

/** The Secrets Manager secret source ([[SdkSecretSource]]) read against a REAL scratch secret.
  *
  * It is tagged `scholarchain.RequiresAws` (excluded by `sbt check`) and refuses to run unless
  * `SCHOLARCHAIN_LIVE_SECRETS=1`, the Region and the ARN of a scratch secret whose name contains
  * `test` come from the environment ([[LiveAwsConfig.secrets]]). It is NOT run by the work order
  * that wrote it. It reads one secret (a few `GetSecretValue` calls), never prints it and writes
  * nothing. A human enables it for a bounded dev run:
  * {{{
  * export SCHOLARCHAIN_LIVE_SECRETS=1 SCHOLARCHAIN_AWS_REGION=&lt;region&gt;
  * export SCHOLARCHAIN_LIVE_SECRETS_ARN=&lt;scratch secret ARN, 'test' in the name&gt;
  * sbt 'set storage / Test / testOptions := Seq(Tests.Argument(TestFrameworks.ScalaTest, "-n", "scholarchain.RequiresAws", "-oD"))' "storage/testOnly *SecretsLiveSpec"
  * }}}
  */
class SecretsLiveSpec extends AnyFunSuite:
  private lazy val cfg = LiveAwsConfig.secrets(sys.env.get).fold(
    p => throw new TestCanceledException("live Secrets spec not run: " + p.mkString("; "), 0),
    identity
  )

  private def source(arn: String): SdkSecretSource =
    SecretsAdapters
      .fromConfig(AwsSettings(cfg.region, ""), arn, cfg.timeoutMs)
      .fold(p => throw new TestCanceledException(p.mkString("; "), 0), identity)

  test("the scratch secret is read once, by ARN, and never shown", RequiresAws) {
    val s = source(cfg.arn)
    val v = s.read().fold(e => fail(s"unexpected error: ${e.message}"), identity)
    assert(v.size >= 1 && v.size <= SecretsAdapters.ServiceMaxBytes)
    assert(v.toString == "SecretValue(redacted)")
    s.close()
  }

  test("a secret that does not exist is NotFound, without the service message", RequiresAws) {
    val missing = cfg.arn.replaceAll("secret:.*$", "secret:scholarchain-test-missing-0000000000")
    val s = source(missing)
    s.read() match
      case Left(StorageError.NotFound(m)) => assert(m.contains("scholarchain-test-missing"))
      case other => fail(s"expected NotFound, got ${other.left.map(_.message)}")
    s.close()
  }
