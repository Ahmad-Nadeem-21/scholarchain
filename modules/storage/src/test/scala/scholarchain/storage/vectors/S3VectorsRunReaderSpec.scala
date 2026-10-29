package scholarchain.storage.vectors

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.model.RunScope
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.InMemoryGraphRowSource
import scholarchain.storage.s3.S3Location
import scholarchain.storage.vectors.VectorFixtures.*

/** S4a: reading one Spark run for the vector loader: the common gate, then the table. */
class S3VectorsRunReaderSpec extends AnyFunSuite:

  private def root(v: VectorRun): S3Location =
    S3Location.parse(v.run.outputRoot).fold(e => fail(e.message), identity)

  private def read(v: VectorRun, l: VectorLayout = layout()) =
    S3VectorsRunReader.read(v.run.store, v.source, root(v), l)

  test("a COMPLETE run with its marker is read: manifest, five records, no rejects") {
    val v = vectorRun()
    val r = read(v).fold(e => fail(e.message), identity)
    assert(r.manifest.header.runId == v.run.runId)
    assert(r.summaries.records.size == 5 && r.summaries.rejectedTotal == 0)
    assert(v.source.reads.toVector == Vector("semantic/summaries"))
  }

  test("g: a run whose scope differs from the deployment's is refused and no row is read") {
    val bounded = vectorRun(scope = "bounded")
    val e = read(bounded, layout(RunScope.Full))
    e match
      case Left(m: StorageError.ScopeMismatch) =>
        assert(m.expected == "full" && m.recorded == "bounded")
      case other => fail(s"expected ScopeMismatch, got $other")
    assert(bounded.source.reads.isEmpty, "a scope refusal reads no table")
    val full = vectorRun(scope = "full")
    assert(read(
      full,
      layout(RunScope.Bounded)
    ).left.exists(_.isInstanceOf[StorageError.ScopeMismatch]))
    assert(full.source.reads.isEmpty)
  }

  test("the environment is the deployment's: staging and dev read the same manifest alike") {
    val v = vectorRun()
    assert(read(v, layout(env = DeploymentEnvironment.Staging)).isRight)
    assert(read(v, layout(env = DeploymentEnvironment.Dev)).isRight)
  }

  test("d: a run that is not COMPLETE, or not loadable, is not read") {
    val partial = vectorRun(status = "COMPLETED_WITH_INVARIANT_FAILURES", loadable = false)
    val e = read(partial)
    assert(e.left.exists(_.isInstanceOf[StorageError.NotLoadable]), e.toString)
    assert(partial.source.reads.isEmpty)
    val notLoadable = vectorRun(manifestEdit = o => o("loadable") = false)
    assert(read(notLoadable).isLeft && notLoadable.source.reads.isEmpty)
  }

  test("d: a COMPLETE manifest without the _RUN_SUCCESS marker is not read") {
    val v = vectorRun(withMarker = false)
    val e = read(v)
    assert(e.left.exists(_.isInstanceOf[StorageError.NotLoadable]), e.toString)
    assert(e.left.exists(_.message.contains("_RUN_SUCCESS")))
    assert(v.source.reads.isEmpty)
  }

  test("a manifest that names another marker file is refused by the reader, not honoured") {
    val v = vectorRun(manifestEdit = o => o("completionMarker") = "DONE")
    val e = read(v)
    assert(e.left.exists(_.isInstanceOf[StorageError.Invalid]), e.toString)
    assert(v.source.reads.isEmpty)
  }

  test("a manifest copied into another run's directory is refused") {
    val other = "s3://sc-test-spark-out/outputs/run=run_v1_" + "0" * 32
    val b = vectorRun(manifestEdit = o => o("outputRoot") = other)
    val e = read(b)
    assert(e.left.exists(_.isInstanceOf[StorageError.IntegrityFailure]), e.toString)
    assert(b.source.reads.isEmpty)
  }

  test("a missing manifest is NotFound; a missing table is NotFound") {
    val v = vectorRun()
    val empty = S3VectorsRunReader.read(
      scholarchain.storage.Fixtures.sourceStore(),
      v.source,
      root(v),
      layout()
    )
    assert(empty.left.exists(_.isInstanceOf[StorageError.NotFound]), empty.toString)
    val noTable = new InMemoryGraphRowSource(Map.empty)
    val e = S3VectorsRunReader.read(v.run.store, noTable, root(v), layout())
    assert(e.left.exists(_.isInstanceOf[StorageError.NotFound]), e.toString)
  }

  test("a table with the wrong number of rows is an integrity failure") {
    val v = vectorRun(rowCountDelta = 2L)
    val e = read(v)
    assert(e.left.exists(_.isInstanceOf[StorageError.IntegrityFailure]), e.toString)
  }

  test("a duplicate summaryId in the table refuses the run") {
    def duplicate(rows: Vector[ujson.Obj]): Vector[ujson.Obj] = rows :+ copyRow(rows.head)
    val v = vectorRun(edit = _ => duplicate)
    val e = read(v)
    assert(e.left.exists(_.isInstanceOf[StorageError.Invalid]), e.toString)
    assert(e.left.exists(_.message.contains("more than once")))
  }

  test("a malformed record is reported as rejected; the others are still returned") {
    def dropEvidence(rows: Vector[ujson.Obj]): Vector[ujson.Obj] =
      val bad = copyRow(rows.head)
      bad.value.remove("evidenceIds")
      bad +: rows.tail
    val v = vectorRun(edit = _ => dropEvidence)
    val r = read(v).fold(e => fail(e.message), identity)
    assert(r.summaries.records.size == 4 && r.summaries.rejectedTotal == 1)
    assert(r.summaries.rejected.head.reason.code == RejectCode.MissingColumn)
  }
