package scholarchain.tests.support

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.time.Instant

import scala.collection.mutable
import scala.util.Try

import scholarchain.core.config.{AwsSettings, ConfigLoader, ModelSettings, Settings}
import scholarchain.core.modelcall.{
  LlmModelIdentity,
  LlmPort,
  LlmRequest,
  LlmResponse,
  ModelCallError,
  ModelCallLimits,
  TokenUsage
}
import scholarchain.rag.answer.{SynthClaim, SynthesisOutput}
import scholarchain.rag.json.{SchemaCheck, StrictJson}
import scholarchain.rag.pipeline.PipelineResult
import scholarchain.rag.plan.{PlannerOutput, QueryPlanMapper, Rejection}
import scholarchain.storage.modelcall.{BedrockLlmPort, SdkConverseClient}

/** The Bedrock spike harness (Phase 9 step 9e, decisions D-02 item 8 and D-03 item 2).
  *
  * It runs the planner on the 15-question `bedrockSpikeSet` of benchmark part 1 and the synthesis
  * stage on the questions that plan and reach evidence, through the REAL rag agents
  * (`QueryPipeline`) over the same in-memory storage fixture as benchmark part 2. The only real
  * component is the `LlmPort`. This file makes no AWS call and names no AWS SDK type: the real port
  * is built by storage's `SdkConverseClient.fromConfig` and `BedrockLlmPort.fromConfig`, and only
  * the live spec (`BedrockSpikeLiveSpec`, tagged `scholarchain.RequiresAws`) does that.
  *
  * Bounds (all enforced by [[GuardedLlm]] BEFORE a call reaches the port):
  *   - a hard call counter: at most [[BedrockSpike.HardMaxCalls]] (60, decision phase-14 D-05 item
  *     2, amending the Phase 9 limit of 30) calls in total, retries included;
  *   - a cost accumulator: refuse a call when spent + worst case would exceed the cap, which is at
  *     most [[BedrockSpike.HardMaxCostUsd]]. Worst case of a call = ceil(chars / 2) x input rate +
  *     maxOutputTokens x output rate. After the call the real cost from usage is added, or the
  *     worst case when the usage is missing (or the call failed in a way that may have been
  *     billed).
  *
  * The report goes to a JSON file under `tests/target/bedrock-spike/` (gitignored build output).
  * Prompt and answer text are never printed; answer text is written only to that local file.
  */
