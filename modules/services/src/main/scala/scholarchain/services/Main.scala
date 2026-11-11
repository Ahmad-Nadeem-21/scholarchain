package scholarchain.services

import java.util.concurrent.CountDownLatch

import scala.util.control.NonFatal

import scholarchain.core.config.{ConfigError, ServicesConfig}
import scholarchain.core.ids.SnapshotLabel
import scholarchain.services.http.RunningServer
import scholarchain.services.resilience.RetryOwner
import scholarchain.services.wiring.{AdapterFactories, AwsAdapterFactories, AwsWiring}

/** Entry point of the services jar.
  *
  * It validates the configuration, builds [[ServicePorts]] from the real AWS adapters
  * ([[AwsWiring]]), composes the service ([[ServiceComposition]]) and serves until the JVM stops.
  * Nothing here makes an AWS call before the listener starts except the read-only opens that
  * `ServiceComposition.start` performs (the graph scope and run pointer, the vector pointer and
  * index descriptions); a failure of those leaves the process alive and `/readyz` not ready, and
  * the refresher tries again. It prints configuration error KEYS and fixed texts only, never a
  * value, and it never reads a secret itself.
  *
  * Exit codes: [[ExitConfig]] (2) for a configuration, snapshot or composition problem,
  * [[ExitNoAdapters]] (3) when the adapters cannot be built, [[ExitStartup]] (4) when the listener
  * cannot start.
  *
  * The served snapshot label comes from the loaded configuration (`services.snapshot_label`); this
  * file reads no environment variable itself.
  */
object Main:
  val ExitConfig = 2
  val ExitNoAdapters = 3
  val ExitStartup = 4

  /** The address the listener binds. It is the container's own interface; the port comes from
    * `services.http_port`.
    */
  val BindHost = "0.0.0.0"

  def main(args: Array[String]): Unit =
    launch(ServicesConfig.fromSystem(), () => new AwsAdapterFactories) match
      case Left(code) => sys.exit(code)
      case Right(server) =>
        Runtime.getRuntime.addShutdownHook(new Thread(() => server.close(), "sc-shutdown"))
        new CountDownLatch(1).await()

  /** The served snapshot label from the configuration, validated; a value-free message if not. */
  def snapshotFrom(cfg: ServicesConfig): Either[String, String] =
    val label = cfg.services.snapshotLabel.trim
    SnapshotLabel.parseSet(label).left.map(_ => "services.snapshot_label is not valid")

  /** Builds and starts the service. `Right` is the running server (closing it also releases the
    * adapter clients); `Left` is the exit code, after a message on stderr.
    *
    * @param portOverride
    *   a listen port other than `services.http_port` (a test uses 0 for an ephemeral port)
    */
  def launch(
      config: Either[Vector[ConfigError], ServicesConfig],
      factories: () => AdapterFactories,
      portOverride: Option[Int] = None,
      host: String = BindHost,
      refreshTimer: Boolean = true,
      sleep: Long => Unit = ms => Thread.sleep(ms)
  ): Either[Int, RunningServer] =
    config match
      case Left(errors) =>
        err("invalid configuration for keys: " + errors.map(_.key).distinct.mkString(", "))
        Left(ExitConfig)
      case Right(cfg) =>
        snapshotFrom(cfg) match
          case Left(message) =>
            err(message)
            Left(ExitConfig)
          case Right(label) =>
            assemble(cfg, label, factories(), portOverride, host, refreshTimer, sleep)

  private def assemble(
      cfg: ServicesConfig,
      label: String,
      factories: AdapterFactories,
      portOverride: Option[Int],
      host: String,
      refreshTimer: Boolean,
      sleep: Long => Unit
  ): Either[Int, RunningServer] =
    AwsWiring.build(cfg, factories, label, sleep) match
      case Left(problems) =>
        problems.foreach(err)
        Left(ExitNoAdapters)
      case Right(wired) =>
        ServiceComposition.build(
          cfg,
          wired.ports,
          sleep = sleep,
          retryOwner = RetryOwner.Ports
        ) match
          case Left(problems) =>
            err(s"the service could not be composed (${problems.size} problem(s))")
            val configured =
              Vector(
                cfg.dataPlane.curatedBucket,
                cfg.dataPlane.artifactBucket,
                cfg.dataPlane.dynamodbTablePrefix
              )
            problems.foreach(p => err(redacted(p, configured)))
            wired.close()
            Left(ExitConfig)
          case Right(composition) =>
            try
              val running =
                composition.start(host, portOverride.getOrElse(cfg.services.httpPort), refreshTimer)
              Right(
                new RunningServer(
                  running.port,
                  () =>
                    running.close()
                    wired.close()
                )
              )
            catch
              case NonFatal(e) =>
                err(s"the listener could not start (${e.getClass.getSimpleName})")
                wired.close()
                Left(ExitStartup)

  /** The exit code for a configuration result that carries no [[ServicesConfig]]: `Left` is a
    * configuration error; `Right` means there is nothing to build adapters from. Kept for callers
    * that only validate; [[launch]] is the start-up path.
    */
  def run(config: Either[Vector[ConfigError], Unit]): Int =
    config match
      case Left(errors) =>
        err("invalid configuration for keys: " + errors.map(_.key).distinct.mkString(", "))
        ExitConfig
      case Right(_) =>
        err("no services configuration was supplied, so no adapters can be built.")
        ExitNoAdapters

  /** A composition problem for stderr: one line, at most 300 characters, with every configured
    * data-plane name (buckets, table prefix) masked in case a checker echoed it.
    */
  private[services] def redacted(problem: String, configured: Vector[String]): String =
    val masked =
      configured.filter(_.nonEmpty).foldLeft(problem)((t, v) => t.replace(v, "<configured>"))
    masked.replaceAll("[\\r\\n\\t]+", " ").take(300)

  private def err(message: String): Unit =
    System.err.println("scholarchain-services: " + message)
