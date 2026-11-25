# Phase 6 review report 02: code-reviewer, focused review of the repair-01 `modules/core/**` diff

Assembled by the orchestrator from the subagent's final report, verbatim. It is agent-generated and is not a human decision.

## Scope and inputs given to the reviewer

The reviewer was given:
- the uncommitted repair-01 diff under `modules/core/**`, saved by the orchestrator as `git diff -- modules/core` (596 lines);
- the untracked `ResearcherAnchorSpec.scala`, to be read in full;
- `repair-report-02.md`, to be verified against the code rather than trusted.

It was asked to grade the six risks domain-engineer flagged, each as blocking or advisory, and to review independently. It had today's `sbt check` evidence for this tree (exit 0, core 250/250, marker FRESH) but could not rerun it.

The harness indented every line by two spaces, and that indentation has been removed. Nothing else is changed.

## Human decisions after this review (2026-10-13)

The human's next work order recorded these decisions:
- **m1:** no record schema bump for `scr:v2`, because it is not a wire-format change and the ID is self-describing. Add a one-line history note to `SchemaVersions.scala`.
- **m2:** enforce the component, community and path ID syntax in `Validation.scala`, with a new frozen example and a bump to `researcher-metrics-v2`.
- **m6, m7, m8, n2, n3, n4:** fix in repair-02 (domain-engineer).

The human did not decide m5 or n1 in that work order.

---

## 1. Summary

**Verdict: APPROVE**

I reviewed the Phase 6 repair-01 diff under `modules/core/**`. That covers the tracked diff at `...\scratchpad\core-repair01.diff` (596 lines), checked against the current `StableIds.scala`, `Records.scala`, `Validation.scala` and `ValidationSpec.scala`, plus the untracked `ResearcherAnchorSpec.scala`, which I read in full (299 lines, 19 tests). I also checked domain-engineer's summary in `docs/agent-runs/phase-06/repair-report-02.md` claim by claim.

The scr:v2 anchor rule, the contested-key rule, the fallback, the cmp/cmty/pth IDs, and the UNRESOLVED rule change are correct. The no-collision argument holds for `ResearcherAnchor.assign`, apart from one input that DBLP XML cannot produce (m7). `scr:v1` behaviour is unchanged. I found no critical or major defects. The six flagged risks are advisory, and three of them need a human decision. Domain-engineer's summary matches the code at every file:line I checked. The only error is one inaccurate equality claim (n3).

## 2. Artifacts changed

None (read-only reviewer).

## 3. Tests/commands run

None (no Bash). Evidence I relied on:
- The orchestrator's `sbt check` result from 2026-10-13: exit 0; core 8 suites, 250 tests, 0 failed; all 19 `ResearcherAnchorSpec` tests passed; marker FRESH; repository 853 tests, 0 failed, 1 pre-existing canceled.
- `repair-report-02.md` and the diff file.
- Files read: `StableIds.scala` (full), `ResearcherAnchorSpec.scala` (full), `Validation.scala` 1-199, 280-369 and 600-639, `SchemaVersions.scala` (full), `Records.scala` 330-374, `Fixtures.scala` 47-53, `.claude/agents/domain-engineer.md` (law 5), `ErNormalize.scala` 237-245, `Udfs.scala` 50-130, and the wire examples under `modules/core/src/test/resources/wire/`.

## 4. Gate status

`APPROVE`. Critical 0, major 0, minor 8, nit 4.

## 5. BLOCKED-ON

None for the verdict. Three human decisions are still open (section 7).

## 6. Open issues

### Critical
None.

### Major
None.

### Minor

