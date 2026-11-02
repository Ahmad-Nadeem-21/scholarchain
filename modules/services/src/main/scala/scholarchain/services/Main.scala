package scholarchain.services

import scholarchain.core.config.ServicesConfig

/** Entry point of the services jar.
  *
  * This build links no production adapters: the Neptune, S3 Vectors, DynamoDB, S3, Bedrock and
  * Secrets Manager adapters arrive in the adapter step (Nov 12-14), and only then is a
  * [[ServicePorts]] built from them here. Until then the process validates its configuration and
  * refuses to start, so an image built from this jar can never serve with stand-ins. It prints
  * configuration error KEYS only (never values) and never reads a secret.
  */
object Main:
  val ExitConfig = 2
  val ExitNoAdapters = 3

  def main(args: Array[String]): Unit =
    sys.exit(run(ServicesConfig.fromSystem().map(_ => ())))

  /** The exit code for a configuration result; split out so it can be tested. */
  def run(config: Either[Vector[scholarchain.core.config.ConfigError], Unit]): Int =
    config match
      case Left(errors) =>
        System.err.println(
          "scholarchain-services: invalid configuration for keys: " + errors.map(_.key).distinct
            .mkString(", ")
        )
        ExitConfig
      case Right(_) =>
        System.err.println(
          "scholarchain-services: no production adapters are linked in this build; refusing to start."
        )
        ExitNoAdapters
