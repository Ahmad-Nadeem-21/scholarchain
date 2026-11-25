# Phase 9 human gate

Ratified by Ahmad (project architect), 2026-11-01.

> Provenance: this file was adopted from the orchestrator's draft by Claude (advisor chat) at Ahmad's request. Ahmad reviewed and approved it, and the ratification below is his decision.

## Verdict

**ACCEPTED.** Phase 9 delivers the runtime collaboration-analysis workflow for the local scope, against in-process fakes:
- planner and researcher resolver;
- deterministic metrics, path and community agents over the storage read ports;
- semantic context and the evidence builder;
- typed-claim synthesis with deterministic claim verification and a code-composed answer;
- the audit, persisted beside the session.

The scope deviations, decisions, remaining risks and backlog are listed below.

## Basis for acceptance

### Foreground gate (`gate-final.md`)
`sbt -batch clean check`, run by the human and verified by the orchestrator:
- EXIT=0, with a final `[success]` after 2019 s (Nov 1, 3:11:05 PM) and 0 `[error]` lines.
- 3462 tests passed, 0 failed, exactly 1 canceled (A7).

| Module | Tests passed | Status |
|---|---|---|
| core | 445 | |
| storage | 1066 | |
| rag | 575 | |
| crossModuleTests | 986 | |
| entity resolution | 153 | unchanged |
| hadoop | 149 | unchanged |
| spark | 88 | unchanged |

The marker is FRESH and comes from this run.

### Code review
Four reports:

| Report | Verdict |
|---|---|
| `review-report-01.md` | REQUEST_CHANGES (M1, M2) |
| `review-report-02-rereview.md` | REQUEST_CHANGES (M1-a to M1-d) |
| `review-report-03-d05.md` | REQUEST_CHANGES (F1) |
| `review-report-04-d06.md` | **APPROVE** (0 critical, 0 major) |

After D-07 there was no re-review, because D-07 item 7 found no major.

### Phase 9 gate checks (course spec)

| Gate check | Evidence |
|---|---|
| User text cannot become arbitrary database code | Graph templates are constant text with parameters only. The rank templates are a closed map filled only from pointer window keys matching `^[0-9]{4}-[0-9]{4}$`. The name lookup is parameterized. Vector filters are typed. The planner has an allowlist and grounds every name, year, topic, venue and institution in the question, and refuses query-syntax characters. Verified by review-report-01 focus 1 and by injection tests that inspect the queries executors receive (`PromptInjectionPlannerSpec`, `EndToEndAdversarialSpec`). |
| Ambiguous researcher names do not silently resolve to one identity | A name resolves only from a sole, uncut candidate that is accepted-linked (High confidence) or a single-mention NO_CANDIDATE/REJECTED_ONLY (Low, stated in the answer; D-03 Q-R1). Every other case returns all candidates and abstains. Executor-backed resolver tests run on real Spark output; review focus 2 was verified. |
| Every numerical and path claim has evidence IDs | The model outputs typed claim records only (D-05). Every slot is verified against the cited evidence: values, rank positions, hop and joint counts, windows, IDs, path hops, and type fit. The displayed answer is composed by code from the verified claims, and numbers are shown as the stored value at a fixed precision (D-06). Groundedness rules 2 and 4 report 0 violations over the benchmark. |
| Unsupported claims are removed, weakened or explicitly labelled | VERIFIED claims are stated. PARTIALLY_SUPPORTED claims are stated with a label. UNSUPPORTED and CONFLICTING claims are listed as "Withheld, not stated as fact … (rules: …)". Limitation lines appear only when the bundle backs them (m4). |
| Prompt injection tests pass | Injection through the question, through stored summaries and display names, through every string slot (a 260-claim sweep), and through CONTEXT quotes (m2). Each defence has a non-vacuity control. |
| Deterministic graph retrieval and semantic retrieval are evaluated separately | Benchmark part 2 has 43 questions. Graph retrieval scored 43/43 and semantic retrieval 43/43, each scored separately. The other categories: planning 43/43, resolution 40/40, verification 31/31, abstention 43/43, audit 43/43. Part 1 scored 28/28 planning and 28/28 resolution. |
| Code review returns APPROVE | review-report-04-d06.md |

### AWS
No AWS resource was created and no AWS or model call was made. All behaviour is tested against in-process fakes.

## Report items from the course spec

- **Prompt versions and schemas:**
  - `query-planner-v1` with `query-planner-output-v1`;
  - `answer-synthesis-v3` with `answer-synthesis-output-v2` (typed slots only, no free text, no reasoning field).
  - The manifest is `prompts/runtime/manifest.json`, and the hashes are pinned by tests. Earlier versions are kept on disk as history.
- **Allowed plan operations:** the 11 `QueryOperation` values.
  - INSTITUTION_FILTER always gives an explicit not-supported abstention.
  - TOPIC_FILTER is context only.