**m1 (risk 1). No schema-version bump for the `scr:v2` value domain. Advisory, not blocking.**
- **Location:** `StableIds.scala:321`; `SchemaVersions.scala:6-9, 23-48`.
- **Failure scenario:** A validator built before this change reads a record whose `researcherId` is `scr:v2:...`. It returns `MalformedId`.
- **Impact:** Old readers fail closed on new data. A v2 ID is never misread as v1, because the prefix and hashing domain differ.
- **Reviewer decision:**
  - This is not a record wire-format change under `SchemaVersions.scala:6-9`. The JSON shape, field names, types and nullability are unchanged, and the field still means a researcher identity.
  - The ID formula change is versioned in the value itself (`scr:v2`), which is exactly what `StableIds.scala:18-21` prescribes ("A change to any formula is a new ID-scheme version (v2)").
  - No v2 data and no older deployed reader exist.
  - Bumping every kind that carries a researcher ID (authorship, canonical-researcher, publication-team, coauthor-edge, researcher-metrics, graph-node, evidence-bundle and others) would add no information and would invalidate the frozen examples.
  - Law 5 also says "never silently change meaning". So the decision must be written down.
- **Fix:** Add a version-history entry to the `SchemaVersions.scala` doc. It should say that researcher-ID fields now accept `scr:v2`, give the rationale, and state that no record kind is bumped. Do this only after the human confirms.
- **Owner:** domain-engineer. Human decision.

**m2 (risk 3). Component and community IDs are checked only for non-blank. Advisory.**
- **Location:** `Validation.scala:619-620`; frozen example `modules/core/src/test/resources/wire/v1/researcher-metrics.json:11-12` (`"cc:1"`, `"community:17"`).
- **Failure scenario:** A `ResearcherMetrics` record with `componentId = "anything"` passes validation. Nothing in core calls `PathId.isValid`; core has no path-ID record field.
- **Impact:** The m10 contract is not enforced at the record boundary, and the frozen v1 example uses a shape that conflicts with the new IDs. Tightening would not catch formula drift anyway (see n1): the old Spark scheme also matched `^cmp:v1:[0-9a-f]{32}$`.
- **Fix:** If the human wants enforcement:
  - use `ComponentId.isValid` and `CommunityId.isValid` at lines 619-620;
  - add `researcher-metrics-v2` with a new frozen example and a readability decision for v1. This one is a real value-domain narrowing, so it does count as a wire-format change.
  - Otherwise, record why the validation stays open.
- **Owner:** domain-engineer. Human decision.

**m3 (risk 4). Nothing stops a run from mixing v1 and v2 researcher IDs. Advisory.**
- **Location:** `StableIds.scala:312-314, 321`; `Validation.scala:341`.
- **Failure scenario:** Spark emits `unlinked` (v2) for clustered mentions but keeps `provisional` (v1) for UNRESOLVED ones, or the reverse. Every record still validates.
- **Impact:** The same person can appear under two scheme families in one run. Graph nodes and edges split. This is not a collision.
- **Fix:** No per-record core change is needed. Add a run-level output invariant: every `scr:` ID produced in a run satisfies `ResearcherId.isAnchored`.
- **Owner:** spark-engineer (invariant in the stage) and test-engineer (cross-module test).

**m4 (risk 5). `ofCluster` trusts its caller to pass only uncontested keys. Advisory for core; must be enforced during Spark adoption.**
- **Location:** `StableIds.scala:283-298`. Verified that it is `ResearcherId.ofCluster`, not `ResearcherAnchor.ofCluster`. Only `ResearcherAnchor.assign` (`:621-638`) applies the whole rule.
- **Failure scenario:** Spark computes contested keys per partition or per window instead of over the whole run. Two linked clusters then anchor on the same key and get the same `scr:v2` ID.
- **Impact:** Silent merge.
- **Why advisory here:** A per-cluster function cannot check a run-wide property.
- **Fix:**
  - spark-engineer adds an output invariant: each researcher ID maps to exactly one cluster, and the run fails if any is shared.
  - test-engineer adds a known-graph equivalence test: Spark anchors equal `ResearcherAnchor.assign`.
  - Optionally, domain-engineer adds a core helper that checks anchor uniqueness over a run.
