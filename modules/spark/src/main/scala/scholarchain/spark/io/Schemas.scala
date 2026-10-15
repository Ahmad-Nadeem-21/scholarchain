package scholarchain.spark.io

import org.apache.spark.sql.types.*

/** Spark schemas that mirror the core wire records field by field (same names, same nesting).
  * Inputs are decoded and validated by the core codec first; these schemas only give the
  * already-validated JSON its column types (`from_json`). Output records are projected onto the
  * same field lists and validated by the core codec before they are written (CoreValidation).
  */
object Schemas:
  private def s(name: String) = StructField(name, StringType, true)
  private def i(name: String) = StructField(name, IntegerType, true)
  private def l(name: String) = StructField(name, LongType, true)
  private def d(name: String) = StructField(name, DoubleType, true)
  private def b(name: String) = StructField(name, BooleanType, true)
  private def arr(name: String, t: DataType = StringType) =
    StructField(name, ArrayType(t, true), true)
  private def map(name: String) = StructField(name, MapType(StringType, StringType, true), true)

  val Provenance: StructType = StructType(Seq(
    s("sourceDataset"),
    s("sourceRecordId"),
    s("snapshot"),
    s("runId"),
    s("schemaVersion"),
    s("policyVersion"),
    s("promptVersion"),
    s("modelVersion"),
    s("contentHash")
  ))

  private val prov = StructField("provenance", Provenance, true)

  val Window: StructType = StructType(Seq(i("startYear"), i("endYear")))

  val AuthorMention: StructType = StructType(Seq(
    s("mentionId"),
    s("workId"),
    i("position"),
    s("rawName"),
    s("normalizedName"),
    s("sourceAuthorId"),
    s("orcid"),
    arr("affiliationNames"),
    arr("affiliationIds"),
    prov
  ))

  val WorkRecord: StructType = StructType(Seq(
    s("workId"),
    s("source"),
    s("sourceRecordId"),
    s("recordType"),
    s("title"),
    s("normalizedTitle"),
    i("year"),
    s("venueId"),
    s("venueName"),
    s("doi"),
    s("arxivId"),
    arr("eeLinks"),
    arr("urls"),
    map("externalIds"),
    arr("authors", AuthorMention),
    arr("topicIds"),
    s("abstractTextRef"),
    prov
  ))

  val PublicationMentionTeam: StructType =
    StructType(Seq(s("workId"), i("year"), arr("mentionIds"), i("teamSize"), prov))

  val CoauthorPairCandidate: StructType = StructType(Seq(
    s("workId"),
    i("year"),
    s("mentionA"),
    s("mentionB"),
    i("positionA"),
    i("positionB"),
    i("teamSize"),
    b("sameSourceAuthor"),
    prov
  ))

  val Venue: StructType = StructType(Seq(s("venueId"), s("name"), s("venueType"), prov))

  val Institution: StructType =
    StructType(Seq(s("institutionId"), s("name"), s("rorId"), s("countryCode"), prov))

  val Topic: StructType = StructType(Seq(s("topicId"), s("name"), prov))

  /** Spark-local view of one `hadoop-oversize-team-v1` report (see Decoders). */
  val OversizeTeam: StructType = StructType(Seq(
    s("workId"),
    i("teamSize"),
    i("maxTeamSize"),
    l("pairsNotExpanded"),
    prov
  ))

  /** Spark-local view of one `er-decision-v2` row (see Decoders): the pair, the entity kind, the
    * decision path, and the core MatchDecision fields Spark uses. `provenance` is the core
    * MatchDecision's provenance.
    */
  val ErDecisionView: StructType = StructType(Seq(
    s("pairId"),
    s("candidateType"),
    s("leftId"),
    s("rightId"),
    s("entityKind"),
    s("matchPath"),
    s("outcome"),
    d("confidence"),
    s("policyVersion"),
    arr("reasonCodes"),
    s("relationType"),
    s("relationFrom"),
    s("relationTo"),
    prov
  ))

  // ------------------------------------------------------------- output records (core types)

  val CanonicalResearcher: StructType = StructType(Seq(
    s("researcherId"),
    s("displayName"),
    arr("nameVariants"),
    map("externalIds"),
    s("identityPolicyVersion"),
    prov
  ))

  val AuthorshipRecord: StructType = StructType(Seq(
    s("workId"),
    s("researcherId"),
    s("mentionId"),
    i("position"),
    s("matchOutcome"),
    d("confidence"),
    prov
  ))

  val PublicationTeam: StructType =
    StructType(Seq(s("workId"), i("year"), arr("researcherIds"), i("teamSize"), prov))

  val CoauthorEdge: StructType = StructType(Seq(
    s("edgeId"),
    s("researcherA"),
    s("researcherB"),
    StructField("window", Window, true),
    l("jointPublicationCount"),
    i("firstCollaborationYear"),
    i("lastCollaborationYear"),
    arr("representativeWorkIds"),
    s("policyVersion"),
    prov
  ))

  val ResearcherMetrics: StructType = StructType(Seq(
    s("researcherId"),
    StructField("window", Window, true),
    l("publicationCount"),
    l("distinctCoauthorCount"),
    l("totalCoauthorOccurrences"),
    d("averageCoauthorsPerPaper"),
    l("maximumCoauthorsOnOnePaper"),
    arr("maximumTeamWorkIds"),
    d("weightedDegree"),
    s("componentId"),
    s("communityId"),
    d("bridgeScore"),
    s("bridgeMethod"),
    i("coreness"),
    s("metricVersion"),
    prov
  ))

  /** Rejected input lines and integrity violations (`spark-reject-v1`). */
  val Reject: StructType = StructType(Seq(
    s("stage"),
    s("reason"),
    s("recordKind"),
    s("recordKey"),
    s("detail"),
    s("source")
  ))
