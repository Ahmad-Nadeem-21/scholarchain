package scholarchain.tests.contracts

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.tests.support.MrFixture

/** Human decision 1 on review-13: the redacted SDK cause chain is attached only for the two laptop
  * mains. `FailureRedaction.enableForLaptopMain` may therefore be called from exactly
  * `LocalVectorLoadMain` (storage) and `OfflineRetrievalServiceMain` (services), and from no other
  * main source (never `AwsWiring`, never a runtime service). Everything else keeps "store errors
  * never echo exception text".
  *
  * Comments and the `def` of the function itself are not call sites. Non-vacuity: the scan is shown
  * to find both real call sites and to fire on planted sources.
  */
class LaptopFailureRedactionCallSiteContractSpec extends AnyFunSuite:
  private val Name = "enableForLaptopMain"
  private val repo: Path = MrFixture.repoRoot

  private val Permitted: Set[String] = Set(
    "modules/storage/src/main/scala/scholarchain/storage/cli/LocalVectorLoadMain.scala",
    "modules/services/src/main/scala/scholarchain/services/offline/OfflineRetrievalServiceMain.scala"
  )

  def stripComments(src: String): String =
    src.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("(?m)(^|\\s)//.*$", "$1")

  /** True when comment-stripped code, minus `def enableForLaptopMain`, still names the function. */
  def callsEnable(src: String): Boolean =
    stripComments(src).replaceAll(
      "\\bdef\\s+" + Name + "\\b",
      " "
    ).matches("(?s).*\\b" + Name + "\\b.*")

  private def mainSources: Vector[(String, String)] =
    val modules = repo.resolve("modules")
    val s = Files.walk(modules)
    try
      s.iterator.asScala
        .filter(p =>
          Files.isRegularFile(p) && p.toString.endsWith(".scala") &&
            p.toString.replace('\\', '/').contains("/src/main/")
        )
        .map(p =>
          repo.relativize(p).toString.replace('\\', '/') -> new String(Files.readAllBytes(p), UTF_8)
        )
        .toVector.sortBy(_._1)
    finally s.close()

  test("enableForLaptopMain is called from exactly the two laptop mains and no other main source") {
    val fs = mainSources
    assert(fs.size > 50, s"scan found only ${fs.size} main files")
    val callers = fs.filter((_, s) => callsEnable(s)).map(_._1).toSet
    assert(callers == Permitted, s"callers: $callers; permitted: $Permitted")
  }

  test("AwsWiring.scala and the runtime service entry points never call enableForLaptopMain") {
    val wiring = "modules/services/src/main/scala/scholarchain/services/wiring/AwsWiring.scala"
    val fs = mainSources.toMap
    assert(fs.contains(wiring))
    assert(!callsEnable(fs(wiring)))
    val servicesCallers =
      fs.filter((p, s) => p.startsWith("modules/services/") && callsEnable(s)).keySet
    assert(
      servicesCallers == Set(
        "modules/services/src/main/scala/scholarchain/services/offline/OfflineRetrievalServiceMain.scala"
      ),
      servicesCallers.toString
    )
  }

  test(
    "control: the scan reports a planted call, a planted qualified call, and ignores comments and the def"
  ) {
    assert(callsEnable("object M { FailureRedaction.enableForLaptopMain(register = Seq(a)) }"))
    assert(callsEnable("object M { FailureRedaction\n  .enableForLaptopMain() }"))
    assert(callsEnable(
      "import x.FailureRedaction.enableForLaptopMain\nobject M { enableForLaptopMain() }"
    ))
    assert(!callsEnable("// FailureRedaction.enableForLaptopMain()\nobject M"))
    assert(!callsEnable("/* enableForLaptopMain() */ object M"))
    assert(!callsEnable(
      "object F { def enableForLaptopMain(register: Iterable[String] = Nil): Unit = () }"
    ))
    assert(!callsEnable("object M { val enableForLaptopMainX = 1 }"))
  }
