package scholarchain.rag.embedding

import java.io.File
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.rag.retrieval.SemanticRetriever

/** The similarity fake must not be reachable from production wiring (Phase 8 backlog m1). It lives
  * in the test source set; this spec finds the compiled main output of rag (the code source of a
  * main class) and fails if a class of that name is in it. A fake detector can do the same: look
  * for `HashingTextEmbedder` in the main classes directory or jar.
  */
class HashingEmbedderFenceSpec extends AnyFunSuite:

  private def location(c: Class[?]): File =
    new File(c.getProtectionDomain.getCodeSource.getLocation.toURI)

  test("the main output of rag has no HashingTextEmbedder class") {
    val main = location(classOf[SemanticRetriever])
    val test = location(classOf[HashingTextEmbedder])
    assert(main != test, s"main and test output are both $main")
    if main.isDirectory then
      val found = Files.walk(main.toPath).toArray.toVector.map(_.asInstanceOf[Path])
        .filter { f =>
          val n = f.getFileName.toString
          n.startsWith("HashingTextEmbedder") && n.endsWith(".class")
        }
      assert(found.isEmpty, found.toString)
    else
      val jar = new java.util.jar.JarFile(main)
      try
        val names = jar.entries().asIterator().asScala.map(_.getName).toVector
        assert(
          !names.exists(n => n.contains("HashingTextEmbedder") && n.endsWith(".class")),
          names.toString
        )
      finally jar.close()
  }

  test("the fake is found where the test sources are compiled") {
    val test = location(classOf[HashingTextEmbedder])
    assert(test.getPath.replace('\\', '/').contains("test-classes") || test.isDirectory)
  }

end HashingEmbedderFenceSpec