- **Identity resolution:** rag agent-reports 04, 14 and 15. Low confidence is limited to the exact Spark combinations (`Identity.scala` lines 168-176 and 412-414).
- **Graph query templates:**
  - the existing four;
  - `mentions-by-normalized-name-v1`;
  - `rank-by-metric-v1:<metric>` for P, C, T, A, M, W, BRIDGE and K_CORE.
- **Verification rules:** typed-slot rules in `VerificationRules.All`.
- **Abstention behaviour:** code-composed, for these cases:
  - clarification needed;
  - same researcher;
  - not supported;
  - evidence over budget, refused, or none found;
  - no context found;
  - "no path within these bounds".
- **Benchmark results:** see the table above.
- **Known failure modes:** see "Remaining risks".

## Scope deviations

1. **The 9e Bedrock reality spike is deferred** to the first item of the Nov 12-14 adapter step (D-07 item 6).
   - The adapter (`BedrockLlmPort`), the opt-in harness (at most 30 calls, a USD 5 cap, both prices required) and `spike-runbook.md` are built.
   - The planner and synthesis prompts have not been run against a real model.
   - Accepting padded numerals is to be decided from the spike's results (D-07 addendum).
2. **The synthesis design was changed from lexical to structural (D-05, Q-V1).** The model's free-text claims, checked by word scanning, were replaced by typed claim records, verified per slot, with a code-composed answer.
   - The change was made after two review rounds in which each lexical patch opened new bypasses (M1 in review-report-01, then M1-a to M1-d in review-report-02). The orchestrator escalated under the non-convergence rule.
   - The 40 tests of the removed text scanners were deleted with that code. `rag-test-count-reconciliation.md` maps each deleted property to its replacement, and review-report-04 confirmed the mapping with no gap.
3. **There is no free-text narrative in answers.** The only model text left is closed limitation codes; CONTEXT lines quote stored, sanitized summaries.
4. **Community analysis is per researcher** (D-02 Q3). Membership lists are not available.
5. **Shortest path is a bounded two-ended search** over the existing templates (D-02 Q2). The answer says "no path within these bounds" unless the search proves that no path exists.
6. **TEMPORAL comparison does not cover bridge score** (D-07 item 3; an explicit limitation line is in the backlog).

## Decisions made during this phase

D-01 to D-08, in `decisions.md`:
- **D-01:** the operating rules carry over; Phase 8 is committed as `750aed1`.
- **D-02:**
  - name normalization moves to core and a storage name template is added;
  - bounded path search;
  - `rank-by-metric` templates;
  - a core QueryAudit record stored beside the session;
  - the topic and institution policies;
  - runtime bounds in core config;
  - query IDs supplied by the caller;
  - the 9e spike step.
- **D-03:**
  - the bedrockruntime dependency is approved;
  - Q-R1: a lone single-mention researcher resolves at Low confidence;
  - Q-R2: an exemption for "no publications in window";
  - Q-C1: a synthesis budget of 24,000 tokens, implemented as 96,000 characters;
  - Q-W1: no window means all served windows, capped;
  - the defaults are accepted;
  - the test JVM heap is capped at 4 GB.
- **D-04:** review before the spike; the human runs the spike.
- **D-05:** the structural claim display.
- **D-06:** the stored value is displayed at a fixed precision, plus fixes m1, m2 and m4.
- **D-07:**
  - the precision table is confirmed (A 2, W 3, bridge 4, counts whole);
  - the exact stored copy is accepted, but padding is not;
  - the backlog items;
  - the carried-over choices are confirmed;
  - the spike is deferred.
- **D-08:** the gate passed, and Phase 9 is accepted.

## Repairs and process incidents (disclosed, escalation rule 8)

- **No manual source edits** by the human or the orchestrator.
- **repair-01:** 9b and T1 were interrupted by an API connectivity error and re-dispatched fresh.
- **repair-02 and later:** a stale sbt lock was removed by the orchestrator four times, each time after checking that only the Metals/Bloop JVMs were running:
  - twice from a finished agent's background waiter loop;
  - once from a harness-killed background wrapper (T5);
  - once after the human stopped JVMs from a probe killed for low memory (D-03 item 1).

  The rule was changed so that sbt runs only in the foreground, and a background run needs a timeout of at least 30 minutes.
- **A lock deleted while held:** in 9-0s1, a storage-engineer command removed the lock while domain-engineer held it. The orchestrator re-verified with a later probe (core 443/0, storage 1014/0).
- **Memory kills:** two runs were killed for low memory before the 4 GB test-JVM cap (D-03 item 9, build-engineer B-1).
- **Guard refusals:** refusals such as `secret-read` false positives on key-like text, `unknown-cwd-target`, `opaque-command-head` and `windows-shell-denied` (wmic) were logged and worked around without retrying a floor-rule variant.
- **The 9e IAM policy:** if the human creates it for the spike, it is a manual change outside Terraform and is to be disclosed here when it is done.

