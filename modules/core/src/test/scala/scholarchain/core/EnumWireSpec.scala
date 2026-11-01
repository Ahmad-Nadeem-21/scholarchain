package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite
import upickle.default.{read, write}

import scholarchain.core.model.*

/** Frozen enum wire values. Renaming a wire value is a wire-format change. */
class EnumWireSpec extends AnyFunSuite:

  test("source types match the dataset manifest IDs plus the derived marker") {
    assert(SourceType.values.map(_.wire).toVector ==
      Vector("dblp", "openalex", "orcid", "crossref", "semantic_scholar", "scholarchain"))
  }

  test("match outcomes keep exactly ACCEPTED, REJECTED, UNRESOLVED, CONFLICT") {
    assert(MatchOutcome.values.map(_.wire).toVector == Vector(
      "ACCEPTED",
      "REJECTED",
      "UNRESOLVED",
      "CONFLICT"
    ))
  }

  test(
    "collaboration metrics keep P, C, T, A, M, W, components, paths, communities, bridges, k-core distinct"
  ) {
    assert(CollaborationMetric.values.map(_.wire).toVector == Vector(
      "PUBLICATION_COUNT",
      "DISTINCT_COAUTHOR_COUNT",
      "TOTAL_COAUTHOR_OCCURRENCES",
      "AVERAGE_COAUTHORS_PER_PAPER",
      "MAXIMUM_COAUTHORS_ON_ONE_PAPER",
      "WEIGHTED_DEGREE",
      "CONNECTED_COMPONENT",
      "SHORTEST_PATH",
      "COMMUNITY",
      "BRIDGE",
      "K_CORE"
    ))
    assert(CollaborationMetric.values.flatMap(_.symbol).toVector == Vector(
      "P",
      "C",
      "T",
      "A",
      "M",
      "W"
    ))
  }

  test("verification statuses, evidence types, query operations, node and edge types are frozen") {
    assert(VerificationStatus.values.map(_.wire).toVector ==
      Vector("VERIFIED", "PARTIALLY_SUPPORTED", "UNSUPPORTED", "CONFLICTING"))
    assert(EvidenceType.values.map(_.wire).toVector == Vector(
      "PUBLICATION",
      "AUTHORSHIP",
      "COAUTHOR_EDGE",
      "GRAPH_PATH",
      "METRIC",
      "COMMUNITY",
      "IDENTITY_MATCH",
      "TEXT_CHUNK",
      "PROFILE"
    ))
    assert(EvidenceType.values.filter(_.isSemantic).map(_.wire).toSet == Set(
      "TEXT_CHUNK",
      "PROFILE"
    ))
    assert(QueryOperation.values.map(_.wire).toVector == Vector(
      "RESEARCHER_RANKING",
      "MAXIMUM_TEAM_SIZE",
      "DIRECT_COAUTHORS",
      "SHORTEST_PATH",
      "COMPONENT_LOOKUP",
      "COMMUNITY_COMPARISON",
      "BRIDGE_RANKING",
      "TEMPORAL_COMPARISON",
      "TOPIC_FILTER",
      "INSTITUTION_FILTER",
      "SEMANTIC_EXPLANATION"
    ))
    assert(NodeType.values.map(_.wire).toVector == Vector(
      "Researcher",
      "AuthorMention",
      "Work",
      "Venue",
      "Institution",
      "Topic",
      "TextChunk",
      "DatasetSnapshot"
    ))
    assert(EdgeType.values.map(_.wire).toVector == Vector(
      "AUTHORED",
      "RESOLVES_TO",
      "COAUTHORED_WITH",
      "PUBLISHED_IN",
      "AFFILIATED_WITH",
      "HAS_TOPIC",
      "DERIVED_FROM",
      "SUPPORTED_BY"
    ))
    assert(EdgeType.values.filter(_.undirected).toVector == Vector(EdgeType.CoauthoredWith))
  }

  test("match candidate types and source author namespaces are frozen") {
    assert(MatchCandidateType.values.map(_.wire).toVector == Vector("WORK_WORK", "MENTION_MENTION"))
    assert(SourceAuthorNamespace.values.map(_.wire).toVector ==
      Vector("dblp_person", "openalex", "semantic_scholar", "orcid"))
    assert(SourceAuthorNamespace.values.map(_.prefix).toVector ==
      Vector("dblp-person", "openalex-author", "s2-author", "orcid-record"))
    assert(scala.util.Try(read[MatchCandidateType]("\"WORK_MENTION\"")).isFailure)
  }

  test("query stages (Phase 9 step 9-0) are frozen, in execution order") {
    assert(QueryStage.values.map(_.wire).toVector ==
      Vector("RESOLVE", "PLAN", "RETRIEVE", "SYNTHESIZE", "VERIFY"))
    assert(QueryStage.values.filter(_.mayUseModel).toVector ==
      Vector(QueryStage.Plan, QueryStage.Synthesize, QueryStage.Verify))
    assert(read[QueryStage](write(QueryStage.Synthesize)) == QueryStage.Synthesize)
    assert(scala.util.Try(read[QueryStage]("\"plan\"")).isFailure)
  }

  test("run scope (D-04 m2) is frozen as exactly bounded and full, lowercase") {
    assert(RunScope.values.map(_.wire).toVector == Vector("bounded", "full"))
    assert(RunScope.values.toVector.map(RunScope.render) == Vector("bounded", "full"))
  }

  test("run scope round-trips through JSON and through parse and render") {
    RunScope.values.foreach { s =>
      assert(read[RunScope](write(s)) == s)
      assert(RunScope.parse(RunScope.render(s)) == Right(s))
    }
    assert(write(RunScope.Bounded) == "\"bounded\"")
    assert(write(RunScope.Full) == "\"full\"")
    assert(read[RunScope]("\"full\"") == RunScope.Full)
  }

  test("run scope rejects unknown, blank, padded, and differently-cased values") {
    val bad = Vector("", " ", "Bounded", "BOUNDED", "Full", "FULL", " full", "full ", "partial")
    bad.foreach { b =>
      assert(RunScope.parse(b).isLeft, s"parse accepted '$b'")
      assert(scala.util.Try(read[RunScope](write(b))).isFailure, s"JSON accepted '$b'")
    }
    assert(RunScope.parse("Full").left.exists(_.contains("unknown RunScope wire value 'Full'")))
  }

  test("enums encode as their wire string and reject unknown values") {
    assert(write(MatchOutcome.Unresolved) == "\"UNRESOLVED\"")
    assert(read[CollaborationMetric]("\"K_CORE\"") == CollaborationMetric.KCore)
    assert(scala.util.Try(read[MatchOutcome]("\"Unresolved\"")).isFailure)
    assert(SourceType.parse("semantic_scholar") == Right(SourceType.SemanticScholar))
    assert(SourceType.parse("s2orc").isLeft)
  }