object BedrockSpike:
  /** Names of the environment variables the harness reads (names only; no value is in source). */
  val OptInVar = "SCHOLARCHAIN_BEDROCK_SPIKE"
  val InputRateVar = "SCHOLARCHAIN_SPIKE_INPUT_USD_PER_MTOK"
  val OutputRateVar = "SCHOLARCHAIN_SPIKE_OUTPUT_USD_PER_MTOK"
  val MaxCostVar = "SCHOLARCHAIN_SPIKE_MAX_COST_USD"
  val MaxCallsVar = "SCHOLARCHAIN_SPIKE_MAX_CALLS"
  val ThinkingFallbackVar = "SCHOLARCHAIN_SPIKE_THINKING_FALLBACK"
  val ModelVersionVar = "SCHOLARCHAIN_SPIKE_MODEL_VERSION"
  val CaptureRawVar = "SCHOLARCHAIN_SPIKE_CAPTURE_RAW"
  val MinCallIntervalVar = "SCHOLARCHAIN_SPIKE_MIN_CALL_INTERVAL_MS"
  val MaxCallIntervalMs: Long = 60000L

  val HardMaxCalls: Int = 60
  val HardMaxCostUsd: BigDecimal = BigDecimal(5)
  val DefaultModelVersion: String = "spike-v1"
  val ReportSchema: String = "bedrock-spike-report-v3"

  /** The design assumption of the synthesis budget (D-03 Q-C1): characters per token. */
  val AssumedCharsPerToken: Int = 4

  private val Million = BigDecimal(1000000)

  /** The harness settings, taken from environment variables. */
  final case class Config(
      inputUsdPerMTok: BigDecimal,
      outputUsdPerMTok: BigDecimal,
      maxCostUsd: BigDecimal,
      maxCalls: Int,
      disableThinking: Boolean,
      modelVersion: String,
      minCallIntervalMs: Long = 0L
  )

  object Config:
    private val VersionToken = "^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$".r

    /** The settings, or every problem. Both rates are required (no default: a price is a fact the
      * human supplies). The cost cap defaults to its maximum and may be lower, never higher; the
      * call cap defaults to its maximum and may be lower, never higher.
      */
    def parse(env: Map[String, String]): Either[Vector[String], Config] =
      val problems = Vector.newBuilder[String]
      def text(name: String): Option[String] = env.get(name).map(_.trim).filter(_.nonEmpty)
      def positive(name: String, required: Boolean): Option[BigDecimal] =
        text(name) match
          case None =>
            if required then problems += s"$name is required (USD per million tokens)"
            None
          case Some(v) =>
            Try(BigDecimal(v)).toOption.filter(_ > 0) match
              case some @ Some(_) => some
              case None =>
                problems += s"$name must be a positive number"
                None
      val in = positive(InputRateVar, required = true)
      val out = positive(OutputRateVar, required = true)
      val cap = positive(MaxCostVar, required = false).orElse(Some(HardMaxCostUsd)).filter { c =>
        val ok = c <= HardMaxCostUsd
        if !ok then problems += s"$MaxCostVar must be at most $HardMaxCostUsd"
        ok
      }
      val calls = text(MaxCallsVar) match
        case None => Some(HardMaxCalls)
        case Some(v) =>
          Try(v.toInt).toOption.filter(n => n >= 1 && n <= HardMaxCalls) match
            case some @ Some(_) => some
            case None =>
              problems += s"$MaxCallsVar must be an integer from 1 to $HardMaxCalls"
              None
      val version = text(ModelVersionVar).getOrElse(DefaultModelVersion)
      if !VersionToken.matches(version) then
        problems += s"$ModelVersionVar must be a version token (letters, digits, '.', '_', '-')"
      val interval = text(MinCallIntervalVar) match
        case None => Some(0L)
        case Some(v) =>
          Try(v.toLong).toOption.filter(n => n >= 0L && n <= MaxCallIntervalMs) match
            case some @ Some(_) => some
            case None =>
              problems += s"$MinCallIntervalVar must be an integer from 0 to $MaxCallIntervalMs"
              None
      val ps = problems.result()
      (in, out, cap, calls, interval) match
        case (Some(i), Some(o), Some(c), Some(n), Some(iv)) if ps.isEmpty =>
          Right(Config(i, o, c, n, !text(ThinkingFallbackVar).contains("1"), version, iv))
        case _ => Left(ps)

  /** True only when the opt-in variable is exactly `1`. Anything else keeps the real run off. */
  def optedIn(env: Map[String, String]): Boolean = env.get(OptInVar).map(_.trim).contains("1")

  /** True only when the raw-capture variable is exactly `1` (default off). */
  def captureRawOn(env: Map[String, String]): Boolean =
    env.get(CaptureRawVar).map(_.trim).contains("1")

  /** The windows the spike's default graph serves (benchmark part 2 fixture: W1 and W2), passed to
    * the planner checks as the real pipeline passes the session's served windows.
    */
  def servedWindows: Vector[String] = Vector(Phase9Graph.W1.key, Phase9Graph.W2.key)

  /** Opt-in capture of the raw planner reply (the tool-use JSON text only: never a prompt, a system
    * text, a credential or evidence text). One small JSON file per planner attempt below `dir`,
    * which is under the gitignored report directory. Each reply is cut at `maxChars`.
    */
  final class RawCapture(val dir: Path, val maxChars: Int = RawCapture.MaxReplyChars):
    Files.createDirectories(dir)

    /** Writes the file and returns it; never throws (a failed write is dropped). */
    def write(
        questionId: String,
        attempt: Int,
        pathCodes: Vector[String],
        plannerCodes: Vector[String],
        raw: String
    ): Option[Path] =
      try
        val safeId = questionId.replaceAll("[^A-Za-z0-9_-]", "_").take(40)
        val doc = ujson.Obj(
          "questionId" -> questionId,
          "attempt" -> attempt,
          "pathCodes" -> ujson.Arr.from(pathCodes.map(ujson.Str(_))),
          "plannerCodes" -> ujson.Arr.from(plannerCodes.map(ujson.Str(_))),
          "rawChars" -> raw.length,
          "cut" -> (raw.length > maxChars),
          "raw" -> raw.take(maxChars)
        )
        val file = dir.resolve(s"$safeId-attempt$attempt.json")
        Files.write(file, ujson.write(doc, indent = 2).getBytes(UTF_8))
        Some(file)
      catch case scala.util.control.NonFatal(_) => None

  object RawCapture:
    val MaxReplyChars: Int = 20000

    /** A capture in a fresh `raw-<time>` directory below `base`. */
    def under(base: Path): RawCapture =
      new RawCapture(
        base.resolve("raw-" + Instant.now().toString.replace(":", "").replace(".", ""))
      )

  // ------------------------------------------------------------------ cost and call accounting

  /** Why a call was refused before it was made. */
  enum Refusal(val code: String):
    case MaxCalls extends Refusal("MAX_CALLS")
    case CostCap extends Refusal("COST_CAP")

  /** The call counter and the cost accumulator. Not thread-safe by itself; [[GuardedLlm]]
    * serializes.
    */
  final class Ledger(val config: Config):
    private var spentUsd = BigDecimal(0)
    private var callsMade = 0

    def spent: BigDecimal = spentUsd
    def calls: Int = callsMade

    /** The worst case of a call: ceil(chars / 2) input tokens at the input rate plus every output
      * token the request allows at the output rate.
      */
    def worstCase(chars: Int, maxOutputTokens: Int): BigDecimal =
      BigDecimal((chars.toLong + 1) / 2) * config.inputUsdPerMTok / Million +
        BigDecimal(maxOutputTokens) * config.outputUsdPerMTok / Million

    def actual(usage: TokenUsage): BigDecimal =
      BigDecimal(usage.inputTokens) * config.inputUsdPerMTok / Million +
        BigDecimal(usage.outputTokens) * config.outputUsdPerMTok / Million

    /** Counts the call and returns its worst case, or refuses it (and counts nothing). */
    def admit(chars: Int, maxOutputTokens: Int): Either[Refusal, BigDecimal] =
      val worst = worstCase(chars, maxOutputTokens)
      if callsMade >= config.maxCalls then Left(Refusal.MaxCalls)
      else if spentUsd + worst > config.maxCostUsd then Left(Refusal.CostCap)
      else
        callsMade += 1
        Right(worst)

    /** Adds the cost of an admitted call and returns it. */
    def settle(cost: BigDecimal): BigDecimal =
      spentUsd += cost
      cost

  // ------------------------------------------------------------------ per-call record

  /** One schema violation as the report shows it: the schema keyword that failed and a path made
    * only of schema-declared property names, array indexes and the fixed placeholder
    * [[UndeclaredKey]]. It never holds a model value, a model key or a message.
    */
  final case class Violation(path: String, keyword: String)

  /** One core-validator error as the report shows it: a sanitized path and the error code (the enum
    * case name). Never the validator's message, which can quote model values.
    */
  final case class PathCode(path: String, code: String)

  /** The JSON type that came back at the path of a `type` violation: a type name, never a value. */
  final case class TypeReturned(path: String, returned: String)

  /** The placeholder for any object key that the schema does not declare. */
  val UndeclaredKey = "<undeclared>"

  /** Most violations kept per call, and the longest path kept. Log bounds, not policy values. */
  val MaxViolationsPerCall = 10
  val MaxPathChars = 200

  /** One call (or one refusal) as the report shows it. */
  final case class CallRecord(
      seq: Int,
      stage: String,
      questionId: String,
      attempt: Int,
      latencyMs: Long,
      inputTokens: Option[Int],
      outputTokens: Option[Int],
      stopReason: String,
      truncated: Boolean,
      error: Option[String],
      schemaValid: Option[Boolean],
      rejectionCodes: Vector[String],
      costUsd: BigDecimal,
      worstCaseUsd: BigDecimal,
      usageMissing: Boolean,
      promptChars: Int,
      systemChars: Int,
      validationException: Boolean,
      refused: Option[String],
      violations: Vector[Violation] = Vector.empty,
      plannerCodes: Vector[String] = Vector.empty,
      planErrors: Vector[PathCode] = Vector.empty,
      typesReturned: Vector[TypeReturned] = Vector.empty,
      normalizations: Vector[String] = Vector.empty
  ):
    def counted: Boolean = refused.isEmpty

  /** The violations of a reply as report-safe records. The path of a violation is rebuilt by
    * walking the schema: a segment is kept only when it is `.name` for a property the schema
    * declares at that node, or `[n]` for an array index. Anything else (a key chosen by the model,
    * which `SchemaCheck` puts in the path of an additionalProperties violation) becomes
    * [[UndeclaredKey]] and ends the path. The keyword comes from the schema; the message is
    * dropped.
    */
  object Violations:
    private val Index = "^\\[([0-9]{1,6})\\]".r

    def sanitizePath(schema: ujson.Value, path: String): String =
      val out = new StringBuilder("$")
      var node: Option[ujson.Value] = Some(schema)
      var rest = if path.startsWith("$") then path.drop(1) else path
      var done = false
      while !done && rest.nonEmpty do
        val props: Map[String, ujson.Value] =
          node.flatMap(_.objOpt).flatMap(_.get("properties")).flatMap(_.objOpt)
            .map(_.toMap).getOrElse(Map.empty)
        val items: Option[ujson.Value] = node.flatMap(_.objOpt).flatMap(_.get("items"))
        Index.findPrefixOf(rest) match
          case Some(idx) if items.isDefined =>
            out.append(idx)
            rest = rest.drop(idx.length)
            node = items
          case _ =>
            val hit = props.keys.toVector.sortBy(-_.length).find { k =>
              val seg = "." + k
              rest.startsWith(seg) && (rest.length == seg.length ||
                rest.charAt(seg.length) == '.' || rest.charAt(seg.length) == '[')
            }
            hit match
              case Some(k) =>
                out.append('.').append(k)
                rest = rest.drop(k.length + 1)
                node = props.get(k)
              case None =>
                out.append('.').append(UndeclaredKey)
                done = true
      out.toString.take(MaxPathChars)

    /** The JSON type name of a value: a fixed word, never the value. */
    def typeName(v: ujson.Value): String = v match
      case _: ujson.Str => "string"
      case _: ujson.Obj => "object"
      case _: ujson.Arr => "array"
      case _: ujson.Bool => "boolean"
      case ujson.Null => "null"
      case n: ujson.Num => if n.value.isWhole then "integer" else "number"

    /** The sanitized path of a violation and the type of the value at that path, found by walking
      * the schema and the reply together with the same rules as [[sanitizePath]]. None when the
      * path leaves the declared names (the value is then not located).
      */
    def typeAt(schema: ujson.Value, json: ujson.Value, path: String): Option[TypeReturned] =
      val out = new StringBuilder("$")
      var node: Option[ujson.Value] = Some(schema)
      var cur: Option[ujson.Value] = Some(json)
      var rest = if path.startsWith("$") then path.drop(1) else path
      var ok = true
      while ok && rest.nonEmpty do
        val props: Map[String, ujson.Value] =
          node.flatMap(_.objOpt).flatMap(_.get("properties")).flatMap(_.objOpt)
            .map(_.toMap).getOrElse(Map.empty)
        val items: Option[ujson.Value] = node.flatMap(_.objOpt).flatMap(_.get("items"))
        Index.findPrefixOf(rest) match
          case Some(idx) if items.isDefined =>
            out.append(idx)
            val n = idx.drop(1).dropRight(1).toInt
            cur = cur.flatMap(_.arrOpt).flatMap(_.lift(n))
            rest = rest.drop(idx.length)
            node = items
          case _ =>
            val hit = props.keys.toVector.sortBy(-_.length).find { k =>
              val seg = "." + k
              rest.startsWith(seg) && (rest.length == seg.length ||
                rest.charAt(seg.length) == '.' || rest.charAt(seg.length) == '[')
            }
            hit match
              case Some(k) =>
                out.append('.').append(k)
                cur = cur.flatMap(_.objOpt).flatMap(_.get(k))
                rest = rest.drop(k.length + 1)
                node = props.get(k)
              case None => ok = false
      if ok then cur.map(v => TypeReturned(out.toString.take(MaxPathChars), typeName(v)))
      else None

    def of(schema: SchemaCheck.Compiled, vs: Vector[SchemaCheck.Violation]): Vector[Violation] =
      vs.take(MaxViolationsPerCall).map(v =>
        Violation(sanitizePath(schema.schema, v.path), v.keyword)
      )

  /** Strict parse and schema check of a reply, the way the rag agents do it (never the semantic
    * grounding checks of the planner: those show in the run outcome).
    */
  object Validity:
    def check(
        schema: SchemaCheck.Compiled,
        text: String,
        truncated: Boolean
    ): (Boolean, Vector[String]) =
      if truncated then (false, Vector("TRUNCATED"))
      else
        StrictJson.parse(text.trim) match
          case Left(e) =>
            val code = e.code match
              case "duplicate-key" => "DUPLICATE_KEY"
              case "truncated" => "TRUNCATED"
              case _ => "NOT_JSON"
            (false, Vector(code))
          case Right(json) =>
            val vs = SchemaCheck.check(schema, json)
            if vs.isEmpty then (true, Vector.empty)
            else
              (
                false,
                vs.map(v =>
                  if v.keyword == "additionalProperties" then "UNKNOWN_PROPERTY"
                  else "SCHEMA_VIOLATION"
                ).distinct
              )

  /** The schema violations of a reply, report-safe; empty when the reply is not JSON, is truncated,
    * or is valid.
    */
  def violationsOf(
      schema: SchemaCheck.Compiled,
      text: String,
      truncated: Boolean
  ): Vector[Violation] =
    if truncated then Vector.empty
    else
      StrictJson.parse(text.trim) match
        case Left(_) => Vector.empty
        case Right(json) => Violations.of(schema, SchemaCheck.check(schema, json))

  /** The JSON types returned at the paths of `type` violations of a reply; empty when the reply is
    * not JSON, is truncated, or has none. Bounded like the violations.
    */
  def typesReturnedOf(
      schema: SchemaCheck.Compiled,
      text: String,
      truncated: Boolean
  ): Vector[TypeReturned] =
    if truncated then Vector.empty
    else
      StrictJson.parse(text.trim) match
        case Left(_) => Vector.empty
        case Right(json) =>
          SchemaCheck.check(schema, json).take(MaxViolationsPerCall)
            .filter(_.keyword == "type")
            .flatMap(v => Violations.typeAt(schema.schema, json, v.path)).distinct

  /** Names of the core plan record that a validator path may hold. A path segment outside this set
    * becomes [[UndeclaredKey]], so no model text can reach the report through a path.
    */
  private val PlanFieldNames: Set[String] = Set(
    "queryId",
    "question",
    "operations",
    "targets",
    "researcherNames",
    "windows",
    "topics",
    "institutions",
    "venues",
    "limits",
    "planVersion",
    "provenance",
    "operation",
    "rankingMetric",
    "resultLimit",
    "startYear",
    "endYear",
    "graphLimit",
    "vectorLimit",
    "maxPathDepth",
    "sourceDataset",
    "sourceRecordId",
    "snapshot",
    "runId",
    "schemaVersion",
    "policyVersion",
    "promptVersion",
    "modelVersion",
    "contentHash"
  )

  private val PlanSegment = "^(?:\\.([A-Za-z][A-Za-z0-9]*)|\\[([0-9]{1,6})\\])".r

  /** A core validator path (`$.targets[0].rankingMetric`) reduced to declared plan field names and
    * array indexes; anything else ends the path with [[UndeclaredKey]]. Bounded in length.
    */
  def sanitizePlanPath(path: String): String =
    val out = new StringBuilder("$")
    var rest = if path.startsWith("$") then path.drop(1) else path
    var done = false
    while !done && rest.nonEmpty do
      PlanSegment.findFirstMatchIn(rest) match
        case Some(m) if m.group(2) != null =>
          out.append('[').append(m.group(2)).append(']')
          rest = rest.drop(m.end)
        case Some(m) if PlanFieldNames.contains(m.group(1)) =>
          out.append('.').append(m.group(1))
          rest = rest.drop(m.end)
        case _ =>
          out.append('.').append(UndeclaredKey)
          done = true
    out.toString.take(MaxPathChars)

  val PlanStage = "PLAN"
  val SynthesizeStage = "SYNTHESIZE"

  /** The `LlmPort` that every spike call goes through. It enforces the call counter and the cost
    * cap before forwarding, and records every call. A refused call is not forwarded: it returns a
    * `Permanent` error (so no agent retries it) and sets `stoppedBy`.
    */
  final class GuardedLlm(
      inner: LlmPort,
      val ledger: Ledger,
      plannerSchema: SchemaCheck.Compiled,
      synthesisSchema: SchemaCheck.Compiled,
      nanoTime: () => Long = () => System.nanoTime(),
      capture: Option[RawCapture] = None,
      sleeper: Long => Unit = ms => Thread.sleep(ms),
      pacingClockMs: () => Long = () => System.nanoTime() / 1000000L
  ) extends LlmPort:
    private var lastCallMs: Option[Long] = None
    private var waits = 0

    /** How many calls waited for the minimum call interval. */
    def pacedWaits: Int = synchronized(waits)

    /** Waits until at least `minCallIntervalMs` have passed since the previous call started. Runs
      * for every admitted call (PLAN and SYNTHESIZE); off (no wait, no clock read) at 0.
      */
    private def pace(): Unit =
      val interval = ledger.config.minCallIntervalMs
      if interval > 0 then
        lastCallMs.foreach { last =>
          val elapsed = pacingClockMs() - last
          if elapsed < interval then
            waits += 1
            sleeper(interval - elapsed)
        }
        lastCallMs = Some(pacingClockMs())
    val model: LlmModelIdentity = inner.model
    private val buffer = mutable.ArrayBuffer.empty[CallRecord]
    private var stop: Option[String] = None
    private var current = ""
    private var validator: Option[String => Vector[String]] = None
    private var planValidator: Option[String => Vector[PathCode]] = None
    private var normValidator: Option[String => Vector[String]] = None

    /** The normalizations (`path / CODE`) the planner records for an ACCEPTED reply (see
      * [[normalizationsFor]]). Set by [[BedrockSpike.run]] per question.
      */
    def normalizationValidator_=(f: Option[String => Vector[String]]): Unit = synchronized {
      normValidator = f
    }
    def normalizationValidator: Option[String => Vector[String]] = synchronized(normValidator)

    /** The benchmark question the following calls belong to. */
    def question_=(id: String): Unit = synchronized { current = id }
    def question: String = synchronized(current)

    /** The planner's own checks for the current question: reply text to fixed rejection-code wires
      * (see [[plannerCodesFor]]). Set by [[BedrockSpike.run]] per question.
      */
    def plannerValidator_=(f: Option[String => Vector[String]]): Unit = synchronized {
      validator = f
    }
    def plannerValidator: Option[String => Vector[String]] = synchronized(validator)

    /** The refusal path and code for the current question's reply (see [[planErrorsFor]]). Used
      * whenever the planner codes are not empty.
      */
    def planErrorValidator_=(f: Option[String => Vector[PathCode]]): Unit = synchronized {
      planValidator = f
    }
    def planErrorValidator: Option[String => Vector[PathCode]] = synchronized(planValidator)
    def records: Vector[CallRecord] = synchronized(buffer.toVector)
    def stoppedBy: Option[String] = synchronized(stop)

    private def stageOf(r: LlmRequest): String =
      if r.system.exists(_.startsWith(Models.SynthesisSystemStart)) then SynthesizeStage
      else PlanStage

    def complete(request: LlmRequest): Either[ModelCallError, LlmResponse] = synchronized {
      val stage = stageOf(request)
      val systemChars = request.system.fold(0)(_.length)
      val chars = request.prompt.length + systemChars
      val attempt = buffer.count(r => r.counted && r.questionId == current && r.stage == stage) + 1
      ledger.admit(chars, request.maxOutputTokens) match
        case Left(refusal) =>
          stop = Some(refusal.code)
          buffer += CallRecord(
            buffer.size + 1,
            stage,
            current,
            attempt,
            0L,
            None,
            None,
            s"refused:${refusal.code}",
            truncated = false,
            error = None,
            schemaValid = None,
            rejectionCodes = Vector.empty,
            costUsd = BigDecimal(0),
            worstCaseUsd = ledger.worstCase(chars, request.maxOutputTokens),
            usageMissing = false,
            promptChars = request.prompt.length,
            systemChars = systemChars,
            validationException = false,
            refused = Some(refusal.code)
          )
          Left(ModelCallError.Permanent(s"spike budget: call refused (${refusal.code})"))
        case Right(worst) =>
          pace()
          val t0 = nanoTime()
          val result = inner.complete(request)
          val latency = (nanoTime() - t0) / 1000000L
          val schema = if stage == SynthesizeStage then synthesisSchema else plannerSchema
          val record = result match
            case Right(resp) =>
              val (valid, codes) = Validity.check(schema, resp.text, resp.truncated)
              val viols = violationsOf(schema, resp.text, resp.truncated)
              val pcodes =
                if stage == PlanStage && !resp.truncated then
                  validator.fold(Vector.empty[String])(f =>
                    try f(resp.text)
                    catch case scala.util.control.NonFatal(_) => Vector("VALIDATOR_ERROR")
                  )
                else if stage == PlanStage then Vector("TRUNCATED")
                else Vector.empty[String]
              val perrs =
                if stage == PlanStage && pcodes.nonEmpty then
                  planValidator.fold(Vector.empty[PathCode])(f =>
                    try f(resp.text).take(MaxViolationsPerCall)
                    catch case scala.util.control.NonFatal(_) => Vector.empty[PathCode]
                  )
                else Vector.empty[PathCode]
              val types = typesReturnedOf(schema, resp.text, resp.truncated)
              val norms =
                if stage == PlanStage && !resp.truncated then
                  normValidator.fold(Vector.empty[String])(f =>
                    try f(resp.text).take(MaxViolationsPerCall)
                    catch case scala.util.control.NonFatal(_) => Vector.empty[String]
                  )
                else Vector.empty[String]
              if stage == PlanStage then
                capture.foreach(_.write(
                  current,
                  attempt,
                  perrs.map(e => s"${e.path} / ${e.code}"),
                  pcodes,
                  resp.text
                ))
              val cost = ledger.settle(resp.usage.fold(worst)(ledger.actual))
              CallRecord(
                buffer.size + 1,
                stage,
                current,
                attempt,
                latency,
                resp.usage.map(_.inputTokens),
                resp.usage.map(_.outputTokens),
                if resp.truncated then "max_tokens" else "end_turn",
                resp.truncated,
                None,
                Some(valid),
                codes,
                cost,
                worst,
                resp.usage.isEmpty,
                request.prompt.length,
                systemChars,
                validationException = false,
                refused = None,
                violations = viols,
                plannerCodes = pcodes,
                planErrors = perrs,
                typesReturned = types,
                normalizations = norms
              )
            case Left(err) =>
              val (kind, billed) = err match
                case _: ModelCallError.Transient => ("TRANSIENT", true)
                case _: ModelCallError.Permanent => ("PERMANENT", true)
                case _: ModelCallError.InvalidInput => ("INVALID_INPUT", false)
              // a failure that may have reached the service is charged its worst case
              val cost = ledger.settle(if billed then worst else BigDecimal(0))
              CallRecord(
                buffer.size + 1,
                stage,
                current,
                attempt,
                latency,
                None,
                None,
                s"error:$kind",
                truncated = false,
                error = Some(s"$kind: ${err.message.take(200)}"),
                schemaValid = None,
                rejectionCodes = Vector.empty,
                costUsd = cost,
                worstCaseUsd = worst,
                usageMissing = true,
                promptChars = request.prompt.length,
                systemChars = systemChars,
                validationException = err.message.contains("ValidationException"),
                refused = None
              )
          buffer += record
          result
    }

  // ------------------------------------------------------------------ planner codes

  /** The planner's own rejection codes for one reply, from fixed wires only. It runs the planner's
    * public validation in the harness, in the planner's order: strict parse, schema check (the
    * planner's mapping of keyword to code), `PlannerOutput.decode`, then `QueryPlanMapper.map` (the
    * semantic checks: name, year, topic, venue, institution, target, query syntax, plan validity).
    * It uses the same public functions as the planner, so it attributes EVERY planner attempt, the
    * final one included. The result is `RejectionCode.wire` values only; never a message or model
    * text. An accepted reply gives an empty list.
    */
  def plannerCodesFor(
      schema: SchemaCheck.Compiled,
      text: String,
      question: String,
      queryId: String,
      limits: scholarchain.rag.pipeline.RuntimeLimits,
      promptVersion: String,
      modelVersion: String,
      served: Vector[String] = servedWindows
  ): Vector[String] =
    if text.trim.isEmpty then Vector("NOT_JSON")
    else
      StrictJson.parse(text.trim) match
        case Left(e) =>
          Vector(e.code match
            case "duplicate-key" => "DUPLICATE_KEY"
            case "truncated" => "TRUNCATED"
            case _ => "NOT_JSON")
        case Right(json) =>
          val vs = SchemaCheck.check(schema, json)
          if vs.nonEmpty then
            vs.take(MaxViolationsPerCall).map { v =>
              if v.keyword == "additionalProperties" then "UNKNOWN_PROPERTY"
              else if v.keyword == "enum" &&
                (v.path.startsWith("$.operations") || v.path.endsWith(".operation"))
              then "OPERATION_NOT_ALLOWED"
              else "SCHEMA_VIOLATION"
            }.distinct
          else
            semanticRejections(json, question, queryId, limits, promptVersion, modelVersion, served)
              .map(_.code.wire).distinct

  /** The refusals of a schema-valid reply, from the same public steps the planner runs:
    * `PlannerOutput.decode`, then `QueryPlanMapper.map` WITH the session's served windows (so a
    * "since Y" question is judged as in the real pipeline). Empty when the reply is accepted.
    */
  def semanticRejections(
      json: ujson.Value,
      question: String,
      queryId: String,
      limits: scholarchain.rag.pipeline.RuntimeLimits,
      promptVersion: String,
      modelVersion: String,
      served: Vector[String] = servedWindows
  ): Vector[Rejection] =
    PlannerOutput.decode(json) match
      case Left(rs) => rs
      case Right(out) =>
        QueryPlanMapper.map(
          out,
          question,
          queryId,
          Phase9Graph.runContext,
          limits,
          promptVersion,
          modelVersion,
          served
        ) match
          case Left(rs) => rs
          case Right(_) => Vector.empty

  /** The refusal PATH and CODE of a schema-valid planner reply: for every `Rejection` of
    * `PlannerOutput.decode` and of `QueryPlanMapper.map`, its path (built by the planner's code and
    * checked by `Rejection.safePath`, never model text) and its specific code: `specificCode`, plus
    * ` / <core ErrorCode>` for a core validation error. So `path / code` equals the planner's own
    * `Rejection.pathCode`, e.g. `$.rankingMetric / RANKING_METRIC_NOT_FOR_OPERATIONS`. Never the
    * detail text. Empty when the reply is not schema-valid, or is accepted.
    */
  def normalizationsFor(
      schema: SchemaCheck.Compiled,
      text: String,
      question: String,
      queryId: String,
      limits: scholarchain.rag.pipeline.RuntimeLimits,
      promptVersion: String,
      modelVersion: String,
      served: Vector[String] = servedWindows
  ): Vector[String] =
    StrictJson.parse(text.trim) match
      case Left(_) => Vector.empty
      case Right(json) =>
        if SchemaCheck.check(schema, json).nonEmpty then Vector.empty
        else if semanticRejections(
            json,
            question,
            queryId,
            limits,
            promptVersion,
            modelVersion,
            served
          ).nonEmpty
        then Vector.empty
        else PlannerOutput.decode(json).fold(_ => Vector.empty, _.normalizations.map(_.pathCode))

  def planErrorsFor(
      schema: SchemaCheck.Compiled,
      text: String,
      question: String,
      queryId: String,
      limits: scholarchain.rag.pipeline.RuntimeLimits,
      promptVersion: String,
      modelVersion: String,
      served: Vector[String] = servedWindows
  ): Vector[PathCode] =
    StrictJson.parse(text.trim) match
      case Left(_) => Vector.empty
      case Right(json) =>
        if SchemaCheck.check(schema, json).nonEmpty then Vector.empty
        else
          semanticRejections(json, question, queryId, limits, promptVersion, modelVersion, served)
            .map(r =>
              PathCode(
                r.path.take(MaxPathChars),
                r.specificCode + (if r.errorCode.nonEmpty then s" / ${r.errorCode}" else "")
              )
            ).distinct.take(MaxViolationsPerCall)

  // ------------------------------------------------------------------ the run

  /** What one question did. Answer text is not part of it. `claims` holds, per claim, its type, its
    * verification status and its rule codes; `slots` holds, per claim, the names of the typed slots
    * the model filled (the synthesis output is typed records with no text, decision D-05, so the
    * report is built from these fields and never from model words).
    */
  final case class QuestionResult(
      id: String,
      state: String,
      reasonCode: Option[String],
      planned: Boolean,
      reachedEvidence: Boolean,
      synthesized: Boolean,
      claims: Vector[(String, String, Vector[String])],
      slots: Vector[Vector[String]] = Vector.empty
  )

  /** The names of the typed slots a v2 claim fills (a non-empty or defined value). */
  def filledSlots(c: SynthClaim): Vector[String] =
    Vector(
      "evidenceIds" -> c.evidenceIds.nonEmpty,
      "metric" -> c.metric.isDefined,
      "metricVersion" -> c.metricVersion.isDefined,
      "value" -> c.value.isDefined,
      "window" -> c.window.isDefined,
      "baseWindow" -> c.baseWindow.isDefined,
      "researcherIds" -> c.researcherIds.nonEmpty,
      "pathNodes" -> c.pathNodes.nonEmpty,
      "rankPositions" -> c.rankPositions.nonEmpty,
      "hopCount" -> c.hopCount.isDefined,
      "jointCount" -> c.jointCount.isDefined,
      "shortest" -> c.shortest.isDefined,
      "limitationCode" -> c.limitationCode.isDefined,
      "identityStance" -> c.identityStance.isDefined
    ).collect { case (k, true) => k }

  final case class Result(
      config: Config,
      records: Vector[CallRecord],
      questions: Vector[QuestionResult],
      answers: Vector[(String, String)],
      stoppedBy: Option[String],
      spentUsd: BigDecimal,
      model: String,
      credentialSource: String,
      region: String,
      pacedWaits: Int = 0
  )

  private def percentile(sorted: Vector[Long], p: Int): Long =
    if sorted.isEmpty then 0L
    else sorted(math.max(0, math.ceil(p / 100.0 * sorted.size).toInt - 1))

  /** The default question set: the Bedrock spike set of benchmark part 1. */
  def spikeSet: Vector[String] =
    Phase9Benchmark.part1("bedrockSpikeSet").arr.map(_.str).toVector

  /** Runs the questions through the real agents with `llm` as the only model. Prints counts only.
    */
  def run(
      llm: LlmPort,
      config: Config,
      questionIds: Vector[String],
      out: String => Unit = println,
      nanoTime: () => Long = () => System.nanoTime(),
      credentialSource: String = "none",
      region: String = "",
      capture: Option[RawCapture] = None,
      sleeper: Long => Unit = ms => Thread.sleep(ms),
      pacingClockMs: () => Long = () => System.nanoTime() / 1000000L
  ): Result =
    val planner = Phase9Support.library.get("query-planner").get.compiledSchema
    val synthesis = Phase9Support.library.get("answer-synthesis").get.compiledSchema
    val guard = new GuardedLlm(
      llm,
      new Ledger(config),
      planner,
      synthesis,
      nanoTime,
      capture,
      sleeper,
      pacingClockMs
    )
    val questions = Vector.newBuilder[QuestionResult]
    val answers = Vector.newBuilder[(String, String)]
    questionIds.foreach { id =>
      if guard.stoppedBy.isDefined then
        questions += QuestionResult(
          id,
          "NOT_RUN",
          guard.stoppedBy,
          false,
          false,
          false,
          Vector.empty
        )
      else
        guard.question = id
        val entry = Phase9Benchmark.entries.find(_.id == id).getOrElse(
          throw new IllegalArgumentException(s"no benchmark question $id")
        )
        val spec = RunSpec(
          queryId = s"q-spike-${id.toLowerCase}",
          question = entry.question,
          plannerReply = "",
          env = entry.runtimeEnv
        )
        val rig = new Phase9Rig(spec, guard, Some(guard))
        guard.plannerValidator = Some(text =>
          plannerCodesFor(
            planner,
            text,
            entry.question,
            spec.queryId,
            rig.lim,
            Phase9Support.library.get("query-planner").get.version,
            guard.model.modelVersion
          )
        )
        guard.planErrorValidator = Some(text =>
          planErrorsFor(
            planner,
            text,
            entry.question,
            spec.queryId,
            rig.lim,
            Phase9Support.library.get("query-planner").get.version,
            guard.model.modelVersion
          )
        )
        guard.normalizationValidator = Some(text =>
          normalizationsFor(
            planner,
            text,
            entry.question,
            spec.queryId,
            rig.lim,
            Phase9Support.library.get("query-planner").get.version,
            guard.model.modelVersion
          )
        )
        val before = guard.records.size
        val outcome = Try(rig.pipeline.run(rig.request))
        val mine = guard.records.drop(before)
        val synthesized = mine.exists(r => r.counted && r.stage == SynthesizeStage)
        outcome.toEither match
          case Left(t) =>
            questions += QuestionResult(
              id,
              "ERROR",
              Some(t.getClass.getSimpleName),
              mine.exists(_.stage == PlanStage),
              false,
              synthesized,
              Vector.empty
            )
          case Right(a: PipelineResult.Answered) =>
            answers += id -> a.answer.summary
            questions += QuestionResult(
              id,
              "ANSWERED",
              None,
              true,
              a.build.bundle.graphEvidence.nonEmpty || a.build.bundle.semanticContext.nonEmpty,
              synthesized,
              a.verification.toVector.flatMap(_.verdicts).map(v =>
                (v.claim.claimType.wire, v.status.wire, v.codes)
              ),
              a.verification.toVector.flatMap(_.verdicts).map(v => filledSlots(v.claim))
            )
          case Right(b: PipelineResult.Abstained) =>
            answers += id -> b.abstention.summary
            questions += QuestionResult(
              id,
              "ABSTAINED",
              Some(b.abstention.reasonCode),
              b.audit.isDefined,
              b.build.exists(x =>
                x.bundle.graphEvidence.nonEmpty || x.bundle.semanticContext.nonEmpty
              ),
              synthesized,
              Vector.empty
            )
          case Right(other) =>
            questions += QuestionResult(
              id,
              other.getClass.getSimpleName.toUpperCase,
              None,
              false,
              false,
              synthesized,
              Vector.empty
            )
        out(
          s"SPIKE question $id: calls so far ${guard.ledger.calls}, spent USD ${guard.ledger.spent.setScale(4, BigDecimal.RoundingMode.HALF_UP)}"
        )
    }
    val result = Result(
      config,
      guard.records,
      questions.result(),
      answers.result(),
      guard.stoppedBy,
      guard.ledger.spent,
      guard.model.fingerprint,
      credentialSource,
      region,
      guard.pacedWaits
    )
    printCounts(result, out)
    result

  // ------------------------------------------------------------------ the report

  private def num(n: BigDecimal): ujson.Value = ujson.Num(n.toDouble)

  private def stageTotals(counted: Vector[CallRecord], stage: String): ujson.Value =
    val s = counted.filter(_.stage == stage)
    val judged = s.filter(_.schemaValid.isDefined)
    val valid = judged.count(_.schemaValid.contains(true))
    ujson.Obj(
      "calls" -> s.size,
      "judged" -> judged.size,
      "schemaValid" -> valid,
      "schemaValidRate" -> (if judged.isEmpty then ujson.Null
                            else ujson.Num(valid.toDouble / judged.size)),
      "retries" -> s.count(_.attempt > 1),
      "inputTokens" -> s.flatMap(_.inputTokens).sum,
      "outputTokens" -> s.flatMap(_.outputTokens).sum
    )

  private def countsObj(keys: Vector[String]): ujson.Value =
    ujson.Obj.from(
      keys.groupBy(identity).toVector.sortBy(_._1).map((k, v) =>
        k -> (ujson.Num(v.size): ujson.Value)
      )
    )

  /** Per question and stage: counts of violations by `path:keyword` and of planner codes by code,
    * so the cause reads at a glance. Fixed keywords, schema-declared paths and fixed code wires
    * only. `plannerCodes` counts one per attempt the planner would reject for that code;
    * `harnessCodes` are the existing coarse codes.
    */
  private def diagnostics(calls: Vector[CallRecord]): ujson.Value =
    def stage(cs: Vector[CallRecord]): ujson.Value =
      ujson.Obj(
        "calls" -> cs.size,
        "violationsByPathKeyword" -> countsObj(
          cs.flatMap(_.violations.map(v => s"${v.path}:${v.keyword}"))
        ),
        "plannerCodes" -> countsObj(cs.flatMap(_.plannerCodes)),
        "harnessCodes" -> countsObj(cs.flatMap(_.rejectionCodes)),
        "normalizations" -> countsObj(cs.flatMap(_.normalizations)),
        "planInvalidByPathCode" -> countsObj(
          cs.flatMap(_.planErrors.map(e => s"${e.path} / ${e.code}"))
        ),
        "typeReturnedByPath" -> countsObj(
          cs.flatMap(_.typesReturned.map(t => s"${t.path} / ${t.returned}"))
        )
      )
    ujson.Obj(
      PlanStage -> stage(calls.filter(_.stage == PlanStage)),
      SynthesizeStage -> stage(calls.filter(_.stage == SynthesizeStage))
    )

  /** The report as JSON, built from typed fields (claim types, statuses, rule codes, filled slot
    * names, counts). `answers` holds the answer text, which code composed from the verified slots
    * (decision D-05: the model writes no word of it); it goes only to the local file.
    */
  def report(r: Result): ujson.Value =
    val counted = r.records.filter(_.counted)
    val latencies = counted.map(_.latencyMs).sorted
    val synth = counted.filter(c => c.stage == SynthesizeStage && c.inputTokens.isDefined)
    val synthChars = synth.map(c => c.promptChars + c.systemChars)
    val synthTokens = synth.flatMap(_.inputTokens)
    val observed =
      if synthTokens.sum == 0 then ujson.Null
      else ujson.Num(synthChars.sum.toDouble / synthTokens.sum)
    val verdicts = r.questions.flatMap(_.claims)
    ujson.Obj(
      "schema" -> ReportSchema,
      "generatedAt" -> Instant.now().toString,
      "model" -> r.model,
      "region" -> r.region,
      "credentialSource" -> r.credentialSource,
      "synthesisPrompt" -> ujson.Obj(
        "id" -> "answer-synthesis",
        "version" -> Phase9Support.library.get("answer-synthesis").get.version,
        "outputSchema" -> SynthesisOutput.SchemaVersion,
        "note" -> "claims are typed records with no text; the answers below are composed by code from the verified slots"
      ),
      "pacing" -> ujson.Obj(
        "minCallIntervalMs" -> r.config.minCallIntervalMs.toDouble,
        "pacedWaits" -> r.pacedWaits
      ),
      "limits" -> ujson.Obj(
        "maxCalls" -> r.config.maxCalls,
        "maxCostUsd" -> num(r.config.maxCostUsd),
        "inputUsdPerMTok" -> num(r.config.inputUsdPerMTok),
        "outputUsdPerMTok" -> num(r.config.outputUsdPerMTok),
        "disableThinking" -> r.config.disableThinking
      ),
      "calls" -> ujson.Arr.from(r.records.map { c =>
        ujson.Obj(
          "seq" -> c.seq,
          "stage" -> c.stage,
          "questionId" -> c.questionId,
          "attempt" -> c.attempt,
          "latencyMs" -> c.latencyMs.toDouble,
          "inputTokens" -> c.inputTokens.fold[ujson.Value](ujson.Null)(ujson.Num(_)),
          "outputTokens" -> c.outputTokens.fold[ujson.Value](ujson.Null)(ujson.Num(_)),
          "stopReason" -> c.stopReason,
          "truncated" -> c.truncated,
          "error" -> c.error.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
          "schemaValid" -> c.schemaValid.fold[ujson.Value](ujson.Null)(ujson.Bool(_)),
          "rejectionCodes" -> ujson.Arr.from(c.rejectionCodes.map(ujson.Str(_))),
          "costUsd" -> num(c.costUsd),
          "worstCaseUsd" -> num(c.worstCaseUsd),
          "usageMissing" -> c.usageMissing,
          "promptChars" -> c.promptChars,
          "systemChars" -> c.systemChars,
          "validationException" -> c.validationException,
          "refused" -> c.refused.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
          "violations" -> ujson.Arr.from(c.violations.map(v =>
            ujson.Obj("path" -> v.path, "keyword" -> v.keyword)
          )),
          "plannerCodes" -> ujson.Arr.from(c.plannerCodes.map(ujson.Str(_))),
          "planErrors" -> ujson.Arr.from(c.planErrors.map(e =>
            ujson.Obj("path" -> e.path, "code" -> e.code)
          )),
          "typesReturned" -> ujson.Arr.from(c.typesReturned.map(t =>
            ujson.Obj("path" -> t.path, "type" -> t.returned)
          )),
          "normalizations" -> ujson.Arr.from(c.normalizations.map(ujson.Str(_)))
        )
      }),
      "questions" -> ujson.Arr.from(r.questions.map { q =>
        ujson.Obj(
          "id" -> q.id,
          "state" -> q.state,
          "reasonCode" -> q.reasonCode.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
          "planned" -> q.planned,
          "reachedEvidence" -> q.reachedEvidence,
          "synthesized" -> q.synthesized,
          "diagnostics" -> diagnostics(counted.filter(_.questionId == q.id)),
          "normalizations" -> countsObj(
            counted.filter(c => c.questionId == q.id && c.stage == PlanStage)
              .flatMap(_.normalizations)
          ),
          "claims" -> ujson.Arr.from(q.claims.zipWithIndex.map { case ((t, s, codes), i) =>
            ujson.Obj(
              "claimType" -> t,
              "status" -> s,
              "codes" -> ujson.Arr.from(codes.map(ujson.Str(_))),
              "slots" -> ujson.Arr.from(
                q.slots.lift(i).getOrElse(Vector.empty).map(ujson.Str(_))
              )
            )
          })
        )
      }),
      "totals" -> ujson.Obj(
        "callsUsed" -> counted.size,
        "refusedCalls" -> r.records.count(!_.counted),
        "retries" -> counted.count(_.attempt > 1),
        "inputTokens" -> counted.flatMap(_.inputTokens).sum,
        "outputTokens" -> counted.flatMap(_.outputTokens).sum,
        "latencyMs" -> ujson.Obj(
          "p50" -> percentile(latencies, 50).toDouble,
          "p95" -> percentile(latencies, 95).toDouble
        ),
        "costUsd" -> num(r.spentUsd),
        "stoppedBy" -> r.stoppedBy.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
        "byStage" -> ujson.Obj(
          PlanStage -> stageTotals(counted, PlanStage),
          SynthesizeStage -> stageTotals(counted, SynthesizeStage)
        )
      ),
      "verification" -> ujson.Obj(
        "claimsByStatus" -> ujson.Obj.from(
          verdicts.groupBy(_._2).toVector.sortBy(_._1).map((k, v) =>
            k -> (ujson.Num(v.size): ujson.Value)
          )
        ),
        "claimsByCode" -> ujson.Obj.from(
          verdicts.flatMap(_._3).groupBy(identity).toVector.sortBy(_._1).map((k, v) =>
            k -> (ujson.Num(v.size): ujson.Value)
          )
        ),
        "questions" -> ujson.Obj.from(
          r.questions.groupBy(_.state).toVector.sortBy(_._1).map((k, v) =>
            k -> (ujson.Num(v.size): ujson.Value)
          )
        )
      ),
      "tokenConversion" -> ujson.Obj(
        "assumedCharsPerToken" -> AssumedCharsPerToken,
        "observedCharsPerToken" -> observed,
        "synthesisCalls" -> synth.size,
        "note" -> "characters are system plus user prompt; tokens are the model's reported input tokens"
      ),
      "thinkingField" -> ujson.Obj(
        "disableThinking" -> r.config.disableThinking,
        "validationExceptions" -> r.records.count(_.validationException),
        "note" -> "the adapter withholds the service message, so a ValidationException is not attributed to a field; if the first call fails with one, re-run once with the fallback flag"
      ),
      "answers" -> ujson.Arr.from(r.answers.map((id, text) =>
        ujson.Obj("questionId" -> id, "text" -> text)
      ))
    )

  /** The printed counts: numbers and IDs only, never prompt or answer text. */
  def printCounts(r: Result, out: String => Unit): Unit =
    val j = report(r)("totals")
    out(
      s"SPIKE totals: calls=${j("callsUsed").num.toInt} refused=${j("refusedCalls").num.toInt} " +
        s"retries=${j("retries").num.toInt} inputTokens=${j("inputTokens").num.toInt} " +
        s"outputTokens=${j("outputTokens").num.toInt} costUsd=${r.spentUsd.setScale(4, BigDecimal.RoundingMode.HALF_UP)} " +
        s"p50ms=${j("latencyMs")("p50").num.toLong} p95ms=${j("latencyMs")("p95").num.toLong} " +
        s"stoppedBy=${r.stoppedBy.getOrElse("none")}"
    )
    Vector(PlanStage, SynthesizeStage).foreach { s =>
      val t = j("byStage")(s)
      out(
        s"SPIKE $s: calls=${t("calls").num.toInt} schemaValid=${t("schemaValid").num.toInt}/${t("judged").num.toInt} retries=${t("retries").num.toInt}"
      )
    }
    out(s"SPIKE questions: ${r.questions.map(q => s"${q.id}=${q.state}").mkString(" ")}")

  /** Writes the report below `dir` and returns the file. */
  def write(r: Result, dir: Path): Path =
    Files.createDirectories(dir)
    val name = "spike-" + Instant.now().toString.replace(":", "").replace(".", "") + ".json"
    val file = dir.resolve(name)
    Files.write(file, ujson.write(report(r), indent = 2).getBytes(UTF_8))
    file

  /** The default report directory: `tests/target/bedrock-spike/` (gitignored build output). */
  def reportDir: Path =
    MrFixture.repoRoot.resolve("tests").resolve("target").resolve("bedrock-spike")

  // ------------------------------------------------------------------ the real wiring

  /** The real `LlmPort` and what to close afterwards. Reads names only: the SDK resolves
    * credentials itself (`AWS_PROFILE` or the role chain). Builds the client and the port; makes no
    * call.
    */
  final case class Live(
      port: LlmPort,
      close: () => Unit,
      credentialSource: String,
      region: String
  )

  def buildLive(env: Map[String, String], cfg: Config): Either[Vector[String], Live] =
    val reference = ConfigLoader.readReference().left.map(_.map(_.toString))
    for
      ref <- reference
      values <-
        ConfigLoader.load(Phase9Support.BaseEnv ++ env, ref, None).left.map(_.map(_.toString))
      bounds <- Settings.runtimeBounds(values).left.map(_.map(_.toString))
      region <- values.get("aws.region").toRight(
        Vector("aws.region is not set (SCHOLARCHAIN_AWS_REGION)")
      )
      modelId <- values.get("models.synthesis_model_id").toRight(
        Vector("models.synthesis_model_id is not set (SCHOLARCHAIN_SYNTHESIS_MODEL_ID)")
      )
      _ <- Either.cond(
        region.matches("^[a-z]{2}(-[a-z]+)+-[0-9]$"),
        (),
        Vector("aws.region is not an AWS Region name")
      )
      limits <- ModelCallLimits.of(
        1,
        bounds.synthesisPromptBudgetChars,
        bounds.synthesisPromptBudgetChars,
        math.max(bounds.plannerMaxOutputTokens, bounds.synthesisMaxOutputTokens)
      )
      client <- SdkConverseClient.fromConfig(AwsSettings(region, ""), bounds)
      port <- BedrockLlmPort.fromConfig(
        ModelSettings("", modelId),
        client,
        limits,
        Some(cfg.modelVersion),
        cfg.disableThinking
      )
    yield Live(
      port,
      () => client.close(),
      if env.contains("AWS_PROFILE") then "AWS_PROFILE" else "default provider chain",
      region
    )
end BedrockSpike
