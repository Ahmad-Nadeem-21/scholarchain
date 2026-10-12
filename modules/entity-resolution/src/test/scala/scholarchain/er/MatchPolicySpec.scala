package scholarchain.er

import java.nio.charset.StandardCharsets.UTF_8

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.MatchSettings
import scholarchain.core.ids.ContentHash
import scholarchain.er.ErFixtures.{policy, policyV1}
import scholarchain.er.policy.{Band, MatchPolicy, RulePolicy}

class MatchPolicySpec extends AnyFunSuite:

  test("the current policy er-policy-v2 loads, validates, and matches the code versions") {
    assert(
      policy.policyVersion == ErVersions.CurrentPolicy && policy.policyVersion == "er-policy-v2"
    )
    assert(policy.featureVersion == ErVersions.Features)
    assert(policy.normalizerVersion == ErVersions.Normalizer)
    assert(MatchPolicy.errors(policy).isEmpty)
    val r = policy.rules
    assert(r.profileIdsAsFeatures && r.versionOfRelation && r.ambiguousLinkedNameCap)
    assert(r.identityAmbiguityGuard && r.componentConsistency && r.assertedDblpRequiresKey)
    assert(policy.researcher.llmRequiresAnyOf.nonEmpty && policy.work.llmRequiresAnyOf.nonEmpty)
    assert(!policy.researcher.llmRequiresAnyOf.exists(_.startsWith("name.")))
  }

  test("the frozen baseline er-policy-v1 is byte-pinned, still executable, and has no v2 rule") {
    val in = getClass.getClassLoader
      .getResourceAsStream(s"${MatchPolicy.ResourceDir}/er-policy-v1.json")
    val text =
      try new String(in.readAllBytes(), UTF_8).replace("\r", "")
      finally in.close()
    // Digest of the v1 file as reviewed (LF line endings). Any edit fails this test.
    assert(ContentHash.of(text) ==
      "sha256:52bc3ab63c195e14a5723fd7309adb520a2e87f562059afd3fccad6de86c3bce")
    assert(policyV1.policyVersion == "er-policy-v1" && MatchPolicy.errors(policyV1).isEmpty)
    assert(policyV1.featureVersion == ErVersions.FeaturesV1)
    assert(policyV1.normalizerVersion == ErVersions.NormalizerV1)
    assert(policyV1.rules == RulePolicy())
    assert(!text.contains("\"rules\""))
  }

  test("review-05 n2-r04: the final er-policy-v2 is byte-pinned before the first gold evaluation") {
    val in = getClass.getClassLoader
      .getResourceAsStream(s"${MatchPolicy.ResourceDir}/er-policy-v2.json")
    val text =
      try new String(in.readAllBytes(), UTF_8).replace("\r", "")
      finally in.close()
    // Digest of the v2 file as approved in review-report-05 (LF line endings). er-policy-v2 is
    // final (ErVersions.CurrentPolicy): any edit fails this test; a change needs er-policy-v3.
    assert(ContentHash.of(text) ==
      "sha256:2eab6a44c9eb7a85c0557181e8d9fe1ee4bd0178206c4d6df6edc635230c101e")
    assert(policy.policyVersion == "er-policy-v2")
  }

  test("v2 and v1 share the v1 weights and thresholds; v2 only adds features, gate, and rules") {
    assert(policy.researcher.acceptThreshold == policyV1.researcher.acceptThreshold)
    assert(policy.researcher.rejectThreshold == policyV1.researcher.rejectThreshold)
    assert(policy.researcher.bias == policyV1.researcher.bias)
    assert(policy.researcher.weights.removedAll(Vector(
      "id.asserted.agree",
      "id.asserted.disagree"
    )) ==
      policyV1.researcher.weights)
    assert(
      policy.work.copy(llmRequiresAnyOf = Vector.empty, acceptRequiresAnyOf = Vector.empty) ==
        policyV1.work
    )
  }

  test("review A2: the qualifying accept features exclude names, weak context, and assertions") {
    val r = policy.researcher.acceptRequiresAnyOf
    val w = policy.work.acceptRequiresAnyOf
    assert(r.nonEmpty && w.nonEmpty)
    val researcherExcluded = Vector(
      "name.jaro_winkler",
      "name.surname_equal",
      "name.given_compatibility",
      "name.order_swapped",
      "work.title_similarity",
      "work.year_closeness",
      "work.venue_compatibility",
      "id.asserted.agree",
      "id.asserted.disagree",
      "work.same",
      // repair-04 human decision 1: printed affiliation names are score-only evidence.
      "affiliation.name_similarity"
    )
    val workExcluded = Vector(
      "title.similarity",
      "year.closeness",
      "venue.compatibility",
      "authors.first_author_match",
      "authors.count_ratio"
    )
    assert(r.intersect(researcherExcluded).isEmpty, r)
    assert(w.intersect(workExcluded).isEmpty, w)
    assert(Set("coauthor.overlap", "affiliation.id_overlap", "work.linked").subsetOf(r.toSet))
    assert(Set("authors.overlap", "id.repository.agree").subsetOf(w.toSet))
  }

  test("repair-04 D1: the shipped qualifying lists are pinned exactly") {
    // `affiliation.id_overlap` is the only affiliation feature that can qualify an accept or LLM
    // eligibility; `affiliation.name_similarity` keeps its weight (score only).
    assert(policy.researcher.acceptRequiresAnyOf == Vector(
      "coauthor.overlap",
      "affiliation.id_overlap",
      "work.linked",
      "citation.overlap"
    ))
    assert(policy.researcher.llmRequiresAnyOf == Vector(
      "coauthor.overlap",
      "affiliation.id_overlap",
      "work.linked",
      "id.asserted.agree",
      "citation.overlap"
    ))
    assert(policy.work.acceptRequiresAnyOf ==
      Vector("authors.overlap", "id.repository.agree", "citation.overlap"))
    assert(policy.work.llmRequiresAnyOf ==
      Vector("authors.overlap", "id.repository.agree", "citation.overlap"))
    Vector(policy.researcher.acceptRequiresAnyOf, policy.researcher.llmRequiresAnyOf).foreach(l =>
      assert(l.filter(_.startsWith("affiliation.")) == Vector("affiliation.id_overlap"))
    )
    assert(policy.researcher.weights.get("affiliation.name_similarity").contains(1.0))
    assert(policy.featureParams.affiliationStopWords.size == 102, "stop-word list unchanged")
  }

  test("review-03 R1: the generic affiliation words are versioned policy data and validated") {
    import scholarchain.er.features.FeatureParams
    val ws = policy.featureParams.affiliationStopWords
    assert(ws.nonEmpty && ws == ws.distinct.sorted)
    // Principle classes only: function words and generic institutional words. No location or
    // discipline word is in the list.
    Vector("university", "of", "department", "the", "and", "institute", "school", "faculty")
      .foreach(w => assert(ws.contains(w), w))
    Vector("oxford", "cambridge", "computer", "science", "uk", "usa")
      .foreach(w => assert(!ws.contains(w), w))
    def errs(p: FeatureParams) = MatchPolicy.errors(policy.copy(featureParams = p))
    assert(errs(FeatureParams()).exists(_.contains("must be non-empty")))
    assert(errs(FeatureParams(Vector("University"))).exists(_.contains("not one normalized token")))
    assert(errs(FeatureParams(Vector("of the"))).exists(_.contains("not one normalized token")))
    assert(errs(FeatureParams(Vector("the", "of"))).exists(_.contains("sorted and distinct")))
    assert(errs(FeatureParams(Vector("of", "of"))).exists(_.contains("sorted and distinct")))
    // er-policy-v1 takes no feature parameters, so its definition cannot change through them.
    assert(MatchPolicy.errors(policyV1.copy(featureParams = policy.featureParams))
      .exists(_.contains("featureParams")))
    // Strict decoding: a misspelled key is refused, not ignored.
    val json = upickle.default.write(policy)
    assert(json.contains("\"affiliationStopWords\""))
    assert(MatchPolicy.fromJson(json.replace("\"affiliationStopWords\"", "\"affiliationStops\""))
      .isLeft)
  }

  test("thresholds are separate per kind and the LLM band lies inside the unresolved band") {
    Vector(policy.researcher, policy.work).foreach { k =>
      assert(k.rejectThreshold < k.acceptThreshold)
      assert(k.llmBand.low >= k.rejectThreshold && k.llmBand.high <= k.acceptThreshold)
    }
  }

  test("invalid policies are refused with every problem listed") {
    val bad = policy.copy(
      researcher = policy.researcher.copy(
        rejectThreshold = 0.95,
        llmBand = Band(0.1, 0.99),
        weights = policy.researcher.weights + ("name.typo" -> 1.0),
        llmRequiresAnyOf = Vector("name.gate.typo"),
        acceptRequiresAnyOf = Vector("name.accept.typo")
      ),
      sourceReliability = policy.sourceReliability - "dblp" + ("dblp2" -> 0.5),
      featureVersion = "er-features-v0",
      llm = policy.llm.copy(maxCallsPerRun = MatchPolicy.MaxLlmCallsPerRun + 1)
    )
    val es = MatchPolicy.errors(bad)
    Vector(
      "rejectThreshold must be below acceptThreshold",
      "llmBand must lie inside",
      "unknown feature 'name.typo'",
      "llmRequiresAnyOf: unknown feature 'name.gate.typo'",
      "missing 'dblp'",
      "unknown source 'dblp2'",
      "is not executable by this code",
      "llm.maxCallsPerRun",
      "acceptRequiresAnyOf: unknown feature 'name.accept.typo'"
    ).foreach(m => assert(es.exists(_.contains(m)), m))
  }

  test(
    "generations cannot be mixed: v1 features take no v2 rules, v2 needs asserted-IDs-as-features"
  ) {
    assert(MatchPolicy.errors(policyV1.copy(rules = policy.rules)).exists(_.contains("no v2 rule")))
    assert(MatchPolicy.errors(policyV1.copy(researcher = policy.researcher)).nonEmpty)
    assert(MatchPolicy.errors(policyV1.copy(work = policy.work)).exists(_.contains(
      "acceptRequiresAnyOf: er-features-v1"
    )))
    assert(MatchPolicy.errors(policy.copy(rules = policy.rules.copy(profileIdsAsFeatures = false)))
      .exists(_.contains("profileIdsAsFeatures")))
    assert(MatchPolicy.errors(policy.copy(normalizerVersion = ErVersions.NormalizerV1)).nonEmpty)
  }

  test("policy JSON is decoded strictly: an unknown key is an error, not ignored") {
    val json = upickle.default.write(policy)
    val withExtra = json.replaceFirst("\\{", "{\"acceptAll\":true,")
    assert(MatchPolicy.fromJson(json).isRight)
    assert(MatchPolicy.fromJson(withExtra).isLeft)
    assert(
      MatchPolicy.fromJson(json.replace("\"assertedDblpRequiresKey\"", "\"assertedDblpRequires\""))
        .isLeft
    )
    // Review A4: the component size cap is gone; a policy that still sets it is refused.
    assert(!json.contains("maxComponentSize"))
    assert(MatchPolicy.fromJson(
      json.replace(
        "\"componentConsistency\":true",
        "\"componentConsistency\":true,\"maxComponentSize\":2000"
      )
    ).isLeft)
    assert(MatchPolicy.fromResource("er-policy-v999").isLeft)
    assert(MatchPolicy.fromResource("../x").isLeft)
  }

  test("the configured match.policy_version must name the loaded policy") {
    assert(MatchPolicy.checkAgainst(policy, MatchSettings("er-policy-v2", 0.9, 0.3)).isRight)
    assert(MatchPolicy.checkAgainst(policy, MatchSettings("er-policy-v1", 0.9, 0.3)).isLeft)
  }
