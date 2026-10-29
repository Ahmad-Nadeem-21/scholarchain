package scholarchain.storage

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.RunScope
import scholarchain.storage.manifest.*

/** The strict reader of Spark's `load-manifests/dynamodb.json`. */
class DynamoManifestSpec extends AnyFunSuite:
  import Fixtures.*

  private val RunId = scholarchain.core.ids.RunId.of(runManifest())
  private val Root = s"s3://$SparkBucket/outputs/run=" + RunId.replace(':', '_')

  private def json(edit: ujson.Obj => Unit = _ => ()): String =
    val m = dynamoManifestJson(RunId, Root)
    edit(m)
    ujson.write(m, indent = 2)

  private def attrs(m: ujson.Obj): ujson.Value = m("items")(0)("attributes")

  private def refused(edit: ujson.Obj => Unit, needle: String): Unit =
    DynamoManifestReader.parse(json(edit)) match
      case Left(StorageError.Invalid(_, ps)) =>
        assert(ps.exists(_.contains(needle)), s"no problem mentions '$needle': $ps")
      case other => fail(s"expected a refusal mentioning '$needle', got $other")

  test("a manifest in Spark's shape parses into the header and the run-record declaration") {
    val m = DynamoManifestReader.parse(json()).fold(e => fail(e.message), identity)
    assert(m.header.runId == RunId && m.header.target == "dynamodb")
    assert(m.header.runScope == RunScope.Bounded && m.header.loadable)
    assert(m.header.tables.isEmpty)
    val d = m.runRecord
    assert(d.role == "run-record" && d.keyRunId == RunId)
    assert(d.stage == "spark-analytics" && d.status == "COMPLETE" && d.attempt == 1)
    assert(d.condition == "attribute_not_exists(runId)")
    assert(d.runManifest == "run/run-manifest.json" && d.invariantFailures == 0)
  }

  test("only the literal spark-load-manifest-v3 is accepted (v2 is refused with its name shown)") {
    val v3 = dynamoManifestJson(RunId, Root)
    v3("manifestVersion") = "spark-load-manifest-v3"
    assert(DynamoManifestReader.parse(ujson.write(v3)).isRight)
    val v2 = dynamoManifestJson(RunId, Root)
    v2("manifestVersion") = "spark-load-manifest-v2"
    DynamoManifestReader.parse(ujson.write(v2)) match
      case Left(StorageError.Invalid(_, ps)) =>
        val msg = StorageError.Invalid("x", ps).message
        assert(
          msg.contains("spark-load-manifest-v2") && msg.contains("spark-load-manifest-v3"),
          msg
        )
        assert(msg.forall(c => c >= 0x20 && c <= 0x7e), msg)
      case other => fail(s"expected a refusal, got $other")
  }

  test("the full scope is read as full") {
    val m = dynamoManifestJson(RunId, Root, scope = "full")
    val parsed = DynamoManifestReader.parse(ujson.write(m)).fold(e => fail(e.message), identity)
    assert(parsed.header.runScope == RunScope.Full && parsed.runRecord.runScope == RunScope.Full)
  }

  test("every top-level field is required") {
    List(
      "manifestVersion",
      "target",
      "runId",
      "outputRoot",
      "items",
      "runScope",
      "runScopeRule",
      "runStatus",
      "loadable",
      "completionMarker",
      "requiresCompletionMarker",
      "loadRule"
    ).foreach(k => refused(_.value.remove(k), s"$$.$k: is missing"))
  }

  test("an unknown top-level field is refused, and so is a tables key") {
    refused(m => m("extra") = 1, "\"extra\": unknown field")
    refused(m => m("tables") = ujson.Arr(), "\"tables\": unknown field")
  }

  test("version, target, scope, rule, marker and status are checked") {
    refused(m => m("manifestVersion") = "spark-load-manifest-v1", "manifestVersion")
    refused(m => m("manifestVersion") = "spark-load-manifest-v2", "manifestVersion")
    refused(m => m("target") = "s3", "$.target")
    refused(m => m("runScope") = "both", "runScope: must be exactly one of")
    refused(m => m("runScopeRule") = "something else", "run-scope sentence")
    refused(m => m("completionMarker") = "DONE", "completionMarker")
    refused(m => m("requiresCompletionMarker") = false, "may not waive")
    refused(m => m("loadable") = false, "inconsistent")
    refused(m => m("runId") = "run:v1:zz", "malformed run ID")
    refused(m => m("outputRoot") = "http://x/y", "outputRoot")
  }

  test("the items array must hold exactly one run-record item") {
    refused(m => m("items") = ujson.Arr(), "exactly one item")
    refused(m => m("items") = ujson.Arr(m("items")(0), m("items")(0)), "exactly one item")
    refused(m => m("items")(0)("role") = "audit", "role")
    refused(m => m("items")(0).obj.remove("role"), "role: is missing")
    refused(m => m("items")(0)("extra") = 1, "unknown field")
    refused(m => m("items") = ujson.Arr(1), "must contain only objects")
  }

  test("the key is exactly {runId} with this manifest's run ID") {
    refused(m => m("items")(0)("key")("runId") = "run:v1:" + "0" * 64, "key.runId")
    refused(m => m("items")(0)("key")("extra") = "x", "unknown field")
    refused(m => m("items")(0).obj.remove("key"), "key: is missing")
  }

  test("the condition is exactly attribute_not_exists(runId)") {
    List(
      "attribute_exists(runId)",
      "attribute_not_exists(runId) OR 1 = 1",
      "attribute_not_exists(pk)",
      "ATTRIBUTE_NOT_EXISTS(runId)"
    ).foreach(c => refused(m => m("items")(0)("condition") = c, "condition"))
    refused(m => m("items")(0).obj.remove("condition"), "condition: is missing")
    refused(m => m("items")(0)("condition") = "", "condition: is blank")
  }

  test("each of the ten attributes is required and no other attribute is allowed") {
    List(
      "stage",
      "status",
      "runScope",
      "codeVersion",
      "configDigest",
      "graphPolicyVersion",
      "attempt",
      "invariantFailures",
      "runManifest",
      "runMetrics"
    ).foreach(k => refused(m => attrs(m).obj.remove(k), s"attributes.$k: is missing"))
    refused(m => attrs(m)("extra") = "x", "\"extra\": unknown field")
    refused(m => m("items")(0).obj.remove("attributes"), "attributes: is missing")
  }

  test("attribute types and values are checked") {
    refused(m => attrs(m)("attempt") = "1", "attempt")
    refused(m => attrs(m)("attempt") = -1, "attempt")
    refused(m => attrs(m)("attempt") = 1.5, "attempt")
    refused(m => attrs(m)("invariantFailures") = ujson.Null, "invariantFailures")
    refused(m => attrs(m)("stage") = 5, "stage")
    refused(m => attrs(m)("codeVersion") = " ", "codeVersion: is blank")
    refused(m => attrs(m)("configDigest") = "sha256:abc", "configDigest")
    refused(m => attrs(m)("runManifest") = "../outside.json", "runManifest")
    refused(m => attrs(m)("runMetrics") = "/abs/path", "runMetrics")
  }

  test("the attributes must agree with the manifest's own status and scope") {
    refused(m => attrs(m)("status") = "COMPLETED_WITH_INVARIANT_FAILURES", "attributes.status")
    refused(m => attrs(m)("runScope") = "full", "attributes.runScope")
    refused(m => attrs(m)("runScope") = "both", "attributes.runScope")
  }

  test("every problem is reported together, not only the first") {
    DynamoManifestReader.parse(json { m =>
      m.value.remove("runScope")
      m("extra") = 1
      attrs(m).obj.remove("stage")
    }) match
      case Left(StorageError.Invalid(_, ps)) => assert(ps.size >= 3, ps.toString)
      case other => fail(s"wrong result: $other")
  }

  test("text that is not a JSON object is refused") {
    assert(DynamoManifestReader.parse("not json").left.exists(_.isInstanceOf[StorageError.Invalid]))
    assert(DynamoManifestReader.parse("[1]").left.exists(_.isInstanceOf[StorageError.Invalid]))
    assert(DynamoManifestReader.parse("").isLeft)
  }

  test("a hostile field name or value appears in a message only escaped, in printable ASCII") {
    val hostile = "k" + new String(Character.toChars(0x202e)) + new String(Character.toChars(0xe9))
    val r = DynamoManifestReader.parse(json { m =>
      m(hostile) = 1
      m("items")(0)("condition") = hostile
    })
    val msg = r.left.toOption.get.message
    assert(msg.forall(c => c >= ' ' && c <= '~'), msg)
    assert(msg.contains("\\u202E"))
  }