## Remaining risks (carried forward, not resolved)

- **No real model has run the prompts** (9e is deferred). The schema-valid rate, the slot-filling quality, real ID shapes against the slot pattern, token use and the 4-characters-per-token assumption are all unmeasured.
- **The verifier and display are structural, but the answers are templated.** Natural wording is not available.
- **CONTEXT quotes** are labelled data from stored summaries. Look-alike characters can still fake a fact line visually inside the one labelled line (finding 1; to fix in Phase 11 with an allow-list).
- **EVIDENCE_INCOMPLETE is backed by routine top-N cuts** (finding 3). This is conservative, but it can be overstated.
- **The audit record expires with its session** (TTL coupling, 9-0s2). The durable records are the evidence bundle and the S3 answer object.
- **No real adapters yet.** The real Neptune, S3 Vectors and Bedrock adapters, the IAM and the filter semantics are all unverified. Every behaviour so far has run against in-process fakes.
- **The rank templates scan all researchers in a run.** Phase 15 latency testing should cover this.
- **Name normalization depends on the JDK's Unicode tables.** The producer (EMR) and consumer JDKs should match.

## Backlog

- **rag-engineer:**
  - finding 1, an allow-list sanitizer (Phase 11);
  - finding 2, NFKC limited to structural characters;
  - finding 3, a precise backing for EVIDENCE_INCOMPLETE;
  - finding 4, "half away from zero" wording (needs a prompt bump);
  - findings 6 and 7, test tightening;
  - m3, the display-name filter;
  - m5, semantic IDs on fact lines;
  - n1, dead MetricGuard code;
  - Q2, `uncoveredPlanWindows` reading the shown view;
  - Q3, ranking ties;
  - Q4, an explicit limitation line for TEMPORAL on bridge;
  - padded numerals, after the spike.
- **test-engineer:**
  - finding 1b, an independent oracle for the quote sanitizer;
  - finding 5, WINDOW_NOT_SERVED in the sweeps;
  - the rest of m6;
  - review nit n1 is done.
- **domain-engineer:**
  - optional, the vector run ID in QueryAudit (a schema change, needs the human);
  - a per-query total token cap key;
  - a `synthesis_model_version` key.
- **storage-engineer:**
  - n3, `ServiceQuotaExceeded` classified as transient;
  - an optional cost-accumulator helper;
  - the Bedrock adapter verified in the Nov 12-14 step.
- **build-engineer:** the crossModuleTests `update` cache missed `bedrockruntime` until a manual update.
- **factory-engineer:**
  - an sbt lock helper that records the holder's PID;
  - an optional root `.jvmopts` (an ownership gap);
  - the formatter rewriting `\u` escapes in tests;
  - the guard false positives seen in this phase.
- **service-engineer (Phase 10):**
  - the prompt directory path;
  - the answer archive choice;
  - reading QueryAudit;
  - wiring GraphPortProvider refresh after each load.
- **infra-engineer:** a Terraform-managed Bedrock invoke role.
- **Human:**
  - the Nov 12-14 spike, run from `spike-runbook.md`;
  - whether to accept padded numerals;
  - the real `runtime.*` defaults at deployment.

## Evidence reviewed

- **Session records:** `prompt.md`, and `decisions.md` with D-01 to D-08 and its routing notes.
- **Agent reports:** agent-report-01 to -20.
- **Test reports:** test-report-01 to -08.
- **Review reports:** review-report-01, review-report-02-rereview, review-report-03-d05 and review-report-04-d06.
- **Repairs and work orders:** repair-01, repair-02, and the work orders for 9b, 9c, 9d, R-E, R-G, T1, T2 and T3.
- **Supporting records:** `rag-test-count-reconciliation.md`, `spike-runbook.md` and `gate-final.md`.

## Artifact classification

- **Agent-generated:**
  - `modules/core/**` (domain-engineer);
  - `modules/storage/**` (storage-engineer);
  - `modules/rag/**` and `prompts/**` (rag-engineer);
  - `build.sbt` (build-engineer);
  - `tests/**` (test-engineer).
- **Orchestrator-assembled evidence:** `docs/agent-runs/phase-09/*.md`, other than `prompt.md` and the human decisions recorded in `decisions.md`.
- **Human-authored:**
  - the `prompt.md` constraints;
  - the decisions recorded in `decisions.md`;
  - `human-gate.md` and `commit.txt` (still to be written).

## Ratification

I, Ahmad, ratify Phase 9 of ScholarChain as complete for the local scope (in-process fakes). The scope deviations, including the deferral of the 9e Bedrock spike to the Nov 12-14 adapter step, are deliberate decisions made to meet the Nov 25 deadline, and the remaining risks above are accepted as known, not resolved.

Accepted commit hash: recorded in `commit.txt`.
