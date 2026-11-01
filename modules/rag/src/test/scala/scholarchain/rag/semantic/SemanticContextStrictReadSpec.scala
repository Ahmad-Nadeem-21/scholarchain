package scholarchain.rag.semantic

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.ContentHash
import scholarchain.rag.TestSupport

/** The strict read of a semantic context (Phase 8 backlog n1): a document without the context-only
  * marker, with an unknown key, with a wrong version or notice, or with items that do not add up is
  * refused. Nothing is defaulted.
  */
class SemanticContextStrictReadSpec extends AnyFunSuite:

  private val model = TestSupport.model()

  private def item(n: Int, text: String, truncated: Boolean = false): SemanticContextItem =
    SemanticContextItem(
      TestSupport.summaryId(s"scr:v2:e$n", "researcher-profile", text),
      "researcher-profile",
      s"scr:v2:e$n",
      Some("2020-2021"),
      TestSupport.RunId,
      model.fingerprint,
      s"s3://test/$n.txt",
      ContentHash.of(text),
      n,
      0.1 * n,
      SemanticContext.UsageContextOnly,
      truncated,
      text
    )

  private def context(items: SemanticContextItem*): SemanticContext =
    SemanticContext(
      SemanticContext.SchemaVersion,
      SemanticContext.UsageContextOnly,
      SemanticContext.Notice,
      model.fingerprint,
      items.toVector,
      Vector.empty,
      0
    )

  private val good: SemanticContext = context(item(1, "first text"), item(2, "second text"))
  private val json: String = SemanticContext.toJson(good)

  private def edited(f: ujson.Value => Unit): String =
    val v = ujson.read(json)
    f(v)
    ujson.write(v)

  private def refused(text: String, expect: String): Unit =
    val r = SemanticContext.fromJson(text)
    assert(r.isLeft, s"expected a refusal mentioning '$expect'")
    assert(r.left.exists(_.contains(expect)), r.toString)

  test("a valid document reads back equal") {
    assert(SemanticContext.fromJson(json) == Right(good))
  }

  test("a document without the context-only marker is refused, not defaulted") {
    refused(edited(_.obj.remove("usage")), "does not decode")
    refused(edited(v => v("items")(0).obj.remove("usage")), "does not decode")
  }

  test("a marker with another value is refused on the context and on every item") {
    refused(edited(v => v("usage") = "EVIDENCE"), "usage is not CONTEXT_ONLY")
    refused(edited(v => v("items")(1)("usage") = "EVIDENCE"), "items[1].usage")
    refused(edited(v => v("items")(0)("usage") = "context_only"), "items[0].usage")
  }

  test("an unknown key is refused at the top and in an item") {
    refused(edited(v => v("extra") = 1), "does not decode")
    refused(edited(v => v("items")(0)("extra") = "x"), "does not decode")
    refused(
      edited(v =>
        v("refused") = ujson.Arr(ujson.Obj("summaryId" -> "x", "reason" -> "r", "z" -> 1))
      ),
      "does not decode"
    )
  }

  test("a duplicate key and trailing text are refused (the document is not strict JSON)") {
    val dup = json.replaceFirst("\\{", "{\"usage\":\"CONTEXT_ONLY\",")
    refused(dup, "not strict JSON")
    refused(json + " {}", "not strict JSON")
    refused("```json\n" + json + "\n```", "not strict JSON")
    refused("", "not strict JSON")
  }

  test("a wrong schema version or notice is refused") {
    refused(edited(v => v("schemaVersion") = "semantic-context-v2"), "schemaVersion")
    refused(edited(v => v("notice") = "This is evidence."), "notice")
  }

  test("items that do not add up are refused") {
    refused(edited(v => v("items")(1)("rank") = 5), "items[1].rank")
    refused(edited(v => v("items")(0)("textHash") = "sha256:abc"), "textHash is malformed")
    refused(edited(v => v("items")(0)("text") = "changed text"), "does not hash")
    refused(edited(v => v("items")(0)("summaryId") = "chk:v1:zz"), "summaryId is malformed")
    refused(edited(v => v("items")(0)("distance") = -1.0), "distance")
    refused(edited(v => v("items")(1)("embeddingModel") = "other@v/1/cosine"), "embeddingModel")
    refused(edited(v => v("items")(1) = ujson.read(ujson.write(v("items")(0)))), "same summaryId")
  }

  test("a truncated item keeps the hash of the full text and is accepted") {
    val full = "a long text that was cut"
    val cut = item(1, full.take(6), truncated = true).copy(textHash = ContentHash.of(full))
    val c = context(cut)
    assert(SemanticContext.fromJson(SemanticContext.toJson(c)) == Right(c))
    // the same cut without the truncated flag is a hash mismatch
    val liar = context(cut.copy(truncated = false))
    refused(SemanticContext.toJson(liar), "does not hash")
  }

  test("a document that is not an object is refused") {
    refused("[]", "does not decode")
    refused("null", "does not decode")
    refused("{}", "does not decode")
  }
end SemanticContextStrictReadSpec
