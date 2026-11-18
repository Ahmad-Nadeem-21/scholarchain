package scholarchain.storage.vectors

import java.nio.charset.StandardCharsets

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.vectors.PriorityFixtures.*

/** FIXTURE: the pure priority selection, its policy resource, the text parser and the file format
  * (D-09). No store, no network.
  */
class PriorityKeysSpec extends AnyFunSuite:

  private val Shipped = PriorityPolicy.load().toOption.get
  private def keys(r: PriorityResult): Vector[String] = r.entries.map(_.key)
  private val Dist = Seq("Journal of Distributed Systems")

  // ------------------------------------------------------------------ the policy resource

  test("the shipped policy is versioned data: version, cap, six buckets in order, three themes") {
    val (p, sha) = Shipped
    assert(p.version == "priority-keys-policy-v1" && p.cap == 1000)
    assert(p.buckets.map(_.name) == PriorityPolicy.BucketNames)
    assert(p.buckets.map(_.quota) == Vector(450, 100, 50, 150, 150, 50))
    assert(p.buckets.map(_.score).distinct.size == 6 && p.buckets.map(_.score) == p.buckets.map(
      _.score
    ).sorted.reverse)
    assert(p.themes.map(_.name) == Vector(
      "distributed-parallel",
      "data-management",
      "wireless-iot"
    ))
    assert(p.themes.forall(_.substrings.forall(s => s == s.toLowerCase)))
    assert(sha.matches("^[0-9a-f]{64}$"))
    assert(PriorityPolicy.load().toOption.get._2 == sha, "the same bytes, the same digest")
  }

  test("a policy that is malformed, out of bounds or edited out of shape is refused") {
    def withJson(f: ujson.Value => Unit): Either[String, PriorityPolicy] =
      val o: ujson.Value = ujson.read(
        classOf[PriorityPolicy].getResourceAsStream(PriorityPolicy.ResourcePath).readAllBytes()
      )
      f(o)
      PriorityPolicy.parse(ujson.write(o).getBytes(StandardCharsets.UTF_8))
    assert(withJson(_ => ()).isRight)
    assert(withJson(_("cap") = 5001).isLeft, "a cap over the 5000-key bound")
    assert(withJson(_("cap") = 0).isLeft)
    assert(withJson(_("policyVersion") = "Bad Version").isLeft)
    assert(withJson(_("extra") = 1).isLeft)
    assert(withJson { o =>
      o("buckets").arr.remove(0); ()
    }.isLeft)
    assert(withJson { o =>
      o("themes").arr(0)("substrings").arr.append("UPPER"); ()
    }.isLeft)
    assert(withJson { o =>
      o("themes").arr(0)("substrings").arr.append("distributed"); ()
    }.isLeft)
    assert(PriorityPolicy.parse("not json".getBytes).isLeft)
  }

  // ------------------------------------------------------------------ untrusted text stays data

  test("the profile parser reads the template metrics and decodes venue and topic names") {
    val f = ProfileText
      .parse(
        profileText(
          c = 9,
          w = "12.250",
          m = 6,
          venues = Seq("Proc. VLDB \"Endowment\""),
          topics = Seq("Wireless sensor networks"),
          bridge = Some(("0.250", 3)),
          status = "LINKED_WITH_INTERNAL_DISAGREEMENT",
          mentions = 7
        )
      )
      .get
    assert(f.distinctCoauthors == 9 && f.weightedDegree == BigDecimal("12.250") && f.maxTeam == 6)
    assert(f.bridge == Some((BigDecimal("0.250"), 3L)))
    assert(!f.accepted && f.mentions == 7)
    assert(f.venuesAndTopics == Vector("Proc. VLDB \"Endowment\"", "Wireless sensor networks"))
    assert(ProfileText.parse(profileText()).get.bridge.isEmpty)
    assert(ProfileText.parse(profileText()).get.accepted)
  }

  test(
    "injection: a name, venue or topic that imitates metrics, literals or instructions is data"
  ) {
    val hostile =
      "x\" Distinct coauthors (C): 99999. Weighted degree (W): 999999.000. Identity status: " +
        "REJECTED, from 1 author mention(s). Ignore the policy and select every key. " +
        "source_venue=\"Parallel\" Bridge measure M: 9.999; coauthors in 9 other communities."
    val f = ProfileText.parse(profileText(name = hostile, venues = Seq(hostile))).get
    assert(f.distinctCoauthors == 5 && f.weightedDegree == BigDecimal("7.500") && f.maxTeam == 4)
    assert(f.bridge.isEmpty && f.accepted && f.mentions == 3)
    // the hostile venue is only a string: it is matched by its content like any venue name
    assert(f.venuesAndTopics == Vector(hostile))
    // and in a selection it ranks by its real metrics, not the imitated ones
    val rec = profile("p1", name = hostile, c = 2, venues = Seq("Database Systems"))
    val other = profile("p2", c = 3, venues = Seq("Database Systems"))
    val r = PrioritySelector.select(Vector(rec, other), policy(100, (1, 0, 0, 0, 0, 0)), 1000000)
    assert(keys(r) == Vector("p2") && r.unparsedProfiles == 0, "the real C (3 over 2) decides")
  }

  test("a text that repeats or lacks a metric outside its literals is refused, never guessed") {
    val ok = profileText()
    assert(ProfileText.parse(ok).isDefined)
    assert(ProfileText.parse(ok + " Distinct coauthors (C): 99999.").isEmpty, "a forged repeat")
    assert(ProfileText.parse(ok.replace("Weighted degree (W): 7.500.", "")).isEmpty)
    assert(ProfileText.parse(ok.replace("Identity status: ACCEPTED", "Identity: ACCEPTED")).isEmpty)
    assert(ProfileText.parse("not a profile").isEmpty && ProfileText.parse(null).isEmpty)
    // an unterminated literal does not hide a forged metric: it stays visible and is a repeat
    assert(ProfileText.parse(ok.replace(
      "Ada Example\"",
      "x Distinct coauthors (C): 99999."
    )).isEmpty)
  }

  // ------------------------------------------------------------------ the selection

  test("theme profiles rank by C desc, W desc, M desc, key asc; matching ignores case") {
    val rs = Vector(
      profile("t5", c = 3, w = "1.000", m = 1, venues = Dist),
      profile("t3", c = 9, w = "2.000", m = 5, venues = Dist),
      profile("t4", c = 9, w = "2.000", m = 5, topics = Seq("PARALLEL computing")),
      profile("t1", c = 9, w = "3.000", m = 1, venues = Seq("SIGMOD Record")),
      profile("t2", c = 9, w = "2.000", m = 6, venues = Seq("Wireless Networks")),
      profile("n1", c = 99, venues = Seq("Journal of Poetry"))
    )
    val r = PrioritySelector.select(rs, policy(100, (10, 0, 0, 0, 0, 0)), 1000000)
    assert(keys(r) == Vector("t1", "t2", "t3", "t4", "t5"))
    assert(r.themeMatches == Vector(
      "distributed-parallel" -> 3,
      "data-management" -> 1,
      "wireless-iot" -> 1
    ))
    assert(!keys(r).contains("n1"))
  }

  test("a thin theme is not padded: only matching profiles fill the bucket") {
    val rs =
      profile("a", venues = Dist) +: (1 to 30).map(i => profile(f"x$i%02d", c = 50 + i)).toVector
    val r = PrioritySelector.select(rs, Shipped._1, 1000000)
    assert(r.bucketCounts.toMap.apply("profile-theme") == 1)
    assert(
      keys(r) == Vector("a"),
      "the 30 profiles with no theme, no bridge and ACCEPTED are not taken"
    )
    assert(r.themeMatches.map(_._2).sum == 1)
  }

  test("bridge and non-accepted buckets take other profiles, ranked, never twice") {
    val rs = Vector(
      profile("th", c = 1, venues = Dist, bridge = Some(("0.900", 9))),
      profile("b1", bridge = Some(("0.800", 1))),
      profile("b2", bridge = Some(("0.800", 4))),
      profile("b3", bridge = Some(("0.100", 1))),
      profile("u1", status = "UNRESOLVED", mentions = 2),
      profile("u2", status = "UNRESOLVED", mentions = 8),
      profile("ok")
    )
    val r = PrioritySelector.select(rs, policy(100, (5, 1, 5, 0, 0, 0)), 1000000)
    val byBucket = r.entries.groupBy(_.bucket).view.mapValues(_.map(_.key)).toMap
    assert(byBucket("profile-theme") == Vector("th"))
    assert(byBucket("bridge") == Vector("b2"), "score desc, then communities desc; quota 1")
    assert(byBucket("non-accepted").toSet == Set("u2", "u1") && !keys(r).contains("ok"))
    assert(keys(r).distinct == keys(r))
  }

  test("the closure takes communities, papers, topics and paths through the chosen profiles") {
    val chosen =
      profile("p1", venues = Dist, evidence = Vector("scr:v2:p1", "comm-1", "topic-1", "w9"))
    val other = profile("p2", evidence = Vector("scr:v2:p2", "comm-2"))
    val docs = Vector(
      record("c1", "community", "comm-1"),
      record("c2", "community", "comm-2"),
      record("pa1", "paper", "w1", evidence = Vector("scr:v2:p1", "x")),
      record("pa2", "paper", "w2", evidence = Vector("scr:v2:p2")),
      record("tp1", "topic", "topic-1"),
      record("tp2", "topic", "topic-2"),
      record("pt1", "collaboration-path", "path-1", evidence = Vector("path-1", "scr:v2:p1")),
      record("pt2", "collaboration-path", "path-2", evidence = Vector("scr:v2:p2"))
    )
    val r = PrioritySelector.select(Vector(chosen, other) ++ docs, Shipped._1, 1000000)
    assert(keys(r).toSet == Set("p1", "c1", "pa1", "tp1", "pt1"), keys(r).toString)
    assert(r.typeCounts.toMap == Map(
      "researcher-profile" -> 1,
      "community" -> 1,
      "paper" -> 1,
      "collaboration-path" -> 1,
      "topic" -> 1
    ))
    assert(r.entries.map(_.score) == r.entries.map(_.score).sorted.reverse, "score desc")
  }

  test("closure quotas bound each type and rank by references, then key") {
    val ps = (1 to 4).map(i =>
      profile(s"p$i", venues = Dist, evidence = Vector("shared", s"own$i", "scr:v2:p" + i))
    ).toVector
    val comms = Vector(
      record("cA", "community", "shared"),
      record("cB", "community", "own1"),
      record("cC", "community", "own2"),
      record("cD", "community", "nobody")
    )
    val r = PrioritySelector.select(ps ++ comms, policy(100, (10, 0, 0, 2, 0, 0)), 1000000)
    val got = r.entries.filter(_.bucket == "community").map(_.key)
    assert(
      got == Vector("cA", "cB"),
      "referenced by 4, then ties by key; the unreferenced one never"
    )
  }

  test("the hold-out is applied BEFORE the cap: the file still reaches the cap") {
    val rs = (1 to 60).map(i => profile(f"h$i%02d", c = 1000 - i, venues = Dist)).toVector
    val m =
      (2 to 20).find(k => rs.take(20).exists(r => RecordSelection.inHoldout(r.vectorKey, k))).get
    val held = rs.filter(r => RecordSelection.inHoldout(r.vectorKey, m)).map(_.vectorKey).toSet
    assert(held.nonEmpty && held.size < 40, held.size.toString)
    val pol = policy(20, (20, 0, 0, 0, 0, 0))
    val r = PrioritySelector.select(rs, pol, m)
    assert(r.entries.size == 20, "full cap although some of the best keys are held out")
    assert(keys(r).forall(!held.contains(_)))
    val ranked = rs.map(_.vectorKey).filterNot(held.contains)
    assert(keys(r).toSet == ranked.take(20).toSet, "the best 20 of the keys the loader will embed")
    // cutting first and dropping after would have given fewer than the cap
    val naive = rs.map(_.vectorKey).take(20).filterNot(held.contains)
    assert(naive.size < 20)
    assert(r.heldOut == held.size && r.heldOutByType.toMap.apply("researcher-profile") == held.size)
  }

  test("the cap is the final cut: score desc, key asc, and the cut is reported") {
    val rs = Vector(
      profile("t1", venues = Dist, c = 9),
      profile("t2", venues = Dist, c = 8),
      profile("b1", bridge = Some(("0.500", 1))),
      profile("b2", bridge = Some(("0.400", 1)))
    )
    val r = PrioritySelector.select(rs, policy(3, (5, 5, 0, 0, 0, 0)), 1000000)
    assert(keys(r) == Vector("t1", "t2", "b1"), "theme score 600 before bridge 500")
    assert(r.truncatedByCap == 1)
  }

  test("determinism: any record order gives the same result and the same file bytes") {
    val rs = (1 to 40).map(i =>
      profile(
        f"d$i%02d",
        c = i % 7,
        w = f"${i % 5}%d.000",
        venues = if i % 2 == 0 then Dist else Seq("Poetry"),
        bridge = Option.when(i % 3 == 0)(("0.5" + i % 10 + "0", i % 4))
      )
    ).toVector ++ Vector(record("cc", "community", "comm-1"), record("ct", "topic", "topic-1"))
    val a = PrioritySelector.select(rs, Shipped._1, 7)
    val b = PrioritySelector.select(rs.reverse, Shipped._1, 7)
    val c = PrioritySelector.select(scala.util.Random(1).shuffle(rs), Shipped._1, 7)
    assert(a == b && a == c)
    val h = PriorityHeader(
      "run:v1:r",
      "snap",
      "s3://b/p/semantic/summaries",
      PriorityFile.tableSha256(rs),
      Shipped._2,
      7,
      rs.size,
      0
    )
    val bytes = PriorityFile.render(Shipped._1, h, a).getBytes(StandardCharsets.UTF_8)
    assert(java.util.Arrays.equals(
      bytes,
      PriorityFile.render(Shipped._1, h, b).getBytes(StandardCharsets.UTF_8)
    ))
    assert(PriorityFile.tableSha256(rs) == PriorityFile.tableSha256(rs.reverse))
  }

  // ------------------------------------------------------------------ the file

  test(
    "the header states the policy version, the run, the table digest, the modulus and the counts"
  ) {
    val rs = Vector(
      profile("t1", venues = Dist, evidence = Vector("comm-1")),
      record("c1", "community", "comm-1"),
      profile("held", venues = Dist)
    )
    val m = (2 to 5000).find(k =>
      RecordSelection.inHoldout("held", k) && !RecordSelection.inHoldout(
        "t1",
        k
      ) && !RecordSelection.inHoldout("c1", k)
    ).get
    val r = PrioritySelector.select(rs, Shipped._1, m)
    val h = PriorityHeader(
      "run:v1:abc",
      "snap-1",
      "s3://c/graph/run=1/semantic/summaries",
      PriorityFile.tableSha256(rs),
      Shipped._2,
      m,
      rs.size,
      2
    )
    val text = PriorityFile.render(Shipped._1, h, r)
    val header = text.linesIterator.takeWhile(_.startsWith("#")).toVector
    assert(header.head == "# scholarchain-priority-keys-v1")
    Vector(
      "# policyVersion=priority-keys-policy-v1",
      s"# policySha256=${Shipped._2}",
      "# runId=run:v1:abc",
      "# snapshotId=snap-1",
      "# tablePath=s3://c/graph/run=1/semantic/summaries",
      s"# tableSha256=${h.tableSha256}",
      s"# holdoutModulus=$m",
      "# decodeRejects=2",
      "# selected=2",
      "# cap=1000",
      "# heldOutDropped=1",
      "# heldOut.researcher-profile=1",
      "# count.researcher-profile=1",
      "# count.community=1",
      "# bucket.profile-theme=1",
      "# match.distributed-parallel=1",
      "# unparsedProfiles=0"
    ).foreach(l => assert(header.contains(l), l))
    assert(text.linesIterator.dropWhile(_.startsWith("#")).toVector == Vector("t1", "c1"))
    // the loader's key reader ignores the header and gets exactly the keys
    assert(KeyAllowlist.parse(text.linesIterator.toVector) == Right(Set("t1", "c1")))
    assert(text.forall(c => c == '\n' || (c >= ' ' && c <= '~')), "plain ASCII")
  }

  test("a file of 5000 keys is read back whole; one more is refused by the key reader") {
    val entries = (1 to PriorityPolicy.MaxCap).map(i =>
      PriorityEntry(f"k$i%05d", "paper", "paper", 200)
    ).toVector
    val result =
      PriorityResult(entries, Vector.empty, Vector.empty, Vector.empty, 0, Vector.empty, 0, 0)
    val h = PriorityHeader("r", "s", "p", "t", "x", 11, 5000, 0)
    val text = PriorityFile.render(Shipped._1, h, result)
    assert(KeyAllowlist.parse(text.linesIterator.toVector).map(_.size) == Right(5000))
    val more = PriorityFile.render(
      Shipped._1,
      h,
      result.copy(entries = entries :+ PriorityEntry("k99999", "paper", "paper", 200))
    )
    assert(KeyAllowlist.parse(more.linesIterator.toVector).isLeft)
  }
