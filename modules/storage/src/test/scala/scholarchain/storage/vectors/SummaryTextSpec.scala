package scholarchain.storage.vectors

import java.nio.charset.StandardCharsets.UTF_8

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{DeploymentEnvironment, VectorLoadSettings}
import scholarchain.core.ids.ContentHash
import scholarchain.core.model.{RunScope, YearWindow}
import scholarchain.core.modelcall.ModelCallError
import scholarchain.storage.{Fixtures, StorageError}
import scholarchain.storage.dynamodb.{AttrValue, DynamoItem}
import scholarchain.storage.neptune.{NeptuneFixtures, PointerStep}
import scholarchain.storage.s3.{
  ObjectStoreSummaryTextCheck,
  S3RunLoader,
  SummaryText,
  SummaryTextBatch,
  SummaryTextReport,
  SummaryTextWriter
}
import scholarchain.storage.vectors.VectorFixtures.*

/** D-40 items 2 and 4: the summary-text writer in the S3 load, "textRef must resolve", the window
  * set on the shared pointer (`s3v-run-pointer-v3`), and the typed refusal of an uncovered window.
  * No AWS, no model call: the in-memory object store, DynamoDB fake, vector store and embedder.
  */
class SummaryTextSpec extends AnyFunSuite:

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private def keyOf(v: VectorRun, documentType: String): String =
    v.rows.find(_.value("documentType").str == documentType).get("summaryId").str

  private def withDocs(extra: Vector[Doc])
      : Fixtures.SparkRun => Vector[ujson.Obj] => Vector[ujson.Obj] =
    run => rows => rows ++ extra.map(row(_, run.runId))

  private val Window1: YearWindow = NeptuneFixtures.Window
  private val Window2: YearWindow = NeptuneFixtures.Window2

  /** A researcher profile of the second window. */
  private val SecondWindowDoc: Doc = Doc(
    "researcher-profile",
    NeptuneFixtures.R2,
    Some(Window2.key),
    "Profile of the second researcher in the second window.",
    Vector(NeptuneFixtures.R2)
  )

  private def pointerOf(d: Deployment): VectorRunPointer =
    ok(VectorRunPointers.read(d.dynamo, d.ledgerLayout, d.l)).getOrElse(fail("no pointer"))

  private def textOf(d: Deployment, ref: scholarchain.storage.s3.ObjectRef): String =
    ok(d.textStore.get(ref, 1L << 20)).getOrElse(fail(s"${ref.uri} does not resolve")).text

  // ------------------------------------------------------------------ the text writer

  test(
    "S3 load, then vector load: every hit's textRef resolves to the exact text and hashes to the record's textHash"
  ) {
    val d = new Deployment
    val v = vectorRun()
    val s3 = ok(d.loadTexts(v))
    assert(s3.summaryTexts.exists(r => r.total == 5 && r.created == 5 && r.unchanged == 0))
    ok(d.loader(v, d.realTexts).load(v.run.outputRoot).result)
    val port = ok(d.open())
    Docs.foreach { doc =>
      val hits = ok(port.query(VectorQuery(
        doc.documentType,
        d.vectorOf(doc.text),
        d.model,
        5
      ))).hits
      val want = keyOf(v, doc.documentType)
      val hit = hits.find(_.key == want).getOrElse(fail(s"no hit for ${doc.documentType}"))
      val text = textOf(d, hit.textRef)
      assert(text == doc.text, s"${hit.textRef.uri} resolves to the exact text")
      assert(ContentHash.of(text) == hit.metadata.textHash)
    }
  }

  test("the vector load refuses to advance the pointer when the S3 text load has not run") {
    val d = new Deployment
    val v = vectorRun()
    val a = d.loader(v, d.realTexts).load(v.run.outputRoot)
    err(a.result) match
      case n: StorageError.NotFound => assert(n.uri.contains("/summaries/"), n.uri)
      case other => fail(s"expected NotFound, got $other")
    assert(ok(VectorRunPointers.read(d.dynamo, d.ledgerLayout, d.l)).isEmpty)
    assert(d.open().left.exists(_.isInstanceOf[StorageError.NoCurrentRun]))
    val rec = ok(d.ledger.get(v.run.runId)).get
    assert(rec.status == VectorLoadRecord.Failed)
    assert(rec.lastFailure.get.step == "check-summary-text")
    // the S3 load completes the picture; the same vector load then goes through
    ok(d.loadTexts(v))
    ok(d.loader(v, d.realTexts).load(v.run.outputRoot).result)
    assert(pointerOf(d).runId == v.run.runId)
  }

  test("a new run whose text is not in S3 holds the previous run's pointer") {
    val d = new Deployment
    val v1 = vectorRun(attempt = 1)
    ok(d.loadTexts(v1))
    ok(d.loader(v1, d.realTexts).load(v1.run.outputRoot).result)
    val before = pointerOf(d)
    // a new summary that only the vector side knows
    val v2 = vectorRun(attempt = 2, edit = withDocs(Vector(SecondWindowDoc)))
    val a = d.loader(v2, d.realTexts).load(v2.run.outputRoot)
    assert(err(a.result).isInstanceOf[StorageError.NotFound])
    assert(pointerOf(d) == before, "generation, run and token untouched")
    assert(ok(d.ledger.get(v2.run.runId)).get.status == VectorLoadRecord.Failed)
    // after the S3 load of the new run, the vector load advances
    ok(d.loadTexts(v2))
    ok(d.loader(v2, d.realTexts).load(v2.run.outputRoot).result)
    assert(pointerOf(d).runId == v2.run.runId)
  }

  test("a rerun of the S3 load writes nothing, and a new run with the same texts writes none") {
    val d = new Deployment
    val v = vectorRun(attempt = 1)
    val first = ok(d.loadTexts(v))
    val written = d.textStore.writeCount
    val second = ok(d.loadTexts(v))
    assert(d.textStore.writeCount == written, "zero writes on a rerun")
    assert(second.created.isEmpty && second.summaryTexts.exists(r => r.created == 0))
    assert(second.summaryTexts.map(_.copy(keys = Vector.empty)) ==
      Some(SummaryTextReport(5, 0, 5, Vector.empty)))
    assert(second.summaryTexts.map(_.keys) == first.summaryTexts.map(_.keys))
    // another run (another run ID, the same texts): the texts are shared, only run files are new
    val v2 = vectorRun(attempt = 2)
    val third = ok(d.loadTexts(v2))
    assert(third.summaryTexts.exists(r => r.created == 0 && r.unchanged == 5))
  }

  test("a key that holds different text refuses the S3 load with zero writes") {
    val d = new Deployment
    val v = vectorRun()
    val ref = ok(d.keys.summaryText(keyOf(v, "paper")))
    ok(d.textStore.putIfAbsent(
      ref,
      "not the paper text".getBytes(UTF_8),
      SummaryTextWriter.ContentType,
      Map.empty
    ))
    val base = d.textStore.writeCount
    err(d.loadTexts(v)) match
      case c: StorageError.ConflictingContent => assert(c.uri == ref.uri)
      case other => fail(s"expected ConflictingContent, got $other")
    assert(d.textStore.writeCount == base, "no text, no run file, no record, no scope marker")
    assert(textOf(d, ref) == "not the paper text", "the existing object is never replaced")
  }

  test("a run that is not admitted gets no text: zero writes") {
    val bad = Vector(
      vectorRun(withMarker = false),
      vectorRun(loadable = false),
      vectorRun(status = "FAILED"),
      vectorRun(scope = "full")
    )
    bad.foreach { v =>
      val d = new Deployment
      assert(d.loadTexts(v).isLeft)
      assert(d.textStore.writeCount == 0)
    }
  }

  test("a text that does not hash to its textHash is refused by the writer before any write") {
    val d = new Deployment
    val v = vectorRun()
    val id = keyOf(v, "paper")
    val writer = new SummaryTextWriter(d.textStore, d.keys)
    val batch = SummaryTextBatch(
      "s3://x/semantic/summaries",
      "spark-semantic-summary-v2",
      Vector(SummaryText(id, "another text", ContentHash.of("Paper summary text.")))
    )
    assert(err(writer.plan(batch, v.run.runId, Fixtures.Snapshot)).isInstanceOf[
      StorageError.IntegrityFailure
    ])
    val twice = batch.copy(texts =
      Vector(
        SummaryText(id, "Paper summary text.", ContentHash.of("Paper summary text.")),
        SummaryText(id, "Paper summary text.", ContentHash.of("Paper summary text."))
      )
    )
    assert(err(writer.plan(twice, v.run.runId, Fixtures.Snapshot)).isInstanceOf[
      StorageError.IntegrityFailure
    ])
    assert(d.textStore.writeCount == 0)
  }

  test("each text object carries provenance metadata, the right content type and the text hash") {
    val d = new Deployment
    val v = vectorRun()
    ok(d.loadTexts(v))
    Docs.foreach { doc =>
      val id = keyOf(v, doc.documentType)
      val ref = ok(d.keys.summaryText(id))
      val head = ok(d.textStore.head(ref)).getOrElse(fail(s"${ref.uri} was not written"))
      assert(head.contentHash == ContentHash.of(doc.text))
      assert(head.contentType == SummaryTextWriter.ContentType)
      val m = head.userMetadata
      assert(m("sc-run-id") == v.run.runId && m("sc-run-scope") == "bounded")
      assert(m("sc-environment") == "dev" && m("sc-source-dataset") == "scholarchain")
      assert(m("sc-source-record-id") == id && m("sc-snapshot") == Fixtures.Snapshot)
      assert(m("sc-schema-version") == "spark-semantic-summary-v2")
      assert(m("sc-source-uri").endsWith("/semantic/summaries"))
    }
    // the stable key has no scope, no run ID and no snapshot (D-05)
    val key = ok(d.keys.summaryText(keyOf(v, "paper"))).key
    assert(key.startsWith("semantic-context/env=dev/summaries/") && !key.contains("run="))
  }

  test("the run record is unchanged by the text writer (s3-run-record-v2, same bytes)") {
    val d = new Deployment
    val v = vectorRun()
    val withTexts = ok(d.loadTexts(v))
    val plainStore = Fixtures.targetStore()
    val plain = ok(new S3RunLoader(v.run.store, plainStore, d.keys).load(v.run.outputRoot))
    assert(plain.summaryTexts.isEmpty, "no source configured, no text written")
    assert(plainStore.keys(Fixtures.CuratedBucket).forall(!_.contains("/summaries/")))
    val a = ok(d.textStore.get(withTexts.record, 1L << 20)).get
    val b = ok(plainStore.get(plain.record, 1L << 20)).get
    assert(a.text == b.text && a.text.contains("\"s3-run-record-v2\""))
  }

  test(
    "the text check: absent is NotFound, other content is IntegrityFailure, a scope mismatch is refused"
  ) {
    val d = new Deployment
    val v = vectorRun()
    val id = keyOf(v, "paper")
    val hash = ContentHash.of("Paper summary text.")
    assert(err(d.realTexts.verify(id, hash)).isInstanceOf[StorageError.NotFound])
    ok(d.loadTexts(v))
    assert(d.realTexts.verify(id, hash) == Right(()))
    assert(err(d.realTexts.verify(id, ContentHash.of("other"))).isInstanceOf[
      StorageError.IntegrityFailure
    ])
    val staging = new ObjectStoreSummaryTextCheck(
      d.textStore,
      Fixtures.layout(RunScope.Bounded, DeploymentEnvironment.Staging)
    )
    val a = d.loader(v, staging).load(v.run.outputRoot)
    assert(err(a.result).isInstanceOf[StorageError.ScopeMismatch])
    assert(d.vectors.putCalls == 0 && d.embedder.calls == 0)
  }

  // ------------------------------------------------------------------ the window set (pointer v3)

  test("the shared pointer is s3v-run-pointer-v3 and holds the run's sorted window set") {
    val d = new Deployment
    assert(VectorRunPointers.Version == "s3v-run-pointer-v3")
    val v = vectorRun(edit = withDocs(Vector(SecondWindowDoc)))
    d.loadOk(v)
    val p = pointerOf(d)
    assert(p.windows == Vector(Window1.key, Window2.key))
    val item = VectorRunPointers.toItem(d.l, p)
    assert(item.attributes("recordVersion") == AttrValue.S("s3v-run-pointer-v3"))
    assert(item.attributes("windows") ==
      AttrValue.L(Vector(AttrValue.S(Window1.key), AttrValue.S(Window2.key))))
    assert(VectorRunPointers.fromItem(d.l, item) == Right(p))
  }

  test("the pointer is read strictly: windows missing, mistyped, unsorted, repeated or too many") {
    val d = new Deployment
    d.loadOk(vectorRun())
    val item = VectorRunPointers.toItem(d.l, pointerOf(d))
    def invalid(attrs: Map[String, AttrValue]): Unit =
      assert(
        err(VectorRunPointers.fromItem(d.l, DynamoItem(attrs))).isInstanceOf[StorageError.Invalid]
      )
    def windows(xs: String*) = AttrValue.L(xs.toVector.map(AttrValue.S(_)))
    invalid(item.attributes - "windows")
    invalid(item.attributes + ("windows" -> AttrValue.S(Window1.key)))
    invalid(item.attributes + ("windows" -> AttrValue.L(Vector(AttrValue.n(2010L)))))
    invalid(item.attributes + ("windows" -> windows(Window2.key, Window1.key)))
    invalid(item.attributes + ("windows" -> windows(Window1.key, Window1.key)))
    invalid(item.attributes + ("windows" -> windows("2010-20")))
    invalid(item.attributes + ("windows" -> windows((0 to 32).map(i =>
      s"${2000 + i}-${2000 + i}"
    )*)))
    invalid(item.attributes + ("recordVersion" -> AttrValue.S("s3v-run-pointer-v2")))
    assert(VectorRunPointers.fromItem(d.l, item).isRight)
    assert(
      err(VectorRunPointer.of(
        pointerOf(d).runId,
        1L,
        "token-0001",
        Model,
        Vector(Window2.key, Window1.key)
      )).isInstanceOf[StorageError.Invalid]
    )
  }

  test(
    "the window set is that of what is served: a window whose only record was rejected is not in it"
  ) {
    val d = new Deployment
    d.embedder.rejectText(SecondWindowDoc.text, ModelCallError.Permanent("refused"))
    val v = vectorRun(edit = withDocs(Vector(SecondWindowDoc)))
    val a = d.loader(v, settings = VectorLoadSettings(1)).load(v.run.outputRoot)
    val r = ok(a.result)
    assert(r.rejectedTotal == 1 && r.rejected.head.stage == RejectStage.Embed)
    assert(pointerOf(d).windows == Vector(Window1.key))
    val port = ok(d.open())
    val refused = err(port.query(VectorQuery(
      "researcher-profile",
      d.vectorOf(SecondWindowDoc.text),
      d.model,
      5,
      window = Some(Window2)
    )))
    assert(refused.isInstanceOf[StorageError.WindowNotServed])
  }

  test(
    "the window set follows the run: a later run that drops a window drops it from the pointer"
  ) {
    val d = new Deployment
    val v1 = vectorRun(attempt = 1, edit = withDocs(Vector(SecondWindowDoc)))
    d.loadOk(v1)
    assert(pointerOf(d).windows == Vector(Window1.key, Window2.key))
    val again = d.loadOk(v1)
    assert(again.pointerStep == PointerStep.AlreadyCurrent, "an unchanged rerun keeps the pointer")
    val v2 = vectorRun(attempt = 2)
    d.loadOk(v2)
    val p = pointerOf(d)
    assert(p.runId == v2.run.runId && p.windows == Vector(Window1.key))
  }

  test("more windows than a pointer holds refuse the load before any vector is embedded or put") {
    val d = new Deployment
    val many = (0 to 32).toVector.map { i =>
      Doc(
        "researcher-profile",
        NeptuneFixtures.R1,
        Some(s"${2000 + i}-${2000 + i}"),
        s"Window text $i.",
        Vector(NeptuneFixtures.R1)
      )
    }
    val v = vectorRun(edit = withDocs(many))
    val a = d.load(v)
    err(a.result) match
      case i: StorageError.Invalid => assert(i.what.contains("window set"), i.toString)
      case other => fail(s"expected Invalid, got $other")
    assert(d.embedder.calls == 0 && d.vectors.putCalls == 0)
    assert(ok(VectorRunPointers.read(d.dynamo, d.ledgerLayout, d.l)).isEmpty)
  }

  // ------------------------------------------------------------------ the uncovered window

  test("a window outside the pinned run's set is WindowNotServed with zero vector queries") {
    val d = new Deployment
    d.loadOk(vectorRun())
    val port = ok(d.open())
    val sent = d.executor.queryCalls
    val q = VectorQuery(
      "researcher-profile",
      d.vectorOf(Docs.head.text),
      d.model,
      5,
      window = Some(Window2)
    )
    err(port.query(q)) match
      case e: StorageError.WindowNotServed =>
        assert(e.window == Window2.key && e.runId == port.pointer.runId)
        assert(e.servedWindows == Vector(Window1.key), e.toString)
        assert(!e.transient && !e.isInstanceOf[StorageError.InvalidArgument])
      case other => fail(s"expected WindowNotServed, got $other")
    // the other windowed document types too
    Vector("community", "collaboration-path").foreach { t =>
      assert(
        port.query(q.copy(documentType =
          t
        )).left.exists(_.isInstanceOf[StorageError.WindowNotServed])
      )
    }
    assert(d.executor.queryCalls == sent, "nothing was sent to the index")
    // the served window answers; a malformed request is still InvalidArgument
    val served = ok(port.query(q.copy(window = Some(Window1))))
    assert(served.hits.nonEmpty)
    assert(d.executor.queryCalls == sent + 1)
    assert(err(port.query(q.copy(window = Some(YearWindow(2020, 2010))))).isInstanceOf[
      StorageError.InvalidArgument
    ])
    assert(err(port.query(q.copy(documentType =
      "paper"
    ))).isInstanceOf[StorageError.InvalidArgument])
    // no window at all: the whole run is served
    assert(ok(port.query(q.copy(window = None))).hits.nonEmpty)
  }

  test("a run without a windowed summary has an empty window set: every window is refused") {
    val d = new Deployment
    val v = vectorRun(edit =
      _ =>
        rows =>
          rows.filter(r =>
            Set("paper", "topic").contains(r.value("documentType").str)
          )
    )
    d.loadOk(v)
    assert(pointerOf(d).windows.isEmpty)
    val port = ok(d.open())
    val sent = d.executor.queryCalls
    err(port.query(VectorQuery(
      "researcher-profile",
      d.vectorOf(Docs.head.text),
      d.model,
      5,
      window = Some(Window1)
    ))) match
      case e: StorageError.WindowNotServed => assert(e.servedWindows.isEmpty)
      case other => fail(s"expected WindowNotServed, got $other")
    assert(d.executor.queryCalls == sent)
  }
