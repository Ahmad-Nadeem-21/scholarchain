# Review report 04: Phase 11 three-way review (code-reviewer × 3, read-only)

The orchestrator archived this from three final reports on 2026-11-02. It is a summary, not a verbatim copy.

## Verdicts

| Part | Scope | Verdict | Critical / major / minor / nit |
|---|---|---|---|
| 1 | Batch layer: core, hadoop, entity resolution, spark, T-A | **APPROVE** | 0 / 0 / 7 / 5 |
| 2 | Runtime layer: storage, rag, prompts, services, T-B, T-C, T-E | **REQUEST_CHANGES** | 0 / 1 / 5 / 3 |
| 3 | Cross-cutting: ownership, drift, tests, docs, cost | **APPROVE** (assumes the human decides H1 to H3) | 0 / 0 / 7 / 2 |

## Blocking

**P2-M1 (major).** A transient failure of the query-reference write is swallowed in `begin` (`modules/storage/.../QueryRef.scala:207-218`, `QuerySession.scala:848-851`), and nothing in production repairs it.
- **Why the documented repair never happens.** The docs say a retry with the same request ID repairs it. In production every HTTP request gets a new attempt ID (`QueryService.scala:257`, `ServiceBasics.scala:51`), so a retry is a Replay, and a Replay writes nothing. No production code calls `QueryRefs.ensure`.
- **Effect.** An answered query returns 404 on explain for its whole retention, and nothing logs it.
- **The test that pretends otherwise.** `QuerySessionSpec.scala:364-391` "repairs" it only by reusing the request ID.
- **Owner:** storage-engineer, with rag-engineer if the pipeline calls it.

## Non-blocking, by owner

**domain-engineer**
- P1-M1 / P3-m6 (security hygiene): `SnapshotLabel.parse` echoes the rejected value (`SnapshotLabel.scala:68, 81, 85, 88, 98`). Hadoop, spark and ER config readers all reach it.
- P1-M4: the stable-ID impact of the DOI change is understated. Every non-ASCII capital letter in a DOI suffix now keeps its case, not only U+212A and U+0130. Restate the impact for the human, and add a test with U+00C9.
- P1-M5: Hadoop and ER extract DOIs differently (`www.doi.org`, percent decoding). This causes an under-merge in DOI blocking. The fix is a shared core extractor.
- P1-M7: ConfigNoEchoSpec's file-layer test is vacuous, and it has no digits-only sentinel.
- Nits: N3 (format characters are not edge-stripped); N4 (the QueryId vectors are self-derived); N5 (`QueryId.parse` and `normalizeDoi` errors echo the raw input).

**hadoop-engineer**
- P1-M2 (security hygiene): `DblpXmlInputFormat.scala:26` and `BlockingJob.scala:98` echo configured values.
- The snapshot no-echo test, after the domain fix.
- Adopt the shared DOI extractor (P1-M5).

**spark-engineer**
- P1-M3 (security hygiene): `SparkJobSettings.scala:165, 205, 208, 383` echo raw, unescaped values.
- P1-M6: work clusters have no internal-disagreement audit (A–B and B–C accepted, A–C unresolved). This needs a human decision.

**storage-engineer**
- P2-m4: evidence liveness is judged per session, not per incarnation (`EvidenceIndex.scala:431-436`).
- P2-m5: explain does 4 GetItem calls, not the 3 the docs say (`getAudit` re-reads the session).
- P3-m2: the storage README (`:368`, `:390`) still says query ID = session ID.

**rag-engineer**
- P2-m3 (security hardening): default-ignorable letters and marks survive the CONTEXT allow-list (U+3164, U+1160, U+FE0x, U+E01xx, and others). Core's `NameNormalization.isDefaultIgnorable` already defines the set. A possible colon look-alike (U+3164 + U+0307 + U+0323) is unverified (Q1).
- P2-n1: initialise `VisargaLike` eagerly, and pin its size or hash.

**service-engineer**
- P2-m1: a ConflictingContent after `begin` still maps to 409. It should be 500 INTEGRITY_FAILURE. A transient audit failure after ANSWERED returns 503 "use a new key", yet the same key would replay the stored answer.
- P2-m2: fix the RequestDeadline comment. Sync pipeline runs also run on workers, so they carry no deadline. The HTTP reply is still bounded.
- Nits: P2-n2 (the 400 text says "query ID" for job IDs); P2-n3 (an explain IntegrityFailure gives 500); P3-n1 (no explain examples for a malformed or an expired ID).

**test-engineer**
- P3-m1: `Phase9Benchmark.scala:451` weakens the audit oracle to "any `qi:` ID ≠ session ID". It should equal the session's incarnation ID.
- P3-m7: `FaultInjectionLiveSpec` never enforces its USD cap. Its test 16 leaves an item in a real table with the wrong key shape. Tests 15 and 17 are placeholders and must get no coverage credit.
- Nits:
  - P1-N1: the "KNOWN DEFECT" titles now pass.
  - P1-N2: literal invisible characters in DoiDuplicateAdversarialSpec.
- A cross-module test for the M1 scenario that uses a new request ID.

**documentation-engineer**
- P3-m3: the contract claims a `human-gate.md` record that does not exist.
- P3-m4: "by the human's order" is still there.
- P3-m5: stale citations, and section 4.1 omits the `query-ref` and audit item kinds.
- P3-n2: the status line.

## Checked clean (highlights)

- **Spark.** KCore and Bridges are correct, and pipeline output is unchanged. No metric version bump is needed.
- **D-C5 adoption.** No code equates the query ID with the session ID, and legacy `qs:` IDs are handled consistently.
- **Deadline.** It is not lost on the `sc-call` pool.
- **Semantic outage.** It is backed by the bundle.
- **Log redaction.** Only exception class names are logged.
- **Deleted diagnostic.** Deleting the T-D5 diagnostic was justified; ServicesIncarnationSpec covers it.
- **DisplayPrecision.** The fixture change is not a weakening.
- **Ownership.** Every visible changed path is in its owner's tree. git status was truncated for the reviewers, so this is only partly verified.
- **Behaviour tests.** Every Phase 11 behaviour change has a relevant test, except P1-M1 / P3-m6.
- **Gitignore.** No stray artifacts.

## Human decisions raised

1. **H1:** explain of an expired incarnation gives 404, against the ratified Phase 10 rule "410 owner only".
2. **H2:** a null `queryId` in a 202, while the course-spec example shows it populated.
3. **H3:** the retry product and costs. Async jobs carry no deadline. Readiness ignores a vector outage. A context-only query under outage gives a sticky SEMANTIC_CONTEXT_UNAVAILABLE abstention.
4. **P1-M4:** the ID or policy version bump, with the corrected scope.
5. **P1-M6:** whether work clusters need a flag-and-audit.
6. **P3-Q1:** "fails without the change" was argued but never run against the old code. Waive it, or require a stash-and-run.
7. **Classification:** whether P1-M1 to M3 (config echoes) block as security findings.