- **Owner:** spark-engineer, test-engineer (optionally domain-engineer).

**m5 (risk 6). Entity resolution and core normalize DBLP keys differently. Advisory.**
- **Location:** `ErNormalize.scala:241-244` (`trim`, ASCII `\s+`, no NFC) versus `StableIds.scala:521-529` (NFC, `(?U)\s+`, `strip`, control characters rejected). Hadoop's `sameSourceAuthor` also uses exact string equality (`Records.scala:251`).
- **Failure scenario:** A DBLP key appears in NFD form in one ACCEPTED cluster and in NFC form in another. Entity resolution treats them as two keys; core treats them as one key and marks it contested. Both clusters fall back to mention anchors, and their IDs change when this happens.
- **Impact:** Unstable anchors, but no over-merge. I checked both directions:
  - Core is never finer than entity resolution: ASCII whitespace is a subset of `(?U)\s`, and NFC only merges keys.
  - The one case where entity resolution keeps a key that core drops (a leading or trailing ASCII control character that `trim` strips) yields no core key, so no anchor is guessed.
- **Fix:** Either the human accepts the divergence, or entity-resolution-engineer delegates `dblpPerson` to core's `ResearcherAnchor.normalizeId(DblpPerson, _)`. That would change entity-resolution features, so it needs an entity-resolution policy-version bump and a fresh gold-set evaluation.
- **Owner:** entity-resolution-engineer. Human decision.

**m6. No test covers the most common anchoring case: one linked cluster whose mentions share one key.**
- **Location:** `ResearcherAnchorSpec.scala:172-211`; code at `StableIds.scala:610` (the per-cluster `.distinct`).
- **Failure scenario:** Delete `.distinct` at `:610`. A cluster of three DBLP mentions that all carry `Pell Ruskin 0002` then counts that key twice, marks it contested against itself, and never anchors on it. Every current test still passes. I checked every cluster built in the spec: none has two mentions carrying the same, or the same after normalization, key. No other test calls `assign` or `contestedKeys`.
- **Impact:** `assign` is the reference implementation Spark must match, so a regression here would go undetected.
- **Fix:** Add a test where one linked cluster has several mentions with equal keys, including keys equal only after normalization (`"Pell Ruskin"` and `" Pell  Ruskin"`). Assert that the key is not contested and that the cluster anchors on it. Also add a cluster-order permutation test for `assign`.
- **Owner:** domain-engineer.

**m7. Two different person keys can produce the same ID through UTF-8 replacement of lone surrogates.**
- **Location:** `StableIds.scala:523-529` (DBLP keys accept unpaired surrogates), `:43` (`getBytes(UTF_8)` turns a malformed character into `?`), `:68-77` (CanonicalOrder compares the same bytes).
- **Failure scenario:** Keys `dblp-person:Pell\uD800` and `dblp-person:Pell?` are different Java strings, so `contestedKeys` (`:613`) treats them as two uncontested keys in two clusters. Their encoded bytes are identical, so both clusters get the same `scr:v2` ID. `smallest` (`:569-570`) also becomes order-dependent on such ties.
- **Impact:** This breaks the documented no-collision guarantee (silent merge). It is practically unreachable today: XML 1.0 forbids surrogate characters, and OpenAlex and S2 keys are ASCII-validated.
- **Fix:** In `normalizeId`, reject any value that is not well-formed UTF-16 (for example, one that fails a strict UTF-8 encode). Add a test.
- **Owner:** domain-engineer.

**m8. Null inputs throw or are silently dropped instead of being rejected.**
- **Location:** `StableIds.scala:537`, `:584-587`, `:608`.
- **Failure scenarios:**
  - `AnchorMention(m, null, Some("x"))` reaches `personKey(null, …)`. `namespaceOf(null)` returns None, then `source.wire` at `:537` throws an NPE. `assign` throws instead of returning Left.
  - A cluster such as `[null-id mention, m1]` counts as linked in `contestedKeys`, because 2 distinct values include null. `choose` filters the null out and treats the cluster as unlinked. The two functions disagree, which can mark a key contested for no reason. That direction is safe.
  - `choose` silently drops null mention IDs, which goes against "rejected, not defaulted".
