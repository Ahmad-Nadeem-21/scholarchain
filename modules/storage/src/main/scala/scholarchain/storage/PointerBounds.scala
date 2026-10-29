package scholarchain.storage

import scholarchain.core.model.YearWindow
import scholarchain.core.validation.Checks

/** The bounds of a current-run pointer's generation and window set, in one place that both the
  * graph side (`RunPointer`) and the ledger side (`PointerSnapshot`) use. It imports no graph or
  * DynamoDB type, so the DynamoDB package can read a pointer snapshot as strictly as the graph
  * reads a pointer without depending on the graph package (D-35 n3).
  */
object PointerBounds:
  /** The most windows a pointer holds. It equals the decoder's metric-window cap; a test pins the
    * two together.
    */
  val MaxWindows: Int = 32

  /** The largest generation. The stored number is a JSON/Neptune number that the read side parses
    * as a whole number below 9.0e15, so the counter stops there instead of losing precision.
    */
  val MaxGeneration: Long = 8999999999999999L

  private val Key = "^([0-9]{4})-([0-9]{4})$".r

  /** What is wrong with a generation; empty when it is within 1..[[MaxGeneration]]. */
  def generationProblems(generation: Long): Vector[String] =
    if generation < 1 || generation > MaxGeneration then
      Vector(s"generation $generation is outside 1..$MaxGeneration")
    else Vector.empty

  /** What is wrong with a window set: a key that is not a valid window (at most three are named), a
    * set that is not sorted and without duplicates, or one over [[MaxWindows]].
    */
  def windowProblems(windows: Vector[String]): Vector[String] =
    val bad = windows.filterNot {
      case Key(s, e) => Checks.window("window", YearWindow(s.toInt, e.toInt)).isEmpty
      case _ => false
    }
    val keys = bad.take(3).map(w =>
      s"window ${scholarchain.storage.s3.ObjectStoreRules.show(String.valueOf(w).take(32))} is not a window key"
    )
    val order =
      if bad.isEmpty && windows != windows.distinct.sorted then
        Vector("windows must be sorted and without duplicates")
      else Vector.empty
    val size =
      if windows.size > MaxWindows then
        Vector(s"${windows.size} windows, over the limit of $MaxWindows")
      else Vector.empty
    keys ++ order ++ size
