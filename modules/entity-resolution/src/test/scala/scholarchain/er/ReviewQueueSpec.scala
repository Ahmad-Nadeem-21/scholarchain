package scholarchain.er

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.SourceType

import scholarchain.er.ErFixtures.*
import scholarchain.er.blocking.{ErBlockFamily, ErBlockingKeys}
import scholarchain.er.model.EntityKind
import scholarchain.er.normalize.ErNormalize
import scholarchain.er.policy.Resolver
import scholarchain.er.queue.{ReviewQueue, QueueBuild}

class ReviewQueueSpec extends AnyFunSuite:
  private lazy val (c, candidates) = sample
  // The synthetic sample has fewer than 200 informative pairs once random negatives are capped
  // (minor 7), so tests use a minimum of 150; the CLI default stays 200 (human decision pending).
  private def make(randomPerKind: Int = 10, holdout: Double = 0.5, minimum: Int = 150): QueueBuild =
    ReviewQueue.build(
      c,
      resolver(c),
      policy.idRules,
      candidates,
      240,
      minimum,
      100000,
      randomPerKind,
      holdout
    )
      .fold(sys.error, identity)
  private lazy val build = make()

  test("the queue has 150 to 240 pairs, includes every Phase 4 candidate pair, and both kinds") {
    val q = build
    assert(q.items.size >= 150 && q.items.size <= 240 && q.errors.isEmpty)
    val candidatePairs = Resolver.consolidate(candidates)._1.map(_._1.id).toSet
    assert(candidatePairs.subsetOf(q.items.map(_.queueItemId).toSet))
    assert(q.items.map(_.entityKind).toSet == Set(EntityKind.Researcher, EntityKind.Work))
    assert(q.items.map(_.queueItemId).distinct.size == q.items.size)
    assert(q.items.forall(_.queueFormat == "er-review-queue-v2"))
  }

  test("queue items are blind: no score, outcome, path, origin, family, or partition") {
    val json = upickle.default.write(build.items)
    Vector(
      "score",
      "decision",
      "matchPath",
      "origin",
      "blockingFamilies",
      "ACCEPTED",
      "REJECTED",
      "UNRESOLVED",
      "CONFLICT",
      "partition",
      "holdout",
      "calibration",
      "inclusion"
    ).foreach(k => assert(!json.contains(k), k))
  }

  test(
    "F6: a deterministic calibration / hold-out split by hash of queueItemId, in the strata only"
  ) {
    val s = build.strata
    assert(s.map(_.queueItemId) == build.items.map(_.queueItemId))
    assert(s.forall(x => x.partition == ReviewQueue.partitionOf(x.queueItemId, 0.5)))
    val n = s.count(_.partition == ReviewQueue.Holdout)
    assert(n > 0.3 * s.size && n < 0.7 * s.size, n)
    // The assignment depends only on the item ID and the fraction, not on queue contents.
    assert(ReviewQueue.partitionOf("erp:v1:00000000000000000000000000000000", 0.5) ==
      ReviewQueue.partitionOf("erp:v1:00000000000000000000000000000000", 0.5))
    assert(make().strata == s)
    assert(make(holdout = 0.999999).strata.forall(_.partition == ReviewQueue.Holdout))
  }

  test("F5: strata record the sampling cell, its availability, and the inclusion probability") {
    val s = build.strata
    s.foreach { x =>
      assert(build.availableByCell(x.selectionCell) == x.cellAvailable)
      assert(build.includedByCell(x.selectionCell) == x.cellIncluded)
      assert(math.abs(x.inclusionProbability - x.cellIncluded.toDouble / x.cellAvailable) < 1e-12)
    }
    assert(s.filter(_.origin == ReviewQueue.Candidate).forall(_.inclusionProbability == 1.0))
    assert(build.availableByCell.values.sum == build.availableByOrigin.values.sum)
  }

  test("minor 7: random negatives are capped per kind; other probes have name or title affinity") {
    val s = build.strata
    EntityKind.values.foreach(k =>
      assert(s.count(x => x.origin == ReviewQueue.Random && x.entityKind == k) <= 10)
    )
    assert(make(randomPerKind = 0, minimum = 100).strata.forall(_.origin != ReviewQueue.Random))
    val byId = build.items.map(i => i.queueItemId -> i).toMap
    s.filter(_.origin == ReviewQueue.NameAffinity).foreach { x =>
      val i = byId(x.queueItemId)
      if i.entityKind == EntityKind.Researcher then
        val (a, b) = (ErNormalize.name(i.left.name.get), ErNormalize.name(i.right.name.get))
        assert(
          a.surname.exists(b.tokens.contains) || b.surname.exists(a.tokens.contains) ||
            a.tokens.sorted == b.tokens.sorted,
          s"${i.left.name} / ${i.right.name}"
        )
    }
    // v1 spent 37% of the queue on trivial non-matches; v2 spends at most 2 * 10 on random ones.
    assert(s.count(_.origin == ReviewQueue.Random) <= 20)
  }

  test("minor 8: stated and profile-asserted identifiers are separate fields, with the asserter") {
    val withAsserted = build.items.flatMap(i => Vector(i.left, i.right))
      .filter(_.profileAssertedIdentifiers.nonEmpty)
    assert(withAsserted.nonEmpty)
    withAsserted.foreach { r =>
      r.profileAssertedIdentifiers.foreach { a =>
        assert(a.assertedBy.contains(":") && a.identifier.contains(":"))
      }
    }
    // The S2 mention of Bexley Tamarind: its DBLP person comes only from the S2 profile.
    val s2 = withAsserted.find(r =>
      r.sourceDataset == "semantic_scholar" && r.name.contains("B. Tamarind")
    ).get
    assert(!s2.statedIdentifiers.exists(_.startsWith("dblp-person:")))
    assert(s2.statedIdentifiers.contains("s2-author:900000102"))
    assert(s2.profileAssertedIdentifiers.exists(a =>
      a.identifier == "dblp-person:Bexley Tamarind" && a.assertedBy == "s2-author:900000102"
    ))
  }

  test("each queued record carries its source provenance") {
    build.items.foreach { i =>
      Vector(i.left, i.right).foreach { r =>
        assert(r.sourceDataset.nonEmpty && r.sourceRecordId.nonEmpty && r.snapshot.nonEmpty)
        assert(r.runId.startsWith("run:v1:") && r.workTitle.nonEmpty)
      }
    }
  }

  test("queue generation is deterministic and refuses a queue smaller than the minimum") {
    assert(make().items == build.items)
    assert(ReviewQueue.build(
      c,
      resolver(c),
      policy.idRules,
      candidates,
      240,
      150,
      1,
      10,
      0.5
    ).isLeft)
    assert(ReviewQueue.build(c, resolver(c), policy.idRules, candidates, 240, 200, 100000, 10, 0.5)
      .left.exists(_.contains("needs at least 200")))
  }

  test("score bands") {
    assert(ReviewQueue.scoreBand(Some(0.0)) == "0.0-0.2")
    assert(ReviewQueue.scoreBand(Some(0.95)) == "0.8-1.0" && ReviewQueue.scoreBand(
      Some(1.0)
    ) == "0.8-1.0")
    assert(ReviewQueue.scoreBand(None) == "none")
  }

  test(
    "ER blocking keys: surname-initial, mononym, sorted tokens, external IDs, title, title-year"
  ) {
    val w = work(
      "dblp:conf/x/T21",
      SourceType.Dblp,
      "On <i>k</i>-Cores",
      Some(2021),
      Vector(A("Ruskin, Pell", Some("Pell Ruskin 0002")), A("Plato")),
      doi = Some("10.99999/t"),
      eeLinks = Vector("https://doi.org/10.48550/arXiv.2101.00009")
    )
    val cc = ctx(Vector(w))
    val k1 = ErBlockingKeys.mention(cc, cc.mentions(mention(w, 1)))
    assert(k1.contains(ErBlockFamily.MentionSurnameInitial -> "ruskin|p"))
    assert(k1.contains(ErBlockFamily.MentionSortedNameTokens -> "pell ruskin"))
    assert(k1.contains(ErBlockFamily.MentionExternalId -> "dblp-person:Pell Ruskin 0002"))
    assert(k1.contains(ErBlockFamily.MentionSurnameInitialCoauthor -> "ruskin|p|plato"))
    val k2 = ErBlockingKeys.mention(cc, cc.mentions(mention(w, 2)))
    assert(k2.contains(ErBlockFamily.MentionMononym -> "plato"))
    assert(!k2.exists(_._1 == ErBlockFamily.MentionSurnameInitial))
    val kw = ErBlockingKeys.work(w, policy.idRules)
    assert(kw.contains(ErBlockFamily.WorkTitle -> ErNormalize.title("On <i>k</i>-Cores")))
    assert(kw.contains(ErBlockFamily.WorkTitleYear -> "on k cores|2021"))
    assert(kw.contains(ErBlockFamily.WorkExternalId -> "doi:10.99999/t"))
    assert(kw.contains(ErBlockFamily.WorkExternalId -> "dblp:conf/x/T21"))
    assert(kw.contains(ErBlockFamily.WorkExternalId -> "arxiv:2101.00009"))
    assert(ErBlockingKeys.work(w, policyV1.idRules)
      .contains(ErBlockFamily.WorkExternalId -> "doi:10.48550/arxiv.2101.00009"))
    val shared = ErBlockingKeys.sharedKeyPairs(Vector(
      "a" -> Vector(ErBlockFamily.WorkTitle -> "t"),
      "b" -> Vector(ErBlockFamily.WorkTitle -> "t"),
      "c" -> Vector(ErBlockFamily.WorkTitle -> "u")
    ))
    assert(shared == Map(("a", "b") -> Vector(ErBlockFamily.WorkTitle)))
  }