- **Impact:** Caller errors are not reported cleanly. Spark's `personKeyOrNone` path is null-safe.
- **Fix:** Return Left for a null mention, mention ID or source in `assign`, `contestedKeys` and `choose`. Avoid dereferencing `source` in the `:537` message.
- **Owner:** domain-engineer.

### Nit

**n1 (risk 2). `cmp:v1:`, `cmty:v1:` and `pth:v1:` reuse Spark's prefixes and version tokens with different formulas. Advisory; acceptable now.**
- **Location:** `StableIds.scala:883, 930, 969` versus `Udfs.scala:121-129`.
- **Verification:**
  - `modules/spark/` is untracked.
  - Outside untracked or orchestrator paths, the only files that mention these prefixes are core and the untracked `modules/spark/README.md`.
  - The test resources contain none of them.
- **Remaining risk:** This reuse goes against the header rule at `:18-21`. It is safe only if no Spark output with these prefixes survives anywhere (see the unverified questions).
- **Fix:** Note the reuse in the phase-06 `human-gate.md` (human).
- **Owner:** human. spark-engineer deletes `SparkIds` and `localId`.

**n2. Header comment is out of date.** `StableIds.scala:18-21` still says hashed IDs have the form `<prefix>:v1:`. Fix: mention `scr:v2`. Owner: domain-engineer.

**n3. Doc claim does not hold for every input.**
- **Location:** `StableIds.scala:303`, repeated in repair-report-02 §5.
- **Problem:** The doc says `unlinked` is "Equal to `ofCluster(policy, anyKeys, Vector(mentionId))`". That is false when `anyKeys` contains a key that is not normalized: `choose` returns Left at `:593-594`.
- **Fix:** Change "any keys" to "any valid person keys".
- **Owner:** domain-engineer.

**n4. Comment no longer matches the rule.** `Validation.scala:315-320` (the PROVISIONAL POLICY comment) still says UNRESOLVED maps only to `ResearcherId.provisional`. Fix: update it to the either-scheme rule. Owner: domain-engineer.

### Verified as not findings
- **v1 unchanged.** `IdSyntax.hashed(prefix)` delegates to `hashed(prefix, 1)` and builds the same regex. `scholarchain` and `provisional` code is unchanged; only their docs changed. The v1 frozen vectors in `StableIdsSpec.scala:23,27` are still pinned. `isValid` accepts v1 or v2 (`:321`), and `scr:v3` is rejected (`ResearcherAnchorSpec:224`).
- **Domain separation.** `Digest.encode` is length-prefixed, so the encoding is injective. Each scheme has its own domain (`researcher/v2`, `component/v1`, `community/v1`, `path/v1`), and spec `:290-298` checks they are distinct. The AnchorKind wire value (`person-key` or `mention`) is hashed in. Spec `:44-49` and `:236-277` tie each frozen hex to the documented encoding.
- **No-collision argument (apart from m7).** Uncontested keys belong to at most one linked cluster (`:605-615`). Mention anchors are unique because `assign` rejects a mention that appears in two clusters (`:622-624`). The two anchor kinds are domain-separated.
- **`choose` is deterministic.** It deduplicates, takes the best rank and then the CanonicalOrder minimum. Spec `:111-122` covers permutations and duplicates. `rank` is finite because keys are checked before ranking.
- **Precedence** is dblp-person, then openalex-author, then s2-author (`:498-502`), as the human decided.
- **UNRESOLVED rule** (`Validation.scala:329-349`):
  - A missing policy version still gives `Inconsistent`.
  - Either the own v1 or the own v2 singleton is accepted.
  - A null researcher ID makes `isOwnSingleton` return false, which leads to `IdMismatch`.
  - Another mention's ID, a key-anchored ID, or a different policy is rejected (`ValidationSpec:573-592`).
