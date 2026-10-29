package scholarchain.storage.vectors

import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

/** D-39 item 4: S3 Vectors indexes are created by Terraform only (infra-engineer, Phase 12), never
  * at run time. No runtime type of the vectors package exposes a create operation, and no source
  * line of the package defines one. The compile-time half of this guarantee (the read port and the
  * index administration port have no such member) is in
  * `scholarchain.consumer.VectorReadOnlySeparationSpec`.
  */
class NoRuntimeCreateSpec extends AnyFunSuite:

  /** Words that name an operation no runtime type here may have: creating, tagging or changing an
    * index, and anything that removes data (law 10).
    */
  private val Forbidden = Vector(
    "create",
    "untag",
    "settags",
    "updatetags",
    "delete",
    "remove",
    "drop",
    "purge",
    "truncate",
    "destroy",
    "wipe",
    "erase",
    "clear"
  )

  private val RuntimeTypes: Vector[Class[?]] = Vector(
    classOf[VectorIndexAdmin],
    classOf[InMemoryVectorIndexAdmin],
    VectorIndexGuard.getClass,
    classOf[S3VectorsRunLoader],
    classOf[VectorQueryPort],
    classOf[ExecutorVectorQueryPort],
    ExecutorVectorQueryPort.getClass,
    classOf[VectorQueryExecutor],
    classOf[InMemoryVectorQueryExecutor],
    classOf[VectorPointerReader],
    classOf[DynamoVectorPointerReader],
    classOf[VectorWritePort],
    classOf[CredentialedVectorWritePort],
    classOf[InMemoryVectorStore],
    classOf[VectorLayout],
    VectorLayout.getClass,
    VectorRunPointers.getClass,
    classOf[VectorLoadLedger],
    classOf[DynamoVectorLoadLedger],
    classOf[VectorIndexSpec]
  )

  test("no runtime type exposes a create, tag or delete operation") {
    RuntimeTypes.foreach { c =>
      val names = c.getMethods.map(_.getName.toLowerCase).toVector.distinct
      val bad = names.filter(n => Forbidden.exists(n.contains))
      assert(bad.isEmpty, s"${c.getName} exposes ${bad.mkString(", ")}")
    }
  }

  test("the index administration port can describe and nothing else") {
    val own =
      classOf[VectorIndexAdmin].getMethods.map(_.getName).toSet.filterNot(Set(
        "equals",
        "hashCode",
        "toString",
        "getClass",
        "notify",
        "notifyAll",
        "wait"
      ))
    assert(own == Set("describe"), own.toString)
  }

  test("the verification entry points of the guard are read-only") {
    val names = VectorIndexGuard.getClass.getMethods.map(_.getName).toSet
    assert(names.contains("verify") && names.contains("verifyAll"))
    assert(!names.contains("verifyOrCreate"))
  }

  // ---- the source scan: a guard that scans nothing must not pass

  private def sourceRoot: Path =
    Vector(
      "modules/storage/src/main/scala/scholarchain/storage/vectors",
      "src/main/scala/scholarchain/storage/vectors"
    )
      .map(Paths.get(_))
      .find(Files.isDirectory(_))
      .getOrElse(fail(s"vector sources not found from ${Paths.get("").toAbsolutePath}"))

  private def codeLines: Vector[(String, Int, String)] =
    val stream = Files.list(sourceRoot)
    val files =
      try
        stream.iterator().asScala.filter(_.toString.endsWith(".scala")).toVector.sortBy(_.toString)
      finally stream.close()
    files.flatMap { f =>
      Files.readAllLines(f).asScala.toVector.zipWithIndex.collect {
        case (line, i) if !isComment(line) => (f.getFileName.toString, i + 1, line)
      }
    }

  private def isComment(line: String): Boolean =
    val t = line.trim
    t.startsWith("*") || t.startsWith("//") || t.startsWith("/**") || t.startsWith("/*")

  test("no source line of the vectors package defines or calls a create operation") {
    val lines = codeLines
    assert(lines.size > 1500, s"only ${lines.size} code lines scanned")
    val patterns = Vector(
      "\\bdef\\s+\\w*[Cc]reate\\w*".r,
      "\\bmayCreate\\b".r,
      "\\bcreateIfAbsent\\b".r,
      "\\bverifyOrCreate\\b".r,
      "\\bcreateIndex\\b".r,
      "CreateIndexRequest".r,
      "software\\.amazon".r
    )
    val hits =
      for
        (file, n, line) <- lines
        p <- patterns
        if p.findFirstIn(line).isDefined
      yield s"$file:$n: ${line.trim}"
    assert(hits.isEmpty, hits.mkString("\n"))
  }
