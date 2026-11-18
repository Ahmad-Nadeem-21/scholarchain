package scholarchain.tests.integration

import org.scalatest.Tag
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.tests.support.BedrockSpike

/** The ScalaTest tag that `sbt check` excludes (`-l scholarchain.RequiresAws` in build.sbt). */
object RequiresAws extends Tag("scholarchain.RequiresAws")

/** The REAL Bedrock spike (Phase 9 step 9e). It calls Amazon Bedrock through storage's
  * `BedrockLlmPort` and costs money, so:
  *
  *   - every test here carries the tag `scholarchain.RequiresAws`, which `sbt check` excludes;
  *   - it also needs the explicit opt-in `SCHOLARCHAIN_BEDROCK_SPIKE=1`, and CANCELS without it
  *     (before any client is built);
  *   - it refuses to start (FAILS) without both prices and with a cost or call cap above its
  *     maximum (USD 5, 60 calls; phase-14 D-05 item 2).
  *
  * The base class takes the environment and the client builder as parameters, so that
  * `BedrockSpikeHarnessSpec` can prove the cancel and the refusal without any AWS call; the
  * discovered class [[BedrockSpikeLiveSpec]] passes the real process environment and the real
  * builder.
  *
  * Approved command (names only; the human or an approved agent supplies the values):
  * {{{
  * cd <repository root> && mkdir <sbt lock directory> && { \
  *   AWS_PROFILE=<least-privilege profile> \
  *   SCHOLARCHAIN_AWS_REGION=<region> \
  *   SCHOLARCHAIN_SYNTHESIS_MODEL_ID=<inference profile or model ID> \
  *   SCHOLARCHAIN_SPIKE_INPUT_USD_PER_MTOK=<input price, USD per million tokens> \
  *   SCHOLARCHAIN_SPIKE_OUTPUT_USD_PER_MTOK=<output price, USD per million tokens> \
  *   SCHOLARCHAIN_BEDROCK_SPIKE=1 \
  *   sbt "crossModuleTests/testOnly *BedrockSpikeLiveSpec -- -n scholarchain.RequiresAws"; \
  *   rc=$?; rmdir <sbt lock directory>; }
  * }}}
  * Optional: `SCHOLARCHAIN_SPIKE_MAX_COST_USD` (at most 5), `SCHOLARCHAIN_SPIKE_MAX_CALLS` (at most
  * 60), `SCHOLARCHAIN_SPIKE_MODEL_VERSION` (a version token, default `spike-v1`), and, only after
  * the first call returned a `ValidationException` on the disabled-thinking field,
  * `SCHOLARCHAIN_SPIKE_THINKING_FALLBACK=1` for ONE re-run with `disableThinking = false`.
  *
  * Optional diagnostic: `SCHOLARCHAIN_SPIKE_CAPTURE_RAW=1` (default off) also writes each planner
  * attempt's raw reply (the tool-use JSON only, cut at 20000 characters) with its question id,
  * attempt number and path codes to `tests/target/bedrock-spike/raw-<time>/<id>-attempt<n>.json`.
  *
  * The report is written to `tests/target/bedrock-spike/spike-<time>.json`, which is build output
  * and gitignored (`target/`). It holds answer text, so it stays local.
  */
class BedrockSpikeLiveBase(
    env: Map[String, String],
    buildLive: (
        Map[String, String],
        BedrockSpike.Config
    ) => Either[Vector[String], BedrockSpike.Live]
) extends AnyFunSuite:

  test(
    "bedrock spike: the planner on the 15-question set and synthesis on the questions that reach evidence, through the real LlmPort",
    RequiresAws
  ) {
    assume(
      BedrockSpike.optedIn(env),
      s"${BedrockSpike.OptInVar}=1 is not set: the Bedrock spike is skipped and makes no AWS call"
    )
    val cfg = BedrockSpike.Config.parse(env).fold(
      ps => fail("the Bedrock spike refuses to start: " + ps.mkString("; ")),
      identity
    )
    val live = buildLive(env, cfg).fold(
      ps => fail("the Bedrock spike could not be set up: " + ps.mkString("; ")),
      identity
    )
    try
      val result = BedrockSpike.run(
        live.port,
        cfg,
        BedrockSpike.spikeSet,
        println,
        credentialSource = live.credentialSource,
        region = live.region,
        capture =
          if BedrockSpike.captureRawOn(env) then
            Some(BedrockSpike.RawCapture.under(BedrockSpike.reportDir))
          else None
      )
      val file = BedrockSpike.write(result, BedrockSpike.reportDir)
      println(
        s"SPIKE report written to tests/target/bedrock-spike/${file.getFileName} (gitignored; it holds answer text)"
      )
      val used = result.records.count(_.counted)
      assert(used <= BedrockSpike.HardMaxCalls, s"$used calls")
      assert(result.spentUsd <= cfg.maxCostUsd, s"spent ${result.spentUsd}")
    finally live.close()
  }
end BedrockSpikeLiveBase

/** The discovered suite: the real process environment and the real client builder. */
final class BedrockSpikeLiveSpec
    extends BedrockSpikeLiveBase(sys.env.toMap, BedrockSpike.buildLive)
