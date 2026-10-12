package scholarchain.er.features

/** Deterministic string and set similarities, each in [0, 1]. Part of `er-features-v1`. */
object Similarity:

  /** Jaro-Winkler similarity (standard prefix scale 0.1, prefix length at most 4). Two empty
    * strings give 1.0; one empty string gives 0.0.
    */
  def jaroWinkler(a: String, b: String): Double =
    if a == b then 1.0
    else if a.isEmpty || b.isEmpty then 0.0
    else
      val window = math.max(0, math.max(a.length, b.length) / 2 - 1)
      val aMatch = new Array[Boolean](a.length)
      val bMatch = new Array[Boolean](b.length)
      var matches = 0
      var i = 0
      while i < a.length do
        val lo = math.max(0, i - window)
        val hi = math.min(b.length - 1, i + window)
        var j = lo
        var found = false
        while !found && j <= hi do
          if !bMatch(j) && a.charAt(i) == b.charAt(j) then
            aMatch(i) = true
            bMatch(j) = true
            matches += 1
            found = true
          j += 1
        i += 1
      if matches == 0 then 0.0
      else
        var transpositions = 0
        var k = 0
        i = 0
        while i < a.length do
          if aMatch(i) then
            while !bMatch(k) do k += 1
            if a.charAt(i) != b.charAt(k) then transpositions += 1
            k += 1
          i += 1
        val m = matches.toDouble
        val jaro = (m / a.length + m / b.length + (m - transpositions / 2.0) / m) / 3.0
        val prefix = a.zip(b).take(4).takeWhile((x, y) => x == y).size
        jaro + prefix * 0.1 * (1.0 - jaro)

  /** 1 - Levenshtein distance / max length. Inputs longer than `maxLen` are truncated (bounded
    * work: O(maxLen^2)).
    */
  def levenshteinRatio(a0: String, b0: String, maxLen: Int = 512): Double =
    val a = a0.take(maxLen)
    val b = b0.take(maxLen)
    if a == b then 1.0
    else if a.isEmpty || b.isEmpty then 0.0
    else
      var prev = Array.tabulate(b.length + 1)(identity)
      var cur = new Array[Int](b.length + 1)
      var i = 1
      while i <= a.length do
        cur(0) = i
        var j = 1
        while j <= b.length do
          val cost = if a.charAt(i - 1) == b.charAt(j - 1) then 0 else 1
          cur(j) = math.min(math.min(cur(j - 1) + 1, prev(j) + 1), prev(j - 1) + cost)
          j += 1
        val t = prev
        prev = cur
        cur = t
        i += 1
      1.0 - prev(b.length).toDouble / math.max(a.length, b.length)

  /** Jaccard similarity of two sets; None when both are empty (not comparable). */
  def jaccard[A](a: Set[A], b: Set[A]): Option[Double] =
    val u = a.union(b)
    Option.when(u.nonEmpty)(a.intersect(b).size.toDouble / u.size)

  /** Abbreviation-aware containment of token lists: the share of the smaller list's tokens that
    * equal, or are a prefix of, a distinct token of the other list (greedy, in order). None when
    * either list is empty.
    */
  def abbreviationContainment(a: Vector[String], b: Vector[String]): Option[Double] =
    if a.isEmpty || b.isEmpty then None
    else
      val (small, large) = if a.size <= b.size then (a, b) else (b, a)
      val used = scala.collection.mutable.Set.empty[Int]
      val hits = small.count { t =>
        large.indices.find(i =>
          !used(i) && (large(i) == t || large(i).startsWith(t) || t.startsWith(large(i)))
        ) match
          case Some(i) => used += i; true
          case None => false
      }
      Some(hits.toDouble / small.size)
