package scholarchain.tests.support

/** Synthetic ORCID iDs with a correct ISO 7064 MOD 11-2 check character, computed here from the
  * published algorithm (independently of core's implementation). None of them names a real person:
  * they are generated from fixed digit patterns.
  */
object SyntheticOrcids:
  def checkChar(base15: String): Char =
    require(base15.length == 15 && base15.forall(_.isDigit), base15)
    val total = base15.foldLeft(0)((t, c) => (t + c.asDigit) * 2)
    val result = (12 - total % 11) % 11
    if result == 10 then 'X' else ('0' + result).toChar

  def format(digits16: String): String =
    digits16.grouped(4).mkString("-")

  /** A valid iD built from `base15`. */
  def of(base15: String): String = format(base15 + checkChar(base15))

  /** The same iD with its check character replaced by a wrong one. */
  def badCheck(base15: String): String =
    val good = checkChar(base15)
    val wrong = if good == '0' then '1' else '0'
    format(base15 + wrong)

  /** The first `n` valid iDs from `start` (a 15-digit number) upward whose check character is `X`.
    */
  def endingInX(start: Long, n: Int): Vector[String] =
    Iterator.from(0).map(i => f"${start + i}%015d").filter(checkChar(_) == 'X').take(n)
      .map(of).toVector

  /** The first `n` valid iDs from `start` upward whose check character is a digit. */
  def endingInDigit(start: Long, n: Int): Vector[String] =
    Iterator.from(0).map(i => f"${start + i}%015d").filter(checkChar(_) != 'X').take(n)
      .map(of).toVector
