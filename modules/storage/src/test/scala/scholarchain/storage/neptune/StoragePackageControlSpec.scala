package scholarchain.storage.neptune

import scala.compiletime.testing.typeCheckErrors

import org.scalatest.funsuite.AnyFunSuite

/** Positive controls for the compile-fail tests in `scholarchain.consumer.ReadOnlySeparationSpec`.
  * This class is INSIDE `scholarchain.storage`, so the package-private members that code outside
  * the package cannot reach compile here. Each snippet is the same text as the negative one, so the
  * outside refusal is the package boundary's doing and not a typo, a wrong arity or a wrong type
  * (m4 of the S3 review).
  */
class StoragePackageControlSpec extends AnyFunSuite:

  test("inside the package a writer credential can be made: WriterCredential(r)") {
    val errs = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      (r: CredentialRef) => WriterCredential(r)
    """)
    assert(errs.isEmpty, errs.map(_.message).toString)
  }

  test("inside the package a writer connection can be made") {
    val errs = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      (w: WriterCredential, e: GraphEndpoint) => new WriterGraphConnection(e, w)
    """)
    assert(errs.isEmpty, errs.map(_.message).toString)
  }

  test("inside the package a RenderedQuery can be made: new RenderedQuery(...)") {
    val errs = typeCheckErrors("""
      import scholarchain.storage.neptune.read.*
      import scala.collection.immutable.SortedMap
      val none = SortedMap.empty[String, QueryParam]
      new RenderedQuery(GraphTemplate.ResearcherById, "MATCH (n) DETACH DELETE n", none, 1L, 1)
    """)
    assert(errs.isEmpty, errs.map(_.message).toString)
  }

  test("inside the package GraphQueries.bind and the two open-time reads can be called") {
    val bind = typeCheckErrors("""
      import scholarchain.storage.neptune.read.*
      GraphQueries.bind(GraphTemplate.ResearcherById, Map.empty[String, QueryParam], 1L, 1)
    """)
    assert(bind.isEmpty, bind.map(_.message).toString)
    val scope = typeCheckErrors("""
      import scholarchain.storage.neptune.read.*
      GraphQueries.renderRecordedScope()
    """)
    assert(scope.isEmpty, scope.map(_.message).toString)
    val run = typeCheckErrors("""
      import scholarchain.storage.neptune.read.*
      GraphQueries.renderCurrentRun()
    """)
    assert(run.isEmpty, run.map(_.message).toString)
  }

  test("the pointer cannot be made invalid, even inside the package: the constructor is private") {
    val viaNew = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      new RunPointer("not a run", Vector("x"), 1L, "token-1234")
    """)
    assert(viaNew.nonEmpty)
    assert(viaNew.exists(e =>
      e.message.contains("private") || e.message.contains("cannot be accessed")
    ))
    val viaApply = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      RunPointer("not a run", Vector("x"), 1L, "token-1234")
    """)
    assert(viaApply.nonEmpty, "apply is private as well")
    assert(RunPointer.of("not a run", Vector("x"), 1L, "token-1234").isLeft)
  }
