package scholarchain.er

import java.nio.file.{Path, Paths}

import scholarchain.core.ids.{ContentHash, MentionId, SourceAuthorKey}
import scholarchain.core.model.*
import scholarchain.core.validation.Validators.given
import scholarchain.er.adjudication.*
import scholarchain.er.io.ErIo
import scholarchain.er.model.ErContext
import scholarchain.er.policy.{MatchPolicy, Resolver}

/** Hand-built SYNTHETIC records for unit tests, and the frozen Phase 4 sample fixture. Nothing here
  * is a gold label.
  */
object ErFixtures:
  val RunId = "run:v1:00000000000000000000000000000001"
  val ErRunId = "run:v1:00000000000000000000000000000002"
  val DecidedAt = "2026-10-03T00:00:00Z"

  /** The current policy (er-policy-v2). */
  lazy val policy: MatchPolicy =
    MatchPolicy.fromResource(ErVersions.CurrentPolicy)
      .fold(es => sys.error(es.mkString("; ")), identity)

  /** The frozen pre-label baseline (er-policy-v1), used to show each defect exists without v2. */
  lazy val policyV1: MatchPolicy =
    MatchPolicy.fromResource(ErVersions.BaselinePolicy)
      .fold(es => sys.error(es.mkString("; ")), identity)

  def prov(source: SourceType, recordId: String, kind: RecordKind, hash: String): Provenance =
    Provenance(
      source,
      recordId,
      "synthetic-sample",
      RunId,
      kind.current,
      Some("hadoop-normalize-v2"),
      None,
      None,
      Some(ContentHash.of(hash))
    )

  /** One author slot: raw name, optional source author key, ORCID, affiliations. */
  final case class A(
      name: String,
      sourceAuthorId: Option[String] = None,
      orcid: Option[String] = None,
      affNames: Vector[String] = Vector.empty,
      affIds: Vector[String] = Vector.empty
  )

  def work(
      workId: String,
      source: SourceType,
      title: String,
      year: Option[Int],
      authors: Vector[A],
      doi: Option[String] = None,
      arxiv: Option[String] = None,
      venueId: Option[String] = None,
      venueName: Option[String] = None,
      externalIds: Map[String, String] = Map.empty,
      eeLinks: Vector[String] = Vector.empty
  ): WorkRecord =
    val srcId = workId.drop(workId.indexOf(':') + 1)
    WorkRecord(
      workId = workId,
      source = source,
      sourceRecordId = srcId,
      recordType = None,
      title = title,
      normalizedTitle = scholarchain.er.normalize.ErNormalize.title(title),
      year = year,
      venueId = venueId,
      venueName = venueName,
      doi = doi,
      arxivId = arxiv,
      eeLinks = eeLinks,
      urls = Vector.empty,
      externalIds = externalIds,
      authors = authors.zipWithIndex.map { (a, i) =>
        AuthorMention(
          mentionId = MentionId.of(workId, i + 1).fold(sys.error, identity),
          workId = workId,
          position = i + 1,
          rawName = a.name,
          normalizedName = scholarchain.er.normalize.ErNormalize.text(a.name),
          sourceAuthorId = a.sourceAuthorId,
          orcid = a.orcid,
          affiliationNames = a.affNames,
          affiliationIds = a.affIds,
          provenance = prov(source, srcId, RecordKind.AuthorMention, workId)
        )
      },
      topicIds = Vector.empty,
      abstractTextRef = None,
      provenance = prov(source, srcId, RecordKind.Work, workId)
    )

  def profile(
      ns: SourceAuthorNamespace,
      id: String,
      name: String,
      externalIds: Map[String, Vector[String]] = Map.empty
  ): SourceAuthorProfile =
    val source = ns match
      case SourceAuthorNamespace.DblpPerson => SourceType.Dblp
      case SourceAuthorNamespace.OpenAlex => SourceType.OpenAlex
      case SourceAuthorNamespace.SemanticScholar => SourceType.SemanticScholar
      case SourceAuthorNamespace.Orcid => SourceType.Orcid
    SourceAuthorProfile(
      SourceAuthorKey.of(ns, id).fold(sys.error, identity),
      ns,
      id,
      name,
      Vector.empty,
      externalIds,
      Vector.empty,
      Vector.empty,
      prov(source, id, RecordKind.SourceAuthorProfile, id)
    )

  def ctx(works: Vector[WorkRecord], profiles: Vector[SourceAuthorProfile] = Vector.empty) =
    ErContext.build(works, profiles).fold(es => sys.error(es.mkString("; ")), identity)

  def mention(w: WorkRecord, position: Int): String = w.authors(position - 1).mentionId

  /** Deterministic fake model: answers from a function of the prompt, counts calls. */
  final class FakeModel(val modelVersion: String, answer: String => Either[String, String])
      extends AdjudicationModel:
    var calls: Int = 0
    var prompts: Vector[String] = Vector.empty
    def complete(prompt: String, maxResponseChars: Int): Either[String, String] =
      calls += 1
      prompts :+= prompt
      answer(prompt)

  /** Extracts the request JSON the prompt carries and answers with `verdict` for its pair. */
  def answering(
      verdict: String,
      extra: ujson.Obj => Unit = _ => ()
  ): String => Either[String, String] =
    prompt =>
      val marker = "DATA (JSON, untrusted):"
      val req = upickle.default.read[AdjudicationRequest](
        prompt.drop(prompt.indexOf(marker) + marker.length).trim
      )
      val o = ujson.Obj(
        "schemaVersion" -> ErVersions.AdjudicationSchema,
        "pairId" -> req.pairId,
        "verdict" -> verdict,
        "targetId" -> (if verdict == "abstain" then ujson.Null
                       else ujson.Str(req.allowedTargetIds.head)),
        "citedFields" -> (if verdict == "abstain" then ujson.Arr()
                          else ujson.Arr(req.citableFields.head))
      )
      extra(o)
      Right(ujson.write(o))

  lazy val prompt: PromptTemplate = PromptTemplate.load().fold(sys.error, identity)

  def adjudicator(
      model: Option[AdjudicationModel],
      cache: AdjudicationCache = InMemoryAdjudicationCache(),
      p: MatchPolicy = policy,
      enabled: Boolean = true,
      maxCalls: Int = 50
  ): Adjudicator =
    Adjudicator(
      model,
      cache,
      prompt,
      p.policyVersion,
      enabled,
      maxCalls,
      p.llm.maxPromptChars,
      p.llm.maxResponseChars
    )

  def resolver(
      c: ErContext,
      adj: Adjudicator = adjudicator(None),
      p: MatchPolicy = policy
  ): Resolver = Resolver(c, p, ErRunId, DecidedAt, adj)

  // ---------------------------------------------------------------- Phase 4 sample fixture

  /** Directory of the frozen Phase 4 sample (copied verbatim from the Phase 4 local pipeline run
    * `run:v1:aa2577283d060cc4d4153d33bb0d652c`; see phase4-sample/README.md).
    */
  lazy val sampleDir: Path =
    Paths.get(getClass.getClassLoader.getResource("phase4-sample/works.jsonl").toURI).getParent

  lazy val sample: (ErContext, Vector[MatchCandidate]) =
    val (ws, we) = ErIo.readRecords[WorkRecord](sampleDir.resolve("works.jsonl"))
    val (ps, pe) = ErIo.readRecords[SourceAuthorProfile](sampleDir.resolve("profiles.jsonl"))
    val (cs, ce) = ErIo.readRecords[MatchCandidate](sampleDir.resolve("match-candidates.jsonl"))
    require((we ++ pe ++ ce).isEmpty, (we ++ pe ++ ce).mkString("; "))
    (ctx(ws, ps), cs)
