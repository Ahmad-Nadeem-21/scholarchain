package scholarchain.storage.vectors

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

import scala.collection.mutable
import scala.util.control.NonFatal

/** One venue/topic theme of the priority policy: a name and lower-case substrings. */
final case class PriorityTheme(name: String, substrings: Vector[String])

/** One bucket of the selection mix: how many keys at most, and the score they carry in the file
  * order (higher first).
  */
final case class PriorityBucket(name: String, quota: Int, score: Int)

/** The versioned priority-selection policy: a data resource of this module, not code (D-09).
  *
  * @param version
  *   the policy version, written into every keys file header
  * @param cap
  *   the most keys a file holds (the final cut, after the hold-out and the buckets)
  * @param buckets
  *   the six buckets in selection order: `profile-theme`, `bridge`, `non-accepted`, `community`,
  *   `paper`, `topic-path`
  * @param themes
  *   the venue/topic allowlist, as case-insensitive substrings
  */
final case class PriorityPolicy(
    version: String,
    cap: Int,
    buckets: Vector[PriorityBucket],
    themes: Vector[PriorityTheme]
):
  def bucket(name: String): PriorityBucket = buckets.find(_.name == name).get

object PriorityPolicy:
  val ResourcePath: String = "/scholarchain/storage/priority-keys-policy-v1.json"

  /** The largest cap a policy may set: the bound of a keys file. */
  val MaxCap: Int = KeyAllowlist.MaxKeys

  val BucketNames: Vector[String] =
    Vector("profile-theme", "bridge", "non-accepted", "community", "paper", "topic-path")

  private val Version = "^[a-z0-9][a-z0-9.-]{0,63}$".r
  private val ThemeName = "^[a-z0-9][a-z0-9-]{0,39}$".r

  /** The policy shipped with this module and the SHA-256 (hex) of its bytes. */
  def load(): Either[String, (PriorityPolicy, String)] =
    val in = classOf[PriorityPolicy].getResourceAsStream(ResourcePath)
    if in == null then Left("the priority policy resource is missing")
    else
      val bytes =
        try in.readAllBytes()
        finally in.close()
      parse(bytes).map(p => (p, sha256Hex(bytes)))

  def parse(bytes: Array[Byte]): Either[String, PriorityPolicy] =
    try
      val o = ujson.read(bytes).obj
      def whole(v: ujson.Value, lo: Int, hi: Int): Option[Int] = v match
        case ujson.Num(d) if d == math.floor(d) && d >= lo && d <= hi => Some(d.toInt)
        case _ => None
      def text(v: ujson.Value): Option[String] = v match
        case ujson.Str(s) => Some(s)
        case _ => None
      val bad = Left("the priority policy is not valid")
      if o.keys.toSet != Set("policyVersion", "cap", "buckets", "themes") then bad
      else
        val version = text(o("policyVersion")).filter(Version.matches)
        val cap = whole(o("cap"), 1, MaxCap)
        val buckets = o("buckets").arr.toVector.map { b =>
          val m = b.obj
          for
            n <- m.get("name").flatMap(text)
            q <- m.get("quota").flatMap(whole(_, 0, MaxCap))
            s <- m.get("score").flatMap(whole(_, 0, 1000000))
            if m.keys.toSet == Set("name", "quota", "score")
          yield PriorityBucket(n, q, s)
        }
        val themes = o("themes").arr.toVector.map { t =>
          val m = t.obj
          for
            n <- m.get("name").flatMap(text).filter(ThemeName.matches)
            subs = m.get("substrings").map(_.arr.toVector.flatMap(text)).getOrElse(Vector.empty)
            if m.keys.toSet == Set("name", "substrings") && subs.nonEmpty && subs.size <= 50 &&
              subs.size == m("substrings").arr.size && subs.distinct.size == subs.size &&
              subs.forall(s =>
                s.nonEmpty && s.length <= 64 && s == s.toLowerCase(Locale.ROOT) &&
                  s.forall(c => c >= ' ' && c <= '~')
              )
          yield PriorityTheme(n, subs)
        }
        val ok =
          version.isDefined && cap.isDefined && buckets.forall(_.isDefined) &&
            buckets.flatten.map(_.name) == BucketNames && themes.nonEmpty && themes.size <= 16 &&
            themes.forall(_.isDefined) && themes.flatten.map(_.name).distinct.size == themes.size
        if ok then Right(PriorityPolicy(version.get, cap.get, buckets.flatten, themes.flatten))
        else bad
    catch case NonFatal(_) => Left("the priority policy is not valid JSON")

  def sha256Hex(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString

/** What the selection reads from the text of a researcher-profile summary (Spark's fixed template,
  * `Summaries.scala`).
  *
  * The text mixes template prose with untrusted source text (names, venues, topics), which Spark
  * writes ONLY as `source_<field>="<JSON string>"`. So the parser first cuts every such literal out
  * of the text, then reads the metrics from what is left, and each metric must occur exactly once:
  * a name that imitates a metric stays inside its literal and is never read, and a text with a
  * repeated or missing metric is refused. Venue and topic names are decoded from their literals and
  * used only for the substring match. Nothing in the text is ever treated as an instruction.
  */
final case class ProfileFacts(
    distinctCoauthors: Long,
    weightedDegree: BigDecimal,
    maxTeam: Long,
    bridge: Option[(BigDecimal, Long)],
    identityStatus: String,
    mentions: Long,
    venuesAndTopics: Vector[String]
):
  def accepted: Boolean = identityStatus.equalsIgnoreCase("ACCEPTED")

object ProfileText:
  private val Literal = "source_([a-z]+)=(\"(?:[^\"\\\\]|\\\\.)*\")".r
  private val Coauthors = "Distinct coauthors \\(C\\): ([0-9]{1,15})\\.".r
  private val Team = "Maximum coauthors on one paper \\(M\\): ([0-9]{1,15}),".r
  private val Weighted = "Weighted degree \\(W\\): ([0-9]{1,15}\\.[0-9]{3})\\.".r
  private val Bridge =
    "Bridge measure [^:]{1,64}: ([0-9]{1,15}\\.[0-9]{3}); coauthors in ([0-9]{1,15}) other communities\\.".r
  private val NoBridge = "Bridge measure: not defined".r
  private val Identity =
    "Identity status: ([A-Za-z_]{1,48}), from ([0-9]{1,15}) author mention\\(s\\)\\.".r

  /** `None` for a text that does not follow the template exactly once per metric. */
  def parse(text: String): Option[ProfileFacts] =
    if text == null || !text.startsWith("Researcher profile.") then None
    else
      val names = Vector.newBuilder[String]
      var ok = true
      Literal.findAllMatchIn(text).foreach { m =>
        if m.group(1) == "venue" || m.group(1) == "topic" then
          try
            ujson.read(m.group(2)) match
              case ujson.Str(s) => names += s
              case _ => ok = false
          catch case NonFatal(_) => ok = false
      }
      val prose = Literal.replaceAllIn(text, "<literal>")
      def once[A](found: Vector[A]): Option[A] = if found.size == 1 then Some(found.head) else None
      val c = once(Coauthors.findAllMatchIn(prose).map(m => m.group(1).toLong).toVector)
      val team = once(Team.findAllMatchIn(prose).map(m => m.group(1).toLong).toVector)
      val w = once(Weighted.findAllMatchIn(prose).map(m => BigDecimal(m.group(1))).toVector)
      val id = once(
        Identity.findAllMatchIn(prose).map(m => (m.group(1), m.group(2).toLong)).toVector
      )
      val bridges = Bridge.findAllMatchIn(prose).map(m =>
        (BigDecimal(m.group(1)), m.group(2).toLong)
      ).toVector
      val none = NoBridge.findAllMatchIn(prose).size
      // exactly one of the two bridge forms, once
      val bridge: Option[Option[(BigDecimal, Long)]] =
        if bridges.size == 1 && none == 0 then Some(Some(bridges.head))
        else if bridges.isEmpty && none == 1 then Some(None)
        else None
      for
        _ <- Option.when(ok)(())
        cv <- c
        tv <- team
        wv <- w
        iv <- id
        bv <- bridge
      yield ProfileFacts(cv, wv, tv, bv, iv._1, iv._2, names.result())

/** One selected key. */
final case class PriorityEntry(key: String, documentType: String, bucket: String, score: Int)

/** The result of one selection run: the keys in file order and the counts the header reports.
  *
  * @param themeMatches
  *   per theme, the candidate (not held-out) profiles that match it; a profile can match several
  * @param bucketCounts
  *   per bucket, the keys it contributed (a key counts for the first bucket that took it)
  * @param typeCounts
  *   per document type, the keys in the final file (all five types, zero included)
  * @param heldOut
  *   records of the run that the hold-out removed from the candidates, and per document type
  * @param unparsedProfiles
  *   candidate profiles whose text did not follow the template; they are never selected
  * @param truncatedByCap
  *   keys the cap cut off the end of the ordered list
  */
final case class PriorityResult(
    entries: Vector[PriorityEntry],
    themeMatches: Vector[(String, Int)],
    bucketCounts: Vector[(String, Int)],
    typeCounts: Vector[(String, Int)],
    heldOut: Int,
    heldOutByType: Vector[(String, Int)],
    unparsedProfiles: Int,
    truncatedByCap: Int
)

/** The pure, deterministic selection of the S1 priority keys (D-09; policy
  * `priority-keys-policy-v1`). Same records and same policy give the same result, byte for byte.
  *
  * Steps, in order:
  *   1. HOLD-OUT FIRST: records with `RecordSelection.inHoldout(key, modulus)` are removed from
  *      every candidate list before any ranking or cut, so the cap is filled from keys the loader
  *      will actually embed.
  *   2. `profile-theme`: researcher profiles whose venues or topics contain a theme substring,
  *      ranked by C desc, W desc, M desc, key asc; the first `quota`. A thin theme is not padded.
  *   3. `bridge`: other profiles with a defined bridge measure, by score desc, communities desc,
  *      key asc. 4. `non-accepted`: other profiles whose identity status is not ACCEPTED, by
  *      mentions desc, key asc (they are selected as they are, never resolved).
  *   5. Closure from the profiles chosen in 2-4, through their `evidenceIds`: `community` documents
  *      named in them (by references desc, key asc); `paper` documents that list a chosen
  *      researcher (by chosen authors desc, key asc); `topic-path` documents, topics named in them
  *      and collaboration paths through a chosen researcher (by references desc, type, key asc).
  *   6. The union, ordered by score desc then key asc, cut at the cap.
  */
object PrioritySelector:
  private val Types =
    Vector("researcher-profile", "community", "paper", "collaboration-path", "topic")

  def select(
      records: Vector[SummaryRecord],
      policy: PriorityPolicy,
      modulus: Int
  ): PriorityResult =
    val (held, open) = records.partition(r => RecordSelection.inHoldout(r.vectorKey, modulus))
    val heldByType = held.groupBy(_.documentType).view.mapValues(_.size).toMap

    val parsed = open.filter(_.documentType == "researcher-profile").map(r =>
      (r, ProfileText.parse(r.text))
    )
    val profiles: Vector[(SummaryRecord, ProfileFacts)] =
      parsed.collect { case (r, Some(f)) => (r, f) }
    val unparsed = parsed.count(_._2.isEmpty)

    val chosen = mutable.LinkedHashMap.empty[String, PriorityEntry]
    val counts = mutable.LinkedHashMap.from(PriorityPolicy.BucketNames.map(_ -> 0))
    def take(name: String, ranked: Iterable[SummaryRecord]): Unit =
      val b = policy.bucket(name)
      val it = ranked.iterator
      var n = 0
      while n < b.quota && it.hasNext do
        val r = it.next()
        if !chosen.contains(r.vectorKey) then
          chosen(r.vectorKey) = PriorityEntry(r.vectorKey, r.documentType, name, b.score)
          counts(name) = counts(name) + 1
          n += 1

    // themes: which candidate profiles match, and how many per theme
    def matched(f: ProfileFacts): Vector[PriorityTheme] =
      val names = f.venuesAndTopics.map(_.toLowerCase(Locale.ROOT))
      policy.themes.filter(t => t.substrings.exists(s => names.exists(_.contains(s))))
    val withThemes = profiles.map((r, f) => (r, f, matched(f)))
    val themeMatches = policy.themes.map(t => t.name -> withThemes.count(_._3.contains(t)))

    take(
      "profile-theme",
      withThemes.filter(_._3.nonEmpty).sortBy((r, f, _) =>
        (-f.distinctCoauthors, -f.weightedDegree, -f.maxTeam, r.vectorKey)
      ).map(_._1)
    )
    take(
      "bridge",
      profiles.filter(_._2.bridge.isDefined).sortBy((r, f) =>
        (-f.bridge.get._1, -f.bridge.get._2, r.vectorKey)
      ).map(_._1)
    )
    take(
      "non-accepted",
      profiles.filter(!_._2.accepted).sortBy((r, f) => (-f.mentions, r.vectorKey)).map(_._1)
    )

    // closure through the evidence ids of the profiles chosen above
    val chosenProfiles = profiles.filter((r, _) => chosen.contains(r.vectorKey)).map(_._1)
    val researchers = chosenProfiles.map(_.entityId).toSet
    val refs = mutable.Map.empty[String, Int]
    chosenProfiles.foreach(_.evidenceIds.distinct.foreach(e => refs(e) = refs.getOrElse(e, 0) + 1))
    def authors(r: SummaryRecord): Int = r.evidenceIds.distinct.count(researchers.contains)
    def named(r: SummaryRecord): Int = refs.getOrElse(r.entityId, 0)

    take(
      "community",
      open.filter(r => r.documentType == "community" && named(r) > 0).sortBy(r =>
        (-named(r), r.vectorKey)
      )
    )
    take(
      "paper",
      open.filter(r => r.documentType == "paper" && authors(r) > 0).sortBy(r =>
        (-authors(r), r.vectorKey)
      )
    )
    take(
      "topic-path",
      open.filter(r =>
        (r.documentType == "topic" && named(r) > 0) ||
          (r.documentType == "collaboration-path" && authors(r) > 0)
      ).sortBy(r =>
        (-(if r.documentType == "topic" then named(r) else authors(r)), r.documentType, r.vectorKey)
      )
    )

    val ordered = chosen.values.toVector.sortBy(e => (-e.score, e.key))
    val kept = ordered.take(policy.cap)
    val byType = kept.groupBy(_.documentType).view.mapValues(_.size).toMap
    PriorityResult(
      kept,
      themeMatches,
      counts.toVector,
      Types.map(t => t -> byType.getOrElse(t, 0)),
      held.size,
      Types.map(t => t -> heldByType.getOrElse(t, 0)),
      unparsed,
      ordered.size - kept.size
    )

/** The facts a keys file header states about the run it was made from. */
final case class PriorityHeader(
    runId: String,
    snapshotId: String,
    tablePath: String,
    tableSha256: String,
    policySha256: String,
    modulus: Int,
    recordsRead: Int,
    decodeRejects: Int
)

/** The keys file: `#` header lines (ignored by [[KeyAllowlist]]) then one vector key per line. */
object PriorityFile:
  val Format: String = "scholarchain-priority-keys-v1"

  /** The digest of the table as the selection saw it: SHA-256 of the lines
    * `summaryId<TAB>textHash\n` of its accepted records in summaryId order (a content digest,
    * independent of how Spark split the Parquet files).
    */
  def tableSha256(records: Vector[SummaryRecord]): String =
    val body = records.sortBy(_.summaryId).map(r => s"${r.summaryId}\t${r.textHash}\n").mkString
    PriorityPolicy.sha256Hex(body.getBytes(StandardCharsets.UTF_8))

  def render(policy: PriorityPolicy, h: PriorityHeader, r: PriorityResult): String =
    val lines = Vector.newBuilder[String]
    def kv(k: String, v: Any): Unit = lines += s"# $k=$v"
    lines += s"# $Format"
    kv("policyVersion", policy.version)
    kv("policySha256", h.policySha256)
    kv("runId", h.runId)
    kv("snapshotId", h.snapshotId)
    kv("tablePath", h.tablePath)
    kv("tableSha256", h.tableSha256)
    kv("holdoutModulus", h.modulus)
    kv("recordsRead", h.recordsRead)
    kv("decodeRejects", h.decodeRejects)
    kv("selected", r.entries.size)
    kv("cap", policy.cap)
    kv("truncatedByCap", r.truncatedByCap)
    kv("heldOutDropped", r.heldOut)
    r.heldOutByType.foreach((t, n) => kv(s"heldOut.$t", n))
    r.typeCounts.foreach((t, n) => kv(s"count.$t", n))
    r.bucketCounts.foreach((b, n) => kv(s"bucket.$b", n))
    r.themeMatches.foreach((t, n) => kv(s"match.$t", n))
    kv("unparsedProfiles", r.unparsedProfiles)
    r.entries.foreach(e => lines += e.key)
    lines.result().mkString("", "\n", "\n")
