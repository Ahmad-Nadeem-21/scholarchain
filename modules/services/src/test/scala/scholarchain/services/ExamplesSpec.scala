package scholarchain.services

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

/** Contract examples. Each file under `src/test/resources/examples` holds one request and the
  * response the service gives to it, and this spec sends every request to a live server and
  * compares the response field for field (status, listed headers, and the whole JSON body). The
  * same files are the documentation of the API: a response that drifts from its example, or an
  * example that is edited without the service changing, fails the build.
  *
  * File shape:
  * {{{
  * { "description": "...", "scenario": "default" | "model-mismatch",
  *   "before": [ <request>, ... ],            // optional, sent first, responses ignored
  *   "fault": "dynamo-down" | "graph-down" | "tamper-bundles",   // optional, applied after `before`
  *   "faultFirst": "session-writes-down",     // optional, applied before `before`
  *   "request":  { "method", "path", "headers": {..}, "body": <json> | "rawBody": "<text>" },
  *   "response": { "status", "headers": {..}, "body": <json> } }
  * }}}
  * Scenario `evaluation` turns the retrieval-evaluation route on and serves fixture vector hits.
  * Header values may use the placeholders `<api-key>` (a valid test key), `<reader-key>` and
  * `<carol-key>` (other principals) and `<wrong-api-key>`. The clock is frozen, so session times
  * are exact and every stage latency is 0 ms. Every request names its own `X-Request-Id` and
  * `traceparent`, so the responses are exact.
  */
class ExamplesSpec extends AnyFunSuite:
  import TestKit.*

  private def examplesDir: Path =
    Paths.get(getClass.getResource("/examples").toURI)

  private def files: Vector[Path] =
    val stream = Files.list(examplesDir)
    try stream.iterator().asScala.filter(_.toString.endsWith(".json")).toVector.sortBy(_.toString)
    finally stream.close()

  private def rigFor(scenario: String): Rig = scenario match
    case "default" => new Rig(clock = new FixedEpochClock)
    case "model-mismatch" => new Rig(vectorModel = OtherEmbedModel, clock = new FixedEpochClock)
    case "evaluation" =>
      new Rig(clock = new FixedEpochClock, evaluation = true, vectorHits = true)
    case other => fail(s"unknown scenario $other")

  /** A fault applied after the `before` requests, so those run against healthy ports. */
  private def applyFault(rig: Rig, fault: String): Unit = fault match
    case "dynamo-down" => rig.faultyDynamo.failAll = true
    case "graph-down" => rig.faultyGraph.failAll = true
    case "tamper-bundles" => rig.faultyObjects.tamperBundles = true
    // reads work; every update fails, so no stage, plan or terminal write lands (the first put,
    // which begins the session, does)
    case "session-writes-down" =>
      rig.faultyDynamo.failOnly = Some(Set("update"))
      rig.faultyDynamo.failAll = true
    case other => fail(s"unknown fault $other")

  private def send(rig: Rig, request: ujson.Value): Reply =
    val headers = request.obj.get("headers").fold(Map.empty[String, String])(
      _.obj.map((k, v) =>
        k -> v.str
          .replace("<api-key>", QueryKey)
          .replace("<reader-key>", ReadOnlyKey)
          .replace("<carol-key>", CarolKey)
          .replace("<wrong-api-key>", s"alice~${"x" * 40}")
      ).toMap
    )
    val body: Option[Array[Byte]] =
      request.obj.get("rawBody").map(_.str.getBytes(UTF_8)).orElse(
        request.obj.get("body").map(b => ujson.write(b).getBytes(UTF_8))
      )
    Http.send(rig.base, request("method").str, request("path").str, headers, body)

  test("there are examples for the main request and each error class") {
    val names = files.map(_.getFileName.toString.stripSuffix(".json")).toSet
    val required = Set(
      "healthz",
      "readyz-ready",
      "readyz-not-ready",
      "query-answered",
      "query-unsupported-constraint",
      "error-invalid-json",
      "error-unauthorized",
      "error-idempotency-conflict",
      "query-accepted-async",
      "job-status-completed",
      "job-result-completed",
      "job-not-found",
      "evidence-found",
      "evidence-not-found",
      "evidence-store-unavailable",
      "evidence-integrity-failure",
      "graph-node",
      "graph-neighbors-page",
      "graph-neighbors-invalid-cursor",
      "explain-completed",
      "explain-not-found",
      "job-status-failed",
      "evaluation-retrieval-fused",
      "evaluation-retrieval-invalid-k",
      "evaluation-disabled"
    )
    assert(required.subsetOf(names), s"missing: ${required.diff(names)}")
  }

  files.foreach { file =>
    val name = file.getFileName.toString.stripSuffix(".json")
    test(s"example $name: the live response matches the documented response") {
      val example = ujson.read(new String(Files.readAllBytes(file), UTF_8))
      val rig = rigFor(example.obj.get("scenario").fold("default")(_.str))
      try
        example.obj.get("faultFirst").map(_.str).foreach(applyFault(rig, _))
        example.obj.get("before").foreach(_.arr.foreach(send(rig, _)))
        example.obj.get("fault").map(_.str).foreach(applyFault(rig, _))
        val live = send(rig, example("request"))
        val expected = example("response")
        assert(live.status == expected("status").num.toInt, live.body)
        expected.obj.get("headers").foreach(_.obj.foreach { (k, v) =>
          assert(live.header(k).contains(v.str), s"header $k")
        })
        assert(
          live.json == expected("body"),
          s"\nexpected: ${ujson.write(expected("body"), indent = 2)}\nlive:     ${ujson.write(live.json, indent = 2)}"
        )
      finally rig.close()
    }
  }
