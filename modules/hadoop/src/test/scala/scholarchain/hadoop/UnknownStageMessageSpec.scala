package scholarchain.hadoop

import org.apache.hadoop.conf.Configuration
import org.scalatest.funsuite.AnyFunSuite

/** R-H3 (Phase 11 B3): an unknown CLI stage argument is escaped in the error message, so a line
  * feed in it cannot forge a log line.
  */
class UnknownStageMessageSpec extends AnyFunSuite:

  private def cp(c: Int): String = String(Character.toChars(c))

  test("unknown stage with a line feed is escaped, single-line printable ASCII") {
    val hostile = "bogus" + cp(0x0a) + "INFO forged" + cp(0x0d) + cp(0x00) + cp(0x00e9)
    val e = intercept[IllegalArgumentException](
      HadoopPipeline.run(Configuration(false), Vector(hostile))
    )
    val msg = e.getMessage
    assert(msg.forall(c => c >= 0x20 && c <= 0x7e), msg)
    assert(msg.contains("\"bogus\\u000AINFO forged\\u000D\\u0000\\u00E9\""), msg)
    HadoopPipeline.Stages.foreach(s => assert(msg.contains(s), s))
  }