- **NFD test is genuine.** Grep found combining characters U+0308 and U+030A in spec lines 85 and 93.
- **No invented keys.** The keys come from `AuthorMention.sourceAuthorId` (`Records.scala:86`), which Hadoop carries (`DblpNormalizer.scala:111`, `WorkBuilder.scala:123`, `SourceNormalizers.scala:294`).
- **Ownership.** Every change is inside `modules/core/**`.
- **Summary versus code.** Every file:line in repair-report-02 that I checked (StableIds `:204, :207, :278-281, :286-298, :305-314, :321, :498-513, :516-545, :554-558, :580-615, :622-633, :863-994`; Validation `:329-349, :619-620`; Spec `:29-42, :175-177, :188-199, :224`; ErNormalize `:241-244`; Udfs `:57-65, :104-129`) matches the code. The only exception is n3.

### Unverified questions
1. Did any Phase 6 Spark run, local or bounded, write `cmp:v1`, `cmty:v1` or `pth:v1` outputs to S3 or another persistent location? I can see only the working tree.
2. Risk 9 in the summary: can entity resolution ACCEPT DBLP homonym keys (`... 0001` and `... 0002`) into one cluster? If it can, the anchor silently takes the smaller key. This is for entity-resolution-engineer to answer; I did not verify it.
3. Spark currently selects `sourceAuthorId` and the work's `sourceDataset` (summary cites `Identity.scala:51, 59`). I confirmed only line 59.

## 7. Handoff to orchestrator

- **domain-engineer:**
  - m1: record the decision in the `SchemaVersions.scala` history, after the human decides.
  - m2: tighten validation and bump to `researcher-metrics-v2` only if the human approves.
  - m6: add the tests described.
  - m7: reject malformed UTF-16.
  - m8: reject null inputs.
  - n2, n3, n4.
- **spark-engineer** (adoption, which is still the blocked-agent rerun):
  - Replace `Udfs.researcherIdOf` (`:57-65`) with a v2 path: `personKeyOrNone`, run-wide contested keys, then `ofCluster` or `unlinked`.
  - Delete `SparkIds` and `localId` (`:104-129`). Call core `ComponentId`, `CommunityId` and `PathId` instead (`Analytics.scala:183-188, 225-228`; `PathStage.scala:83, 101`).
  - Add a configured metric version.
  - Update the docs and fixtures: `Identity.scala:19-24`, `README.md:46-47, 137`, `PipelineSpec.scala:92`, `testkit/Fixture.scala:416`.
  - Add output invariants: researcher IDs unique per cluster (m4), and every `scr` ID `isAnchored` (m3).
- **test-engineer:**
  - Update `tests/integration/.../SparkPipelineFixture.scala:46` and `SparkPipelineAdversarialSpec.scala:332`.
  - Add a known-graph test that Spark anchors equal `ResearcherAnchor.assign`, including contested and repeated-key clusters.
  - Add a run invariant: no researcher ID is shared across clusters, and there are no v1 IDs.
- **entity-resolution-engineer:** m5 alignment, only if the human chooses it (needs an entity-resolution policy bump and gold-set re-evaluation). Unverified question 2.
- **Human decisions needed:**
  - (a) m1: confirm that no record schema bump is needed for `scr:v2`. I recommend no bump, recorded in the history.
  - (b) m2: whether to enforce the cmp/cmty syntax through `researcher-metrics-v2`.
  - (c) m5: accept the DBLP normalization divergence or have entity resolution align with core.
  - (d) n1: accept the prefix reuse and record it in `human-gate.md`. Answer unverified question 1 before accepting.

Repair-01 can count as code-reviewed for `modules/core/**`. It stays open until spark-engineer and test-engineer have adopted the new contracts.
