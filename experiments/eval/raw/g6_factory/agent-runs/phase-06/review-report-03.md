# Phase 6 review report 03: code-reviewer, fresh review of repair-02 (core) and repair-03 (Spark test-harness m1)

Assembled by the orchestrator from the subagent's final report, verbatim. It is agent-generated and is not a human decision.

## Scope and inputs given to the reviewer

The reviewer received two orchestrator-saved diffs:
- `git diff -- modules/core`: repair-01 plus repair-02, 965 lines;
- the earlier repair-01-only diff, so it could isolate repair-02.

It also read the untracked `ResearcherAnchorSpec.scala`, `wire/v2/researcher-metrics.json` and `LocalSpark.scala` in full.

It was asked to:
- confirm the review-02 findings m1, m2, m6, m7, m8, n2, n3 and n4 line by line;
- verify the v2 ID-format enforcement;
- verify the first-review m1 Spark fix;
- check for regressions, test strength and ownership.

It had the 2026-10-14 full `sbt check` evidence for this tree (exit 0, 939 s; core 264, entityResolution 145 with 1 known cancel, hadoop 135, sparkAnalytics 30, crossModuleTests 293; marker FRESH) but could not rerun it.

The harness indented every line by two spaces, and that indentation has been removed. Nothing else is changed.

## Human decisions in force for this review

- `researcher-metrics-v1` stays readable (superseded), and `researcher-metrics-v2` is current. Final.

## Human decisions after this review (2026-10-14)

