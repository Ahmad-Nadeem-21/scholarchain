package scholarchain.storage.vectors

/** FIXTURE builders for the priority-keys tests: texts in the shape Spark's `Summaries.scala`
  * writes (fixed template prose, untrusted names only inside `source_<field>="<JSON>"`), and
  * records around them.
  */
object PriorityFixtures:

  /** A source literal exactly as Spark writes it: `source_<field>=<JSON string>`. */
  def lit(field: String, value: String): String = s"source_$field=" + ujson.write(ujson.Str(value))

  private def listed(field: String, names: Seq[String]): String =
    if names.isEmpty then "none"
    else names.map(n => s"${lit(field, n)} (3 works)").mkString("; ")

  /** A researcher-profile text. Every metric appears once, outside any literal. */
  def profileText(
      name: String = "Ada Example",
      researcherId: String = "scr:v2:r1",
      c: Long = 5,
      w: String = "7.500",
      m: Long = 4,
      venues: Seq[String] = Seq.empty,
      topics: Seq[String] = Seq.empty,
      bridge: Option[(String, Long)] = None,
      status: String = "ACCEPTED",
      mentions: Long = 3
  ): String =
    val bridgeText = bridge match
      case Some((score, other)) =>
        s"Bridge measure SAMPLED_BETWEENNESS: $score; coauthors in $other other communities."
      case None => "Bridge measure: not defined (no coauthor edges in this window)."
    Vector(
      s"Researcher profile. Name: ${lit("name", name)}. Researcher ID: $researcherId.",
      "Window: 2015-2018 (inclusive; works without a year are not counted).",
      s"Publications (P): 12. Distinct coauthors (C): $c. Coauthor occurrences (T): 9. " +
        s"Average coauthors per paper (A): 2.100. Maximum coauthors on one paper (M): $m, on 2 " +
        s"work(s) including w1, w2. Weighted degree (W): $w.",
      "Connected component comp-1 of size 3. Community comm-1 of size 3. Coreness: 2.",
      bridgeText,
      "Top coauthors by joint publications: none.",
      s"Frequent venues: ${listed("venue", venues)}.",
      s"Frequent topics: ${listed("topic", topics)}.",
      s"Identity status: $status, from $mentions author mention(s)."
    ).mkString(" ")

  def record(
      key: String,
      documentType: String = "researcher-profile",
      entityId: String = "",
      text: String = "",
      evidence: Vector[String] = Vector.empty
  ): SummaryRecord =
    SummaryRecord(
      summaryId = key,
      indexType = VectorIndexType.forDocumentType(documentType).toOption.get,
      entityId = if entityId.isEmpty then s"entity-$key" else entityId,
      windowKey = Option.when(VectorIndexType.forDocumentType(documentType).toOption.exists(
        VectorIndexType.isWindowed
      ))("2015-2018"),
      text = text,
      textHash = "sha256:" + "0" * 64,
      evidenceIds = evidence,
      sourceVersion = "src#all-years",
      metricVersion = "m1",
      runId = "run:v1:test",
      snapshotId = "snap-test"
    )

  /** A profile record whose text carries the given facts; its entity ID is `scr:v2:<key>`. */
  def profile(
      key: String,
      c: Long = 5,
      w: String = "7.500",
      m: Long = 4,
      venues: Seq[String] = Seq.empty,
      topics: Seq[String] = Seq.empty,
      bridge: Option[(String, Long)] = None,
      status: String = "ACCEPTED",
      mentions: Long = 3,
      evidence: Vector[String] = Vector.empty,
      name: String = "Ada Example"
  ): SummaryRecord =
    val id = s"scr:v2:$key"
    record(
      key,
      "researcher-profile",
      id,
      profileText(name, id, c, w, m, venues, topics, bridge, status, mentions),
      evidence
    )

  /** A test policy with its own quotas (in bucket order) and cap, over the shipped themes. */
  def policy(
      cap: Int,
      quotas: (Int, Int, Int, Int, Int, Int)
  ): PriorityPolicy =
    val shipped = PriorityPolicy.load().toOption.get._1
    val q = quotas.toList
    PriorityPolicy(
      shipped.version,
      cap,
      shipped.buckets.zip(q).map((b, n) => b.copy(quota = n)),
      shipped.themes
    )
