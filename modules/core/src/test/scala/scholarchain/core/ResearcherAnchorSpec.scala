package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.*
import scholarchain.core.model.*

/** Phase 6 repair-01 contracts: the scheme-v2 researcher anchor rule (finding M2) and the core
  * component, community, and path IDs (finding m10).
  */
class ResearcherAnchorSpec extends AnyFunSuite:
  import Fixtures.*

  private val Pv = "id-v1"
  // Built from code points, so this source holds no literal non-ASCII space (Phase 7 D-09, m1).
  private val Nbsp = new String(Character.toChars(0xa0)) // U+00A0 NO-BREAK SPACE
  private val EmSpace = new String(Character.toChars(0x2003)) // U+2003 EM SPACE
  private def m(n: Int): String = MentionId.of(w1, n).orFail
  private val ms: Vector[String] = (1 to 6).map(m).toVector
  private val smallestMention: String = ms.reduce((a, b) =>
    if CanonicalOrder.compare(a, b) <= 0 then a else b
  )
  private def key(src: SourceType, raw: String): String =
    ResearcherAnchor.personKey(src, raw).orFail
  private val pell2 = key(SourceType.Dblp, "Pell Ruskin 0002")
  private val pell1 = key(SourceType.Dblp, "Pell Ruskin 0001")
  private val oa = key(SourceType.OpenAlex, "https://openalex.org/a0000000002")
  private val s2 = key(SourceType.SemanticScholar, "900000101")

  // ------------------------------------------------------------ frozen formulas

  test("frozen ID vectors: scr:v2, cmp, cmty, pth formulas are unchanged") {
    assert(
      ResearcherId.anchored(Pv, ResearcherAnchor(AnchorKind.PersonKey, pell2)) ==
        Right("scr:v2:3e64980c1ba152bf738d5f0b79e88f91")
    )
    assert(m(1) == "mnt:v1:f163e9519457fd977d28d46900bd0f29")
    assert(ResearcherId.unlinked(Pv, m(1)) == Right("scr:v2:f9a9801363849e14a4f5beac82933bfd"))
    assert(ComponentId.of(YearWindow(2015, 2026), "graph-v1", r1) ==
      Right("cmp:v1:7e64849a58e7cfc2cf43d48d61fcaa68"))
    assert(CommunityId.of(YearWindow(2015, 2026), "graph-v1", "metrics-v1", r1) ==
      Right("cmty:v1:2b7819c0b966f7475c624f5a062f52b6"))
    assert(PathId.of(YearWindow(2015, 2026), "graph-v1", Vector(r1, r2)) ==
      Right("pth:v1:bdce9f8de377fd7a9611cf2c13cf78d6"))
  }

  test("scr:v2 is Digest.fields over (policy, anchor kind, anchor key) in its own domain") {
    val id = ResearcherId.anchored(Pv, ResearcherAnchor(AnchorKind.PersonKey, pell2)).orFail
    assert(id == "scr:v2:" + Digest.fields(
      "scholarchain/researcher/v2",
      Seq(Pv, "person-key", "dblp-person:Pell Ruskin 0002")
    ))
    assert(ResearcherId.AnchoredDomain == "scholarchain/researcher/v2")
    assert(AnchorKind.values.map(_.wire).toVector == Vector("person-key", "mention"))
  }

  // ------------------------------------------------------------ rules 1-2: eligible keys

  test("person keys: eligible sources map to dblp-person, openalex-author, s2-author") {
    assert(pell2 == "dblp-person:Pell Ruskin 0002")
    assert(oa == "openalex-author:A0000000002")
    assert(s2 == "s2-author:900000101")
    assert(ResearcherAnchor.Precedence == Vector(
      SourceAuthorNamespace.DblpPerson,
      SourceAuthorNamespace.OpenAlex,
      SourceAuthorNamespace.SemanticScholar
    ))
    for s <- Seq(SourceType.Orcid, SourceType.Crossref, SourceType.Scholarchain) do
      assert(ResearcherAnchor.personKey(s, "0000-0000-0000-001X").isLeft, s.wire)
    assert(ResearcherAnchor.personKey(SourceType.OpenAlex, "W123").isLeft)
    assert(ResearcherAnchor.personKey(SourceType.SemanticScholar, "90 01").isLeft)
    assert(ResearcherAnchor.personKey(SourceType.Dblp, "   ").isLeft)
    assert(ResearcherAnchor.personKey(SourceType.Dblp, "Pell\u0000Ruskin").isLeft)
    assert(ResearcherAnchor.personKey(SourceType.Dblp, null).isLeft)
  }

  test("person keys: wire helper is null-safe and agrees with personKey") {
    assert(ResearcherAnchor.personKeyOrNone("dblp", " Pell Ruskin 0002 ") == Some(pell2))
    assert(ResearcherAnchor.personKeyOrNone("semantic_scholar", "900000101") == Some(s2))
    assert(ResearcherAnchor.personKeyOrNone("orcid", "0000-0000-0000-001X").isEmpty)
    assert(ResearcherAnchor.personKeyOrNone("nope", "x").isEmpty)
    assert(ResearcherAnchor.personKeyOrNone(null, "x").isEmpty)
    assert(ResearcherAnchor.personKeyOrNone("dblp", null).isEmpty)
  }

  test("person keys: Unicode NFC and white-space runs normalize; case and homonym number stay") {
    val nfc = key(SourceType.Dblp, "Zoë Ångström-Vœl 0001")
    val nfd = key(SourceType.Dblp, "Zoë Ångström-Vœl 0001")
    val spaced = key(SourceType.Dblp, Nbsp + "Zoë\t" + Nbsp + "Ångström-Vœl  0001" + EmSpace)
    assert(nfc == nfd && nfc == spaced)
    assert(nfc == "dblp-person:Zoë Ångström-Vœl 0001")
    assert(ResearcherAnchor.isPersonKey(nfc))
    assert(SourceAuthorKey.isValid(nfc)) // a normalized anchor key is also a valid profile key
    assert(key(SourceType.Dblp, "pell ruskin 0002") != pell2)
    assert(pell1 != pell2)
    assert(!ResearcherAnchor.isPersonKey("dblp-person:Zoë x")) // not NFC
    assert(!ResearcherAnchor.isPersonKey("dblp-person:a  b"))
    assert(!ResearcherAnchor.isPersonKey("orcid-record:0000-0000-0000-001X"))
    assert(!ResearcherAnchor.isPersonKey("openalex-author:a1"))
    // The same person through NFC and NFD source strings gets one researcher ID.
    assert(ResearcherId.ofCluster(Pv, Vector(nfc), ms.take(2)) ==
      ResearcherId.ofCluster(Pv, Vector(nfd), ms.take(2)))
  }

  // ------------------------------------------------------------ rules 4-5: choice and fallback

  test("single key: a linked cluster anchors on its person key") {
    assert(ResearcherAnchor.choose(Vector(pell2), ms.take(3)) ==
      Right(ResearcherAnchor(AnchorKind.PersonKey, pell2)))
    assert(ResearcherId.ofCluster(Pv, Vector(pell2), ms.take(3)) ==
      ResearcherId.anchored(Pv, ResearcherAnchor(AnchorKind.PersonKey, pell2)))
  }

  test("several keys: namespace precedence, then smallest key; order and duplicates irrelevant") {
    val keys = Vector(s2, oa, pell2, pell1)
    val expected = Right(ResearcherAnchor(AnchorKind.PersonKey, pell1))
    for p <- keys.permutations do assert(ResearcherAnchor.choose(p, ms.reverse) == expected)
    assert(ResearcherAnchor.choose(keys ++ keys, ms ++ ms) == expected)
    assert(ResearcherAnchor.choose(Vector(s2, oa), ms) ==
      Right(ResearcherAnchor(AnchorKind.PersonKey, oa)))
    assert(ResearcherAnchor.choose(Vector(s2), ms) ==
      Right(ResearcherAnchor(AnchorKind.PersonKey, s2)))
    val id = ResearcherId.ofCluster(Pv, keys, ms)
    for p <- keys.permutations do assert(ResearcherId.ofCluster(Pv, p, ms.reverse) == id)
  }

  test("no key: a linked cluster falls back to its smallest mention ID") {
    assert(ResearcherAnchor.choose(Vector.empty, ms.reverse) ==
      Right(ResearcherAnchor.mention(smallestMention)))
    for p <- ms.take(4).permutations do
      assert(ResearcherId.ofCluster(Pv, Nil, p) == ResearcherId.ofCluster(Pv, Nil, ms.take(4)))
  }

  test("an unlinked mention anchors on its own mention ID, whatever key it carries") {
    assert(ResearcherAnchor.choose(Vector(pell2), Vector(m(3))) ==
      Right(ResearcherAnchor.mention(m(3))))
    assert(ResearcherId.ofCluster(Pv, Vector(pell2), Vector(m(3), m(3))) ==
      ResearcherId.unlinked(Pv, m(3)))
    assert(ResearcherId.isOwnSingleton(Pv, m(3), ResearcherId.unlinked(Pv, m(3)).orFail))
    assert(ResearcherId.isOwnSingleton(Pv, m(3), ResearcherId.provisional(Pv, m(3)).orFail))
    assert(!ResearcherId.isOwnSingleton(Pv, m(3), ResearcherId.unlinked(Pv, m(4)).orFail))
  }

  test("a cluster that gains a mention keeps its ID while its anchor is unchanged") {
    val before = ResearcherId.ofCluster(Pv, Vector(pell2), ms.take(3)).orFail
    // a new DBLP mention of the same person, a keyless mention, and a lower-precedence key
    assert(ResearcherId.ofCluster(Pv, Vector(pell2, pell2), ms.take(4)) == Right(before))
    assert(ResearcherId.ofCluster(Pv, Vector(pell2), ms.take(5)) == Right(before))
    assert(ResearcherId.ofCluster(Pv, Vector(pell2, oa, s2), ms) == Right(before))
    // keyless: stable while no smaller mention joins
    val big = ms.filterNot(_ == smallestMention)
    val withSmallest = Vector(smallestMention, big.head)
    assert(ResearcherId.ofCluster(Pv, Nil, withSmallest) ==
      ResearcherId.ofCluster(Pv, Nil, withSmallest ++ big.tail))
    // the v1 scheme changed on every new mention; v2 does not
    assert(ResearcherId.scholarchain(Pv, ms.take(3)) != ResearcherId.scholarchain(Pv, ms.take(4)))
  }

  test("choose rejects bad input instead of guessing") {
    assert(ResearcherAnchor.choose(Vector(pell2), Vector.empty).isLeft)
    assert(ResearcherAnchor.choose(Vector(pell2), Vector("mnt:v1:short", m(1))).isLeft)
    assert(ResearcherAnchor.choose(Vector("Pell Ruskin 0002"), ms).isLeft) // not prefixed
    assert(ResearcherAnchor.choose(Vector("dblp-person: Pell Ruskin 0002"), ms).isLeft)
    assert(ResearcherAnchor.choose(Vector("orcid-record:0000-0000-0000-001X"), ms).isLeft)
    assert(ResearcherId.ofCluster("bad version", Vector(pell2), ms).isLeft)
    assert(ResearcherId.anchored(Pv, ResearcherAnchor(AnchorKind.Mention, pell2)).isLeft)
    assert(ResearcherId.anchored(Pv, ResearcherAnchor(AnchorKind.PersonKey, m(1))).isLeft)
    assert(ResearcherId.unlinked(Pv, "mnt:v1:short").isLeft)
  }

  // ------------------------------------------------------------ rule 3: contested keys

  private def am(n: Int, src: SourceType, sid: Option[String]) = AnchorMention(m(n), src, sid)

  test("a key carried by two linked clusters is contested and anchors neither") {
    val a = Vector(am(1, SourceType.Dblp, Some("Pell Ruskin")), am(2, SourceType.Dblp, None))
    val b = Vector(am(3, SourceType.Dblp, Some(" Pell  Ruskin")), am(4, SourceType.Dblp, None))
    val c = Vector(am(5, SourceType.Dblp, Some("Pell Ruskin"))) // unlinked: does not contest
    assert(ResearcherAnchor.contestedKeys(Vector(a, b, c)) == Set("dblp-person:Pell Ruskin"))
    assert(ResearcherAnchor.contestedKeys(Vector(a, c)).isEmpty)
    val got = ResearcherAnchor.assign(Vector(a, b, c)).orFail
    assert(got.forall(_.kind == AnchorKind.Mention))
    assert(got.distinct.size == 3)
    val alone = ResearcherAnchor.assign(Vector(a, c)).orFail
    assert(alone == Vector(
      ResearcherAnchor(AnchorKind.PersonKey, "dblp-person:Pell Ruskin"),
      ResearcherAnchor.mention(m(5))
    ))
  }

  test("assign: contested key falls through to the next uncontested key; IDs never collide") {
    val a = Vector(
      am(1, SourceType.Dblp, Some("Pell Ruskin")),
      am(2, SourceType.OpenAlex, Some("A0000000002"))
    )
    val b = Vector(am(3, SourceType.Dblp, Some("Pell Ruskin")), am(4, SourceType.Crossref, None))
    val got = ResearcherAnchor.assign(Vector(a, b)).orFail
    assert(got.head == ResearcherAnchor(AnchorKind.PersonKey, oa))
    assert(got(1).kind == AnchorKind.Mention)
    val ids = got.map(ResearcherId.anchored(Pv, _).orFail)
    assert(ids.distinct.size == ids.size)
  }

  test("assign ignores unnormalizable IDs and rejects a mention in two clusters") {
    val a = Vector(
      am(1, SourceType.OpenAlex, Some("not-an-id")),
      am(2, SourceType.Crossref, Some("x"))
    )
    assert(ResearcherAnchor.assign(Vector(a)) == Right(Vector(ResearcherAnchor.mention(
      Seq(m(1), m(2)).reduce((x, y) => if CanonicalOrder.compare(x, y) <= 0 then x else y)
    ))))
    val dup = Vector(am(2, SourceType.Dblp, None), am(6, SourceType.Dblp, None))
    assert(ResearcherAnchor.assign(Vector(a, dup)).isLeft)
  }

  // ------------------------------------------------------------ repair-02 (review-02 m6, m7, m8)

  private val Dblp = SourceType.Dblp
  private def personKeyAnchor(k: String) = ResearcherAnchor(AnchorKind.PersonKey, k)

  // m6: fails if the per-cluster `.distinct` in contestedKeysChecked is removed, because the one
  // cluster below would then count its own key four times and contest it against itself.
  test("one linked cluster whose mentions share one key (also after normalization) anchors on it") {
    val c = Vector(
      am(1, Dblp, Some("Pell Ruskin 0002")),
      am(2, Dblp, Some(" Pell  Ruskin 0002")),
      am(3, Dblp, Some("Pell" + Nbsp + "Ruskin 0002 ")),
      am(4, Dblp, Some("Pell Ruskin 0002"))
    )
    assert(c.flatMap(x => x.sourceAuthorId.map(ResearcherAnchor.personKey(Dblp, _).orFail))
      .forall(_ == pell2))
    assert(ResearcherAnchor.contestedKeys(Vector(c)).isEmpty)
    assert(ResearcherAnchor.contestedKeysChecked(Vector(c)) == Right(Set.empty))
    assert(ResearcherAnchor.assign(Vector(c)) == Right(Vector(personKeyAnchor(pell2))))
    val other = Vector(am(5, Dblp, Some("Alda Quorvane")), am(6, Dblp, Some("Alda  Quorvane")))
    assert(ResearcherAnchor.contestedKeys(Vector(c, other)).isEmpty)
    assert(ResearcherAnchor.assign(Vector(c, other)) == Right(Vector(
      personKeyAnchor(pell2),
      personKeyAnchor("dblp-person:Alda Quorvane")
    )))
    // A second linked cluster with the same key still contests it.
    val rival = Vector(am(7, Dblp, Some("Pell Ruskin 0002")), am(8, Dblp, None))
    assert(ResearcherAnchor.contestedKeys(Vector(c, rival)) == Set(pell2))
  }

  test("assign: cluster order and mention order do not change any cluster's anchor") {
    val a = Vector(am(1, Dblp, Some("Pell Ruskin 0002")), am(2, SourceType.OpenAlex, Some("A2")))
    val b = Vector(
      am(3, Dblp, Some("Pell Ruskin 0002")),
      am(4, SourceType.SemanticScholar, Some("900000101"))
    )
    val c = Vector(am(5, Dblp, Some("Pell Ruskin 0001")), am(6, Dblp, Some(" Pell Ruskin 0001")))
    val d = Vector(am(7, Dblp, Some("Pell Ruskin 0001"))) // unlinked: own mention
    val e = Vector(am(8, Dblp, None), am(9, SourceType.Crossref, None)) // keyless
    val base = Vector(a, b, c, d, e)
    val expected = base.zip(ResearcherAnchor.assign(base).orFail).toMap
    assert(expected(a) == personKeyAnchor("openalex-author:A2")) // pell2 contested by a and b
    assert(expected(b) == personKeyAnchor(s2))
    assert(expected(c) == personKeyAnchor(pell1))
    assert(expected(d) == ResearcherAnchor.mention(m(7)))
    val eSmallest =
      Seq(m(8), m(9)).reduce((x, y) => if CanonicalOrder.compare(x, y) <= 0 then x else y)
    assert(expected(e) == ResearcherAnchor.mention(eSmallest))
    for p <- base.permutations do
      val got = ResearcherAnchor.assign(p).orFail
      assert(p.zip(got).toMap == expected)
      assert(ResearcherAnchor.assign(p.map(_.reverse)) == Right(got))
  }

  // m7: without the UTF-16 check both clusters anchor on keys with identical UTF-8 bytes
  // ("Pell\uD800" encodes as "Pell?"), so they receive the same scr:v2 ID.
  test("a source author ID that is not well-formed UTF-16 is rejected, never replaced") {
    val lone = "Pell\uD800"
    assert(java.util.Arrays.equals(
      lone.getBytes(java.nio.charset.StandardCharsets.UTF_8),
      "Pell?".getBytes(java.nio.charset.StandardCharsets.UTF_8)
    ))
    assert(ResearcherAnchor.normalizeId(SourceAuthorNamespace.DblpPerson, lone).isLeft)
    assert(ResearcherAnchor.personKey(Dblp, lone).isLeft)
    assert(ResearcherAnchor.personKey(Dblp, "\uDC00Pell").isLeft)
    assert(ResearcherAnchor.personKey(Dblp, "Pell \uDC00\uD800").isLeft) // reversed pair
    assert(ResearcherAnchor.personKey(SourceType.SemanticScholar, "9\uD800").isLeft)
    assert(ResearcherAnchor.personKeyOrNone("dblp", lone).isEmpty)
    assert(!ResearcherAnchor.isPersonKey("dblp-person:" + lone))
    assert(ResearcherAnchor.choose(Vector("dblp-person:" + lone), ms.take(2)).isLeft)
    // A well-formed surrogate pair (U+1F600) is an ordinary character and is kept.
    assert(ResearcherAnchor.personKey(Dblp, "Pell 😀") ==
      Right("dblp-person:Pell 😀"))
    assert(ResearcherAnchor.personKey(Dblp, "Pell?") == Right("dblp-person:Pell?"))

    val a = Vector(am(1, Dblp, Some(lone)), am(2, Dblp, None))
    val b = Vector(am(3, Dblp, Some("Pell?")), am(4, Dblp, None))
    assert(ResearcherAnchor.contestedKeys(Vector(a, b)).isEmpty)
    val got = ResearcherAnchor.assign(Vector(a, b)).orFail
    val aSmallest =
      Seq(m(1), m(2)).reduce((x, y) => if CanonicalOrder.compare(x, y) <= 0 then x else y)
    assert(got == Vector(ResearcherAnchor.mention(aSmallest), personKeyAnchor("dblp-person:Pell?")))
    val ids = got.map(ResearcherId.anchored(Pv, _).orFail)
    assert(ids.distinct.size == 2)
    // The malformed key also never contests or anchors when two clusters carry it.
    val a2 = Vector(am(5, Dblp, Some(lone)), am(6, Dblp, None))
    assert(ResearcherAnchor.contestedKeys(Vector(a, a2)).isEmpty)
    assert(ResearcherAnchor.assign(Vector(a, a2)).orFail.forall(_.kind == AnchorKind.Mention))
  }

  // m8
  test("choose: a null collection, mention ID, or key is a clean Left, never dropped") {
    assert(ResearcherAnchor.choose(Vector(pell2), null) ==
      Left("mention ID collection is missing (null)"))
    assert(ResearcherAnchor.choose(null, ms.take(2)) ==
      Left("person key collection is missing (null)"))
    assert(ResearcherAnchor.choose(Vector(pell2), Vector(null, m(1), m(2))) ==
      Left("mention ID is missing (null)"))
    assert(ResearcherAnchor.choose(Vector.empty, Vector[String](null)).isLeft)
    assert(ResearcherAnchor.choose(Vector(null, pell2), ms.take(2)) ==
      Left("person key is missing (null)"))
    assert(ResearcherId.ofCluster(Pv, Vector(pell2), Vector(m(1), null)).isLeft)
    assert(ResearcherAnchor.personKey(
      null,
      "Pell Ruskin 0002"
    ) == Left("source dataset is missing"))
    assert(ResearcherAnchor.normalizeId(null, "Pell Ruskin 0002").isLeft)
  }

  test(
    "assign and contestedKeys: null or malformed mentions are rejected, never an NPE or a drop"
  ) {
    val ok = Vector(am(1, Dblp, Some("Pell Ruskin 0002")), am(2, Dblp, None))
    val tail = am(4, Dblp, None)
    val cases: Seq[(String, Vector[AnchorMention])] = Seq(
      "null source with an ID" -> Vector(AnchorMention(m(3), null, Some("Pell Ruskin 0002")), tail),
      "null source without an ID" -> Vector(AnchorMention(m(3), null, None), tail),
      "null mention" -> Vector[AnchorMention](null, tail),
      "null mention ID" -> Vector(AnchorMention(null, Dblp, Some("Pell Ruskin 0002")), tail),
      "malformed mention ID" -> Vector(AnchorMention("mnt:v1:short", Dblp, None), tail),
      "null sourceAuthorId option" -> Vector(AnchorMention(m(3), Dblp, null), tail),
      "Some(null) sourceAuthorId" -> Vector(AnchorMention(m(3), Dblp, Some(null)), tail),
      "empty cluster" -> Vector.empty[AnchorMention],
      "null cluster" -> null
    )
    for (what, bad) <- cases do
      val checked = ResearcherAnchor.contestedKeysChecked(Vector(ok, bad))
      assert(checked.left.exists(_.startsWith("cluster 1: ")), s"$what: $checked")
      val thrown =
        intercept[IllegalArgumentException](ResearcherAnchor.contestedKeys(Vector(ok, bad)))
      assert(Left(thrown.getMessage) == checked, what)
      assert(ResearcherAnchor.assign(Vector(ok, bad)) == checked.map(_ => Vector.empty), what)
      // A malformed cluster is never treated as a valid singleton or skipped.
      assert(ResearcherAnchor.assign(Vector(bad)).isLeft, what)
    assert(ResearcherAnchor.assign(null).isLeft)
    assert(ResearcherAnchor.contestedKeysChecked(null).isLeft)
    intercept[IllegalArgumentException](ResearcherAnchor.contestedKeys(null))
  }

  test("contestedKeys and choose agree on linked clusters: a repeated mention is one mention") {
    val a = Vector(am(1, Dblp, Some("Pell Ruskin 0002")), am(2, Dblp, None))
    val b = Vector(am(3, Dblp, Some("Pell Ruskin 0002")), am(3, Dblp, Some("Pell Ruskin 0002")))
    assert(ResearcherAnchor.choose(Vector(pell2), Vector(m(3), m(3))) ==
      Right(ResearcherAnchor.mention(m(3))))
    assert(ResearcherAnchor.contestedKeys(Vector(a, b)).isEmpty)
    assert(ResearcherAnchor.assign(Vector(a, b)) ==
      Right(Vector(personKeyAnchor(pell2), ResearcherAnchor.mention(m(3)))))
  }

  // ------------------------------------------------------------ version token and syntax

  test("scr:v2 and scr:v1 never collide and are both syntax-valid") {
    val v2 = ResearcherId.anchored(Pv, ResearcherAnchor(AnchorKind.PersonKey, pell2)).orFail
    val v1 = ResearcherId.scholarchain(Pv, Vector(pell2)).orFail
    assert(v2.startsWith("scr:v2:") && v1.startsWith("scr:v1:"))
    assert(v2.drop(7) != v1.drop(7))
    assert(ResearcherId.isValid(v2) && ResearcherId.isValid(v1))
    assert(ResearcherId.isAnchored(v2) && !ResearcherId.isAnchored(v1))
    assert(ResearcherId.unlinked(Pv, m(1)) != ResearcherId.provisional(Pv, m(1)))
    assert(!ResearcherId.isValid("scr:v2:ABC"))
    assert(!ResearcherId.isValid("scr:v3:" + "0" * 32))
    assert(ResearcherId.isValid("scr:v2:" + "0" * 32))
    assert(ResearcherId.unlinked(Pv, m(1)) != ResearcherId.unlinked("id-v2", m(1)))
  }

  // ------------------------------------------------------------ component, community, path

  private val W = YearWindow(2015, 2026)

  test("component ID: syntax, determinism, seed = smallest member, inputs separate IDs") {
    val id = ComponentId.of(W, "graph-v1", r1).orFail
    assert(ComponentId.isValid(id) && id.startsWith("cmp:v1:"))
    assert(id == "cmp:v1:" + Digest.fields(
      "scholarchain/component/v1",
      Seq("2015", "2026", "graph-v1", r1)
    ))
    assert(ComponentId.of(W, "graph-v1", r1) == Right(id))
    val members = Vector(r5, r1, r2)
    val seed = members.reduce((a, b) => if CanonicalOrder.compare(a, b) <= 0 then a else b)
    for p <- members.permutations do
      assert(ComponentId.ofMembers(W, "graph-v1", p) == ComponentId.of(W, "graph-v1", seed))
    assert(ComponentId.of(YearWindow(2016, 2026), "graph-v1", r1) != Right(id))
    assert(ComponentId.of(W, "graph-v2", r1) != Right(id))
    assert(ComponentId.of(W, "graph-v1", r2) != Right(id))
    assert(ComponentId.of(YearWindow(2027, 2026), "graph-v1", r1).isLeft)
    assert(ComponentId.of(W, "bad version", r1).isLeft)
    assert(ComponentId.of(W, "graph-v1", "s2:900000101").isLeft)
    assert(ComponentId.ofMembers(W, "graph-v1", Nil).isLeft)
    assert(!ComponentId.isValid("cmp:v1:short") && !ComponentId.isValid(null))
  }

  test("community ID: syntax, determinism, metric version is an input") {
    val id = CommunityId.of(W, "graph-v1", "metrics-v1", r1).orFail
    assert(CommunityId.isValid(id) && id.startsWith("cmty:v1:"))
    assert(id == "cmty:v1:" + Digest.fields(
      "scholarchain/community/v1",
      Seq("2015", "2026", "graph-v1", "metrics-v1", r1)
    ))
    assert(CommunityId.of(W, "graph-v1", "metrics-v1", r1) == Right(id))
    assert(CommunityId.of(W, "graph-v1", "metrics-v2", r1) != Right(id))
    assert(CommunityId.of(W, "graph-v2", "metrics-v1", r1) != Right(id))
    assert(CommunityId.of(YearWindow(2015, 2025), "graph-v1", "metrics-v1", r1) != Right(id))
    assert(CommunityId.of(W, "graph-v1", "metrics-v1", r2) != Right(id))
    assert(CommunityId.of(W, "graph-v1", "bad version", r1).isLeft)
    assert(CommunityId.of(W, "graph-v1", "metrics-v1", "nope").isLeft)
    assert(!CommunityId.isValid("cmp:v1:" + "0" * 32))
  }

  test("path ID: syntax, determinism, order matters, simple paths only, no query input") {
    val id = PathId.of(W, "graph-v1", Vector(r1, r5, r2)).orFail
    assert(PathId.isValid(id) && id.startsWith("pth:v1:"))
    assert(id == "pth:v1:" + Digest.fields(
      "scholarchain/path/v1",
      Seq("2015", "2026", "graph-v1", "3", r1, r5, r2)
    ))
    assert(PathId.of(W, "graph-v1", Vector(r1, r5, r2)) == Right(id))
    assert(PathId.of(W, "graph-v1", Vector(r2, r5, r1)) != Right(id))
    assert(PathId.of(W, "graph-v2", Vector(r1, r5, r2)) != Right(id))
    assert(PathId.of(YearWindow(2015, 2020), "graph-v1", Vector(r1, r5, r2)) != Right(id))
    assert(PathId.of(W, "graph-v1", Vector(r1)).exists(PathId.isValid)) // length-0 path
    assert(PathId.of(W, "graph-v1", Vector.empty).isLeft)
    assert(PathId.of(W, "graph-v1", Vector(r1, r2, r1)).isLeft)
    assert(PathId.of(W, "graph-v1", Vector(r1, "x")).isLeft)
    assert(PathId.of(YearWindow(2020, 2019), "graph-v1", Vector(r1)).isLeft)
  }

  test("domain separation: same inputs under different ID kinds or old Spark domains differ") {
    val fs = Seq("2015", "2026", "graph-v1", r1)
    val cmp = ComponentId.of(W, "graph-v1", r1).orFail.drop(7)
    assert(cmp != Digest.fields("scholarchain/path/v1", fs))
    assert(cmp != Digest.fields("scholarchain/spark/component/v1", fs))
    val path1 = PathId.of(W, "graph-v1", Vector(r1)).orFail.drop(7)
    assert(path1 != cmp)
    assert(Set(ComponentId.Domain, CommunityId.Domain, PathId.Domain, ResearcherId.AnchoredDomain)
      .size == 4)
  }
