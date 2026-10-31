package scholarchain.rag.retrieval

import scholarchain.core.modelcall.TextEmbedder
import scholarchain.rag.templates.SummaryTemplate
import scholarchain.rag.templates.SummaryTemplate.DocumentType

/** A small corpus of texts in the `spark-summary-format-v1` grammar (researcher profiles,
  * communities, topics) whose nearest neighbours are known by construction: documents of one
  * research area share their venue and topic names, documents of different areas share none. Every
  * fixture text is checked against the template grammar, so the corpus cannot drift from the golden
  * format. The fixtures are test data only: Spark is the one renderer of real summaries.
  */
object SmokeCorpus:
  private def list(kind: String, items: Seq[String], suffix: String): String =
    if items.isEmpty then "none"
    else items.map(i => s"""source_$kind="$i" ($suffix)""").mkString("; ")

  def profile(id: String, name: String, venues: Seq[String], topics: Seq[String]): String =
    s"""Researcher profile. Name: source_name="$name". Researcher ID: scr:v2:$id. Window: 2020-2021 (inclusive; works without a year are not counted). Publications (P): 4. Distinct coauthors (C): 3. Coauthor occurrences (T): 6. Average coauthors per paper (A): 1.500. Maximum coauthors on one paper (M): 3, on 1 work(s) including dblp:conf/t/W1. Weighted degree (W): 5.000. Connected component cmp:v1:c1 of size 9, the largest in this window. Community com:v1:k1 of size 4. Coreness: 2. Bridge measure participation-coefficient-v1: 0.250; coauthors in 1 other communities. Top coauthors by joint publications: none. Frequent venues: ${list(
        "venue",
        venues,
        "2 works"
      )}. Frequent topics: ${list(
        "topic",
        topics,
        "2 works"
      )}. Identity status: LINKED, from 3 author mention(s)."""

  def community(id: String, members: Seq[String], venues: Seq[String]): String =
    val ms = members.map(m =>
      s"""source_name="$m" (scr:v2:${m.toLowerCase.replace(' ', '-')}, weighted degree 4.000)"""
    )
    s"""Community com:v1:$id in window 2020-2021 (label propagation, deterministic tie-breaking). Members: ${members.size}. Internal coauthor edges: 5 (joint publications 7). Edges to other communities: 2 (joint publications 3). Connected component: cmp:v1:c1. Members with the highest weighted degree: ${ms.mkString(
        "; "
      )}. Frequent venues: ${list("venue", venues, "3 works")}."""

  def topic(id: String, name: String, researchers: Seq[String]): String =
    val rs = researchers.map(r =>
      s"""source_name="$r" (scr:v2:${r.toLowerCase.replace(' ', '-')}, 3 works)"""
    )
    s"""Topic source_topic="$name" (openalex:$id): 12 canonical works. Researchers with the most works on it: ${rs.mkString(
        "; "
      )}."""

  /** id -> (document type, text). */
  val documents: Vector[(String, DocumentType, String)] = Vector(
    (
      "ml-a",
      DocumentType.ResearcherProfile,
      profile(
        "ml-a",
        "Maya Lindqvist",
        Seq("NeurIPS", "ICML"),
        Seq("Deep Learning", "Optimization")
      )
    ),
    (
      "ml-b",
      DocumentType.ResearcherProfile,
      profile("ml-b", "Noor Haddad", Seq("ICML", "ICLR"), Seq("Deep Learning", "Computer Vision"))
    ),
    (
      "ml-c",
      DocumentType.ResearcherProfile,
      profile(
        "ml-c",
        "Omar Castellano",
        Seq("ICLR", "CVPR"),
        Seq("Computer Vision", "Optimization")
      )
    ),
    (
      "db-a",
      DocumentType.ResearcherProfile,
      profile("db-a", "Pia Johansson", Seq("SIGMOD", "VLDB"), Seq("Query Processing", "Indexing"))
    ),
    (
      "db-b",
      DocumentType.ResearcherProfile,
      profile(
        "db-b",
        "Quentin Abara",
        Seq("VLDB", "ICDE"),
        Seq("Query Processing", "Transaction Processing")
      )
    ),
    (
      "sys-a",
      DocumentType.ResearcherProfile,
      profile("sys-a", "Rosa Tanaka", Seq("OSDI", "SOSP"), Seq("Distributed Systems", "Storage"))
    ),
    (
      "sec-a",
      DocumentType.ResearcherProfile,
      profile("sec-a", "Samir Novak", Seq("CCS", "USENIX Security"), Seq("Cryptography", "Privacy"))
    ),
    (
      "blank",
      DocumentType.ResearcherProfile,
      profile("blank", "Tess Brandt", Seq.empty, Seq.empty)
    ),
    (
      "comm-ml",
      DocumentType.Community,
      community("ml", Seq("Maya Lindqvist", "Noor Haddad"), Seq("NeurIPS", "ICML"))
    ),
    (
      "comm-db",
      DocumentType.Community,
      community("db", Seq("Pia Johansson", "Quentin Abara"), Seq("SIGMOD", "VLDB"))
    ),
    (
      "topic-dl",
      DocumentType.Topic,
      topic("T10", "Deep Learning", Seq("Maya Lindqvist", "Noor Haddad"))
    ),
    (
      "topic-qo",
      DocumentType.Topic,
      topic("T20", "Query Processing", Seq("Pia Johansson", "Quentin Abara"))
    ),
    (
      "topic-ds",
      DocumentType.Topic,
      topic("T30", "Distributed Systems", Seq("Rosa Tanaka", "Uma Petrov"))
    )
  )

  val profileIds: Vector[String] =
    documents.collect { case (id, DocumentType.ResearcherProfile, _) => id }

  /** Queries (free text, as a user question would be phrased) with their expectations. */
  val mlQuery =
    "researchers working on Deep Learning and Optimization, publishing at NeurIPS and ICML"
  val dbQuery =
    "researchers working on Query Processing and Indexing, publishing at SIGMOD and VLDB"
  val topicQuery = """Topic source_topic="Deep Learning" (openalex:T10): 12 canonical works."""
  val communityQuery =
    "Community of Maya Lindqvist and Noor Haddad, frequent venues NeurIPS and ICML"

  /** A researcher area the corpus has NO document for: the true neighbour is absent. */
  val marineQuery =
    "researchers working on Marine Biology and Coral Ecology, publishing at Ocean Letters"

  /** The rank of each id in the exact search for `query`, best first. */
  def ranking(
      embedder: TextEmbedder,
      query: String,
      without: Set[String] = Set.empty
  ): Vector[ExactSearch.Hit] =
    val corpus = documents.filterNot(d => without.contains(d._1)).map { (id, _, text) =>
      id -> embedder.embedChecked(text).fold(
        e => throw new IllegalStateException(e.message),
        identity
      )
    }
    val q =
      embedder.embedChecked(query).fold(e => throw new IllegalStateException(e.message), identity)
    ExactSearch.rank(embedder.model, q, corpus)

  /** Every fixture text parses on its document type's grammar. */
  def offGrammar: Vector[String] =
    documents.collect { case (id, t, text) if SummaryTemplate.parse(t, text).isEmpty => id }

  /** Violations of the known-neighbour expectations when `embedder` is used; empty means all hold.
    * The expectations follow from the construction: area-mates share venue and topic names.
    */
  def violations(embedder: TextEmbedder): Vector[String] =
    val out = Vector.newBuilder[String]
    def expect(ok: Boolean, what: String): Unit = if !ok then out += what

    // Q1: among profiles, overlap with the query is ml-a (4 names) > ml-b (2) > ml-c (1) > the rest.
    val ml = ranking(embedder, mlQuery).map(_.id).filter(profileIds.contains)
    expect(ml.take(3) == Vector("ml-a", "ml-b", "ml-c"), s"Q1 profile order: ${ml.take(4)}")
    // Q2: ml-a is not the nearest profile of a database query; the database profiles are.
    val db = ranking(embedder, dbQuery).map(_.id).filter(profileIds.contains)
    expect(db.take(2) == Vector("db-a", "db-b"), s"Q2 profile order: ${db.take(3)}")
    // Q3: a topic-format query finds the topic document first and topic documents before others.
    val tq = ranking(embedder, topicQuery).map(_.id)
    expect(tq.headOption.contains("topic-dl"), s"Q3 first: ${tq.take(3)}")
    expect(tq.take(3).forall(_.startsWith("topic-")), s"Q3 top 3: ${tq.take(3)}")
    // Q4: a community-format query finds the ML community first, and its next hits are ML-area
    // documents (the people and venues it names), never the database community.
    val cq = ranking(embedder, communityQuery).map(_.id)
    expect(cq.headOption.contains("comm-ml"), s"Q4 first: ${cq.take(3)}")
    expect(
      cq.take(3).toSet.subsetOf(Set("comm-ml", "topic-dl", "ml-a", "ml-b")),
      s"Q4 top 3: ${cq.take(3)}"
    )
    // Q5 (negative control, neighbour removed): without ml-a the ML area still wins, ml-a is absent.
    val noA =
      ranking(embedder, mlQuery, without = Set("ml-a")).map(_.id).filter(profileIds.contains)
    expect(noA.take(2) == Vector("ml-b", "ml-c"), s"Q5 order without ml-a: ${noA.take(3)}")
    expect(!noA.contains("ml-a"), "Q5 ml-a must be absent")
    // Q6 (negative control): a query about an area with no document. No area document may be
    // nearer to it than the area-mates are to their own area query.
    val ownBest = ranking(embedder, mlQuery).head.distance
    val marine = ranking(embedder, marineQuery)
    expect(
      marine.head.distance > ownBest + 0.05,
      s"Q6 best distance ${marine.head.distance} vs own $ownBest"
    )
    out.result()
end SmokeCorpus