- New m1 is independently confirmed by the human (`Udfs.scala` `SparkIds` build cmp, cmty and pth from Spark's own fields) and blocks acceptance. It is routed to spark-engineer in repair-04.
- Review-02 n1 (prefix reuse) is an accepted risk, to be noted in `human-gate.md`.
- New n1 and n2 (comment nits) go to domain-engineer, which owns `modules/core/**`.

---

# Phase 6 review #3: code-reviewer, fresh review of repair-02 (core) and repair-03 (Spark test harness m1)

## 1. Summary

**Verdict: APPROVE**

**Scope.** I compared the current `git diff -- modules/core` (`...\scratchpad\core-repair02.diff`) with the repair-01 diff (`...\scratchpad\core-repair01.diff`) to isolate what repair-02 changed. I then read these files in full against the current tree: `StableIds.scala`, `SchemaVersions.scala`, `ResearcherAnchorSpec.scala`, `WireContractSpec.scala`, `wire/v2/researcher-metrics.json`, `LocalSpark.scala` and `tests/.../support/SparkLocal.scala`. I also read the relevant parts of `Validation.scala`, `ValidationSpec.scala` and `Fixtures.scala`, plus the Spark producers and validators of the metrics record.

**Rationale.**
- All eight review-02 items in scope (m1, m2, m6, m7, m8, n2, n3, n4) are resolved at the cited lines.
- The v2 ID-format enforcement is correct and fails closed. v1 metrics stay readable under the old rule, as the human decided.
- The review #1 m1 Spark fix is correct, matches `SparkLocal.scala`, and touches no production code.
- I found no critical or major defects.
- One new minor finding concerns the consumer, not core. Until spark-engineer adopts the core ID schemes, Spark writes records stamped `researcher-metrics-v2` whose cmp/cmty IDs come from the old Spark-local formula, and they pass validation. That must be closed before Phase 6 is accepted. It is already part of the pending Spark adoption.

## 2. Artifacts changed
None (read-only reviewer).

## 3. Tests/commands run
None (no Bash).

Evidence relied on:
- The orchestrator's 2026-10-14 `sbt check` on this tree: exit 0 in 939 s; core 8/264/0; ER 11/145/0 with 1 known cancel; hadoop 18/135/0; sparkAnalytics 3/30/0; crossModuleTests 33/293/0; marker FRESH.
- The pre-fix and post-fix `PipelineSpec.scala:331` hang observations.
- The two diff files.

Files read:
- `docs/agent-runs/phase-06/review-report.md` and `review-report-02.md`
- `StableIds.scala` (full)
- `SchemaVersions.scala` (full)
- `Validation.scala` 90-199, 300-359, 595-660
- `ResearcherAnchorSpec.scala` (full)
- `WireContractSpec.scala` (full)
- `ValidationSpec.scala` 295-330, 560-630
- `Fixtures.scala` 1-70, 320-364
- `wire/v2/researcher-metrics.json`
- `LocalSpark.scala` (full) and `SparkLocal.scala` (full)
- Spark `Udfs.scala` 95-130, `Analytics.scala` 178-232, `Decoders.scala` 215-254, `SparkAnalytics.scala` 355-394
- `.claude/agents/domain-engineer.md` 30-49
- `.scalafmt.conf`

Searches run:
- consumers of `contestedKeys`, `researcher-metrics-v*`, `stillReadable` and `ResearcherMetricsV1` across the repository;
- `SparkSession.builder` and `artifact.isolation`;
- CR and non-ASCII bytes in `SchemaVersions.scala`.

## 4. Gate status
**APPROVE**: critical 0, major 0, minor 1, nit 2.

## 5. BLOCKED-ON
None.

## 6. Open issues

### Resolution table for prior findings

| Finding | Status | Evidence |
|---|---|---|
| review-02 **m1** (history note) | RESOLVED | `SchemaVersions.scala:22-25` records that `scr:v2` is accepted by `ResearcherId.isValid`, that no record schema is bumped, and why (the value is self-describing; wire shape and field meaning are unchanged). |
| review-02 **m2** (enforcement) | RESOLVED | See the next table. |
| review-02 **m6** (no repeated-key test) | RESOLVED | See the m6 row below. |
| review-02 **m7** (lone surrogates) | RESOLVED | See the m7 row below. |
| review-02 **m8** (nulls) | RESOLVED | See the m8 row below. |
| review-02 **n2** | RESOLVED | `StableIds.scala:16-24` names `scr:v1:` and `scr:v2:` and the per-scheme hashing domain. |
| review-02 **n3** | RESOLVED | `StableIds.scala:306-308` now says "for any VALID person keys (each one ResearcherAnchor.isPersonKey)", and says that an unnormalized key makes `ofCluster` return Left. |
| review-02 **n4** | RESOLVED | `Validation.scala:315-323` describes the either-scheme UNRESOLVED rule (`unlinked` v2 or `provisional` v1, through `isOwnSingleton`) and matches the code at `:332-352`. |
| review #1 **m1** (Spark artifact isolation) | RESOLVED | See the review #1 m1 row below. |

**m2 (enforcement):**
- `SchemaVersions.scala:42` makes `"researcher-metrics-v2"` current.
- `:60` defines `supported = Set(current) ++ stillReadable(this)`.
- `:70-77` defines `ResearcherMetricsV1` and `stillReadable`, which returns `Set(v1)` only for `ResearcherMetrics`.
- `Validation.scala:622` calls `graphIdErrors` (`:638-648`):
  - v1 keeps the non-blank rule;
  - every other version, including v2, an unknown version and a null provenance, requires `ComponentId.isValid` and `CommunityId.isValid`.
- Core has no path-ID record field: `PathId` appears in no record validator.
- Tests: `WireContractSpec:126, :135, :148`; `ValidationSpec:595, :605`.

**m6 (repeated-key test):**
- The test at `ResearcherAnchorSpec:220-241` has four mentions that all normalize to `pell2`.
- The code at `StableIds.scala:705` (`mentionKeys(ms).distinct`, inside `contestedKeysChecked` at `:694`) counts each key once per cluster.
- I checked domain-engineer's reasoning and it holds. Without `.distinct`, `keys` would hold `pell2` four times. `groupBy` gives size 4, which is ≥ 2, so `pell2` is contested. Then `:229` (`isEmpty`), `:230` and `:231` (person-key anchor) fail.
- The opposite regression (deduplicating across the whole run) fails `:240`.
- The permutation test at `:243-265` also catches removing `.distinct`: cluster `c` holds `pell1` twice after normalization.

**m7 (lone surrogates):**
- `isWellFormedUtf16` is at `StableIds.scala:525-535`. `normalizeId` checks it at `:546`, before NFC.
- Every anchor path goes through it: `personKey` `:569`, `personKeyOrNone` `:576`, `isPersonKey` `:588`, `choose` through `checkedPersonKeys` `:629`, and `ResearcherAnchor.isValid` `:597`.
- Mention IDs, policy tokens and the OpenAlex/S2 keys are ASCII. So every hashed anchor field is now well-formed, and UTF-8 encoding of the fields is injective.
- The test at `:269-301` would fail without the check: before the fix, `"dblp-person:Pell\uD800"` was accepted, so `got.head` would be a person-key anchor and `:275`, `:276` and `:294` fail.

**m8 (nulls):**
- `personKey` `:564-569` returns Left for a null source.
- `choose` `:643-655` returns Left for a null collection, a null mention ID or a null key (through `clusterMentionIds` `:608` and `checkedPersonKeys` `:625`).
- `checkedMention` `:660-668` and `checkedCluster` `:671` check each mention and cluster.
- `contestedKeysChecked` `:694` returns Either, and `assign` `:729-745` returns Left because it calls `contestedKeysChecked` first.
- `contestedKeys` `:720-721` throws `IllegalArgumentException` carrying the Left message.
- `choose` and `contestedKeys` now classify linked clusters with the same function (`clusterMentionIds` and `isLinked`), so the disagreement from review-02 is gone. Test `:352`.
- Tests `:304`, `:322` and `:352` would fail on regression: an NPE is not an `IllegalArgumentException`, and a dropped null would not produce `Left("cluster 1: ...")`.

**review #1 m1 (Spark artifact isolation):**
- `LocalSpark.scala:51` sets `.config("spark.sql.artifact.isolation.enabled", "false")`, with the comment at `:47-50`. The key and value are identical to `SparkLocal.scala:33`.
- It is set on the builder before the Windows branch, so it applies on every OS, the same as `SparkLocal`.
- The production session (`SparkAnalytics.scala:54`) is untouched.
- The hang-to-pass evidence (`PipelineSpec:331`, 30/0/0) supports the fix.

### Verification of the v2 ID-format enforcement (Required item 2)

- **v2 rejects malformed IDs.** `ValidationSpec:598-602` covers `cc:1`, blank, `cmp:v1:short`, `cmp:v2:…`, a `cmty` ID in the component field, a null component, and `community:17`, `cmty:v1:ABC` and a `cmp` ID in the community field. `WireContractSpec:148-156` relabels the frozen v1 file as v2 and gets exactly two `MalformedId` errors, at `$.componentId` and `$.communityId`.
- **v1 stays readable under the old rule.** `ValidationSpec:605-610` and `WireContractSpec:44` (round-trip of `wire/v1/researcher-metrics.json`, which is unchanged: it is tracked and absent from the diff). `:150` decodes it to `metricsV1`.
- **Unknown versions are handled safely.** The strict rule applies, and `provenance` (`Validation.scala:156-160`) adds `UnsupportedSchemaVersion`, so the result fails closed. A null provenance also takes the strict branch plus `MissingProvenance`. Tests: `ValidationSpec:611-612` and `WireContractSpec:211-223` (`unknown-v999` for both metrics examples).
- **The frozen v2 example is valid and its IDs come from the core functions.**
  - `communityId` `cmty:v1:2b7819c0b966f7475c624f5a062f52b6` is byte-identical to the frozen vector at `ResearcherAnchorSpec:38-39` (same window 2015-2026, `graph-v1`, `metrics-v1`, `r1`; `Fixtures.scala:310` window).
  - `componentId` `cmp:v1:7c158ca7…` correctly differs from the r1-seeded vector `7e64849a…` (`ResearcherAnchorSpec:36-37`). `ofMembers(r1, r2, r3)` seeds on `r2`, because `"openalex:"` sorts before `"orcid:"` by bytes (`p` 0x70 < `r` 0x72), as the `Fixtures.scala:338-339` comment implies.
  - The JSON is pinned by the round-trip at `WireContractSpec:66-79` and by the formula check at `:135-146`. Formula drift would therefore fail the round-trip.
- **Only the metrics version changed.** The diff changes only `SchemaVersions.scala:42`, and `WireContractSpec:131-132` asserts `supported == Set(current)` for every other kind.
- **Consumers.**
  - Spark stamps `RecordKind.ResearcherMetrics.current` (`Analytics.scala:341`, `SparkAnalytics.scala:376`) and validates through `CoreValidation.check` (`Decoders.scala:240`).
  - No file in `modules/**` or `tests/**` outside core references `researcher-metrics-v1`, `cc:` or `community:` for metrics.
  - Spark's Spark-local IDs pass v2 syntax, which explains why `sbt check` passed. See finding m1 below.

### New findings

#### Critical
None.

#### Major
None.

#### Minor

**m1 (new). Spark writes records labelled `researcher-metrics-v2` whose component and community IDs do not follow the core formula, and they pass validation.**
- **Location:**
  - `modules/spark/src/main/scala/scholarchain/spark/pipeline/Analytics.scala:183-188` and `:225-228` use `SparkIds.Component` and `SparkIds.Community` (`Udfs.scala:121-126`). Their domains are `scholarchain/spark/component/v1` and `scholarchain/spark/community/v1`, and their fields are (gk, policy, label).
  - `Analytics.scala:341` stamps `RecordKind.ResearcherMetrics.current`, which is now `researcher-metrics-v2`.
  - The contract is declared at `SchemaVersions.scala:26-28`: `componentId` must be a core `ComponentId`.
- **Failure scenario:** any Spark run on this tree. A metrics row carries `cmp:v1:<Digest.fields("scholarchain/spark/component/v1", …)>`. It matches `^cmp:v1:[0-9a-f]{32}$`, so `CoreValidation` accepts it as v2. A consumer that recomputes `ComponentId.of(window, policy, seed)`, or joins against core-formula IDs, finds no match.
- **Impact:** the v2 label promises a value domain that the producer does not deliver, and nothing detects it. The old v1 label at least made no claim about the formula. No persisted outputs are known (see review-02 unverified question 1). The impact is bounded because Phase 6 is not yet accepted.
- **Fix:** do this as part of the Spark adoption already routed in review-02 §7:
  - delete `SparkIds` and `localId`;
  - compute `componentId` with `ComponentId.of` or `ofMembers` and `communityId` with `CommunityId.of` (with the configured metric version);
  - add a Spark test that a produced metrics row's `componentId` equals `ComponentId.ofMembers(window, policy, members)`.

  test-engineer adds the matching cross-module assertion. This must be closed before Phase 6 acceptance.
- **Owner:** spark-engineer; test-engineer for the cross-module test.

#### Nit

**n1 (new). The history note is stale about the v1 decision.**
- **Location:** `SchemaVersions.scala:29`.
- **Problem:** it says "Decision on v1 (domain-engineer, pending human confirmation)". The human has decided: v1 stays readable, superseded.
- **Fix:** change it to "human decision (Phase 6 repair-02): v1 stays readable (superseded)".
- **Owner:** domain-engineer.

**n2 (new). A spec header contradicts the new readable-v1 case.**
- **Location:** `WireContractSpec.scala:18`.
- **Problem:** it says "Superseded examples stay in their old directory as history and must be rejected". `researcher-metrics` v1 is superseded but accepted (`:44`, `:148`).
- **Fix:** add "unless SchemaVersions.stillReadable keeps them readable".
- **Owner:** domain-engineer.

### Verified as not findings

- **`contestedKeys` behaviour change.** The signature is unchanged, and it now throws `IllegalArgumentException` on malformed input. The only callers are core tests (`ResearcherAnchorSpec:176-357`). No caller exists in `modules/spark`, `modules/entity-resolution`, `modules/storage`, `modules/rag`, `modules/services` or `tests/**`. Before the change, the same input threw an NPE or was silently misclassified. The behaviour is documented at `:712-718`, and `assign` and `contestedKeysChecked` give an Either. Acceptable.
- **Repair-01 regressions.**
  - `scr:v1` code (`:246-269`) is unchanged.
  - `StableIdsSpec` is not in the diff, so the v1 vectors are still pinned.
  - The anchor rules (precedence, smallest key, fallback, unlinked equals own mention) are unchanged. Linked/unlinked classification is now shared, not altered.
  - The no-collision argument now also covers m7.
  - The UNRESOLVED rule code is unchanged (comment only).
  - The `Records.scala` hunk is identical in both diffs, so repair-02 did not touch it.
- **SchemaVersions file content after the python edit.** No CR bytes, no non-ASCII bytes, valid Scala, and scalafmt 3.9.4 passed inside `sbt check`. The edit target was inside `modules/core/**`. The breach is a process issue only: `domain-engineer.md:39` limits Bash to sbt and read-only git. The human gate should record it as disclosed.
- **Tests would fail on regression.** I checked each fix above: m6 (both directions), m7, m8 (NPE versus IAE, drop versus Left), m2 (strict v2, lenient v1, unsupported v0/v999), and the frozen v2 JSON round-trip.
- **Ownership.** Every tracked change in repair-02 is under `modules/core/**`. The untracked `ResearcherAnchorSpec.scala` and `wire/v2/researcher-metrics.json` are also under `modules/core/**`. The repair-03 change is in `modules/spark/src/test/**`. No production Spark session configures artifact isolation.

### Unverified questions

1. `modules/spark/` is untracked, so I cannot diff it. I verified line 51 and its comment, but not that repair-03 "changed nothing else" in the Spark module. The orchestrator could compare it against a pre-repair-03 snapshot if one exists.
2. `ResearcherAnchorSpec.scala` is untracked. I cannot prove that its frozen hex vectors at `:32-41` were not edited between repair-01 and repair-02. Equality of the `cmty` vector with the independently round-tripped frozen JSON is consistent with them being unchanged.
3. I relied on the orchestrator's statement that `spark.sql.artifact.isolation.enabled` is honoured by the pinned Spark version. The evidence is the hang disappearing; I did not check it against Spark sources.

## 7. Handoff to orchestrator

- **domain-engineer:** n1 (`SchemaVersions.scala:29` stale "pending human confirmation") and n2 (`WireContractSpec.scala:18` header). Both are optional and comment-only.
- **spark-engineer:** new m1, as part of the already-routed adoption. Replace `SparkIds.Component` and `SparkIds.Community` and `Udfs.localId` (`Analytics.scala:183-188, 225-228`; `PathStage.scala:83, 101` for paths) with core `ComponentId`, `CommunityId` and `PathId`, and add a test that metrics-v2 rows carry core-formula IDs. The remaining review-02 §7 items (v2 researcher IDs through `ResearcherAnchor`, run invariants m3 and m4) stay open.
- **test-engineer:** a cross-module assertion that Spark metrics `componentId` and `communityId` equal the core functions' output (with new m1), plus the review-02 §7 items.
- **Human:**
  - (a) Record in the phase-06 `human-gate.md` domain-engineer's disclosed use of `python` through Bash (outside `domain-engineer.md:39`); the resulting file is sound.
  - (b) Do not accept Phase 6 while new m1 is open.
  - (c) Review-02 m5 and n1 are still undecided (out of scope here).

Repair-02 (`modules/core/**`) and repair-03 (`LocalSpark.scala:51`) count as code-reviewed.
