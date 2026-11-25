# Phase 11 human gate

Ratified by Ahmad (project architect), 2026-11-03.

> Provenance: this file was adopted from the orchestrator's draft by Claude (advisor chat) at Ahmad's request. Ahmad reviewed and approved it, and the ratification below is his decision.

## Verdict

**ACCEPTED.**
- **Phase 11** (adversarial testing and full repository review) is complete for the local scope: in-process fakes, with no AWS call.
- **Phase 12b** (`infra/terraform/**`) is reviewed and ready for a **separate commit**. It has not been planned or applied.

## Basis for acceptance

### Foreground gate (`gate-final.md`)

`sbt -batch clean check`, attempt 03:
- EXIT=0, with a final `[success]` at 3:31:05 AM on Nov 3 (1755 s) and 0 `[error]` lines.
- 4326 succeeded, 0 failed, exactly 1 canceled (A7).
- The marker is FRESH and comes from this run.

| Module | Passed | Phase 10 |
|---|---|---|
| core | 487 | 466 |
| storage | 1143 | 1119 |
| rag | 666 | 644 |
| services | 154 | 144 |
| crossModuleTests | 1469 | 1128 |
| entity resolution | 154 | 153 |
| hadoop | 154 | 149 |
| spark | 99 | 88 |

### Gate attempts that do not count (disclosed)

| Attempt | Failure | Cause | Repair |
|---|---|---|---|
| 01 | `SparkUpstreamWireContractSpec:177` | R-S2's no-echo change removed the name of a missing settings key from its error | R-S3 (spark) names the field without the value |
| 01 | `ServicesRouteBoundaryContractSpec:294` | S-9s's new `QueryRefWarning` import was not on the justified allowlist | T-G (test) updated the allowlist. The import is decided behaviour. |
| 02 | services `QuerySpec` "504 TIMEOUT …" got 200 | A wall-clock flake: a 400 ms sleep against a real 100 ms deadline, plus HTTP client read ordering. It passed 3 of 3 in isolation. | S-10: a deterministic clock and a latch. Assertions unchanged. Then, under D-09, S-11 made the same fix for the `ShellSpec:340` sleep. |

**Why attempt 01 happened.** Both failures came from repairs whose targeted gates did not include the contract suites. That led to the new standing rule below.

### Phase 11 gate checks (course spec)

| Gate check | Evidence |
|---|---|
| No critical or major verified finding remains | Three-way review (`review-report-04`): parts 1 and 3 APPROVE, part 2 REQUEST_CHANGES on P2-M1. The re-review (`review-report-05`) found P2-M1 closed. Its B1 and B2 went to the backlog (D-06) and B3 was fixed (R-H3). |
| Every production behaviour has a relevant test | D-A1 to A3, D-B1, D-C1, D-C2, D-C4, D-C5 (the incarnation query ID), P2-M1 and the no-echo fixes each have feature or regression tests. Each repair is listed in `repair-01` to `-15` and `decisions.md`. |
| All tests pass under their declared profiles | The local profile is green (above). The `RequiresAws` live tests are written and not run (Nov 17-19). |
| No reviewer wrote production code | The code-reviewer reports are read-only. Every fix was made by its owning agent. |
| Repair records identify owners and rerun evidence | `repair-01` to `-15`, `test-report-01` to `-05`, `agent-report-01` to `-06`, `gate-attempt-01` and `-02`, and `decisions.md` D-01 to D-10. |

### Test coverage by the 21 categories

| Categories | Covered by |
|---|---|
| 1 to 9 | T-A: `test-report-01` |
| 10 to 14, plus finding 1b | T-B: `test-report-02` |
| 15 to 21 | T-C: `test-report-03` |

T-C wrote the live AWS variants of categories 15 to 17 (`FaultInjectionLiveSpec`, `RequiresAws`) and did not run them. Only test 16 has real assertions; tests 15 and 17 are placeholders. They are for the Nov 17-19 session.

## Defects found and repaired

| ID | Owner | What |
|---|---|---|
| finding 1 / D-B1 | rag | CONTEXT-quote allow-list, including visarga and Lisu look-alikes (11-0, R-R1) |
| D-A1, D-A2 | domain | DOI: ASCII-only lowercasing, edge whitespace stripped |
| D-A3 | spark | KCore uses a simple graph; Bridges k made consistent |
| D-C1 | rag | Semantic outage gives a `SEMANTIC_CONTEXT_UNAVAILABLE` limitation |
| D-C2 | services | Retries are capped by the request deadline |
| D-C4 | domain, hadoop, spark, ER, storage | Config and CLI errors never echo values (R-D2, R-H1, RD-4, R-S2, R-H2, R-E1, S-9, R-H3) |
| D-C5 | domain, storage, rag, services | The query ID is per session incarnation (`qi:v1:`), with a generation-scoped audit key and the `query-ref#v1` lookup (RD-3, S-4 to S-7, R-R3) |
| P2-M1 | storage, rag, services | The query reference is re-ensured on reachable paths, made visible as the metric `scholarchain_query_ref_missing_total` and the log event `query-ref-missing` (S-8, R-R4, S-9s) |

## Decisions made during this phase

D-01 to D-10, in `decisions.md`:
- **D-01:** the rules carry over.
- **D-02:** the 12a decisions.
- **D-03:** an internal ALB, `api_auth`, and scripts in 12c.
- **D-04:** the 12b repair scope, and M5 as an exception.
- **D-05:** D-C5 option A; B1 to B3; staging never applied.
- **D-06:**
  - B1 and B2 to the backlog, and B3 fixed;
  - explain of an expired incarnation returns 404;
  - the contract goes to v2.
- **D-07 to D-09:** gate attempts 01 and 02 and the timing fixes.
- **D-10:** the gate passed; the standing rule.

## Accepted residuals and exceptions (human-ratified)

1. **Plaintext exceptions** (contract 6.2; `infra/terraform/README.md` R1). M5 (D-04 item 4) covers the API path: an internal ALB, access through SSM port forwarding, and the only plaintext hop inside the VPC. B3 (D-05 item 5) covers EMR intra-cluster traffic: private subnets, short-lived, single-tenant, bounded. There is no end-to-end TLS. Traffic mirroring or a compromised component inside the VPC could read the bearer key.
2. **Operating rule** (D-05 item 2): there is one AWS account, and staging is code only and is never applied in this account. The README (R2) and contract section 10 record it, and this file now does too.
3. **IAM residuals** (README R3 to R8, D-05):
   - tag mutation of untagged resources;
   - the boundary and apply role, operated only by the human, in the foreground, with no IAM bound on instance counts;
   - EC2 actions scoped by Region only;
   - trust-policy content controlled only by plan review;
   - `CreateSecret` with a value;
   - policy sizes estimated, not measured.
4. **Explain of an expired incarnation returns 404** (D-06 item 4). This narrows the Phase 10 mapping. The jobs and evidence routes keep 410 for the owner.

## Scope deviations

- **No AWS call.** The live fault-injection tests and the real adapters are deferred to the Nov 12-14 adapter step and the Nov 17-19 session.
- **The query ID is no longer the session ID** (D-05; this narrows Phase 10 P-3).
- **`queryId` is null in a 202 before the session begins** (S-7). Pending the human's H2.
- **The contract is now `integration-contract-v2`** (D-06).

## Remaining risks (carried forward)

- **No real adapters.**
  - `QueryRef`'s item-equality check against a real DynamoDB round trip is unverified (review-report-05 Q3).
  - The Bedrock and Neptune behaviour is unverified.
- **The 3 × 4 retry product** is pinned, not reduced. The request deadline now bounds it.
- **Async jobs carry no request deadline.** Readiness ignores a persistent vector outage.
- **Two Unicode properties depend on the JDK's Unicode version:** the sanitizer's name-derived visarga set and the DOI normalization.
- **New no-echo tests were not shown failing on the old code.** Their failure there is argued from the old message text.
- **Infra is unplanned.** First-apply checks remain: the ASL shapes, the endpoint policies, EMR without NAT, and Q-a to Q-g.

## Human items still open (not gate blockers)

1. **H2, null `queryId` in a 202;** and **H3:** async job deadlines, readiness under a vector outage, the sticky `SEMANTIC_CONTEXT_UNAVAILABLE` abstention, and the 3 × 4 retry product.
2. **Version bumps:** the work-ID or policy version after the DOI change (review-report-04 P1-M4: every non-ASCII capital letter in a DOI suffix, plus edge spaces). Also a metric version for KCore and Bridges, where the agents and the reviewer advise none.
3. **P1-M6:** a work-cluster internal-disagreement audit, or "out of scope".
4. **The waiver** of the "fails without the change" demonstration.
5. **Scope of D-C4:** whether it covers data-record diagnostics and file paths.
6. **Infra:**
   - whether the account is dedicated (R6 severity);
   - R9 (cleanup's `DeleteHostedZone` reaches every zone in the account);
   - the optional explicit Deny on the state-bucket key;
   - tag the state-bucket key `Environment=shared` if it is customer-managed.
7. **Earlier phases:** D-A2 confirmation, O-A1 (spelling-only DOI duplicates), and the readability of the sanitizer allow-list.
8. **The `human-gate.md` record** of the staging-never-applied operating rule.

## Standing rule (D-10)

A repair that touches messages, routes or wire formats re-runs its contract suites (the affected module's `crossModuleTests` `contracts.*` suites, plus any suite that pins the changed text) before it reports.

## Backlog

- **domain-engineer:**
  - B1 (the `ServicesConfig:375-376` relation message echoes numbers);
  - P1-M4 (restate the DOI ID impact for the version decision, with a U+00C9 test);
  - P1-M5 (a shared core DOI extractor; Hadoop and ER differ on `www.doi.org` and percent-decoding);
  - N3 (format characters at the edges of a DOI);
  - N4 (independent QueryId vectors);
  - the ID-refusal echoes for ORCID, OpenAlex, DBLP, S2 and person keys;
  - optional: tighten `Validation`'s queryId check (a wire change).
- **hadoop-engineer:** adopt the shared DOI extractor; the `DblpExtractJob` path echoes (pending the scope decision).
- **spark-engineer:**
  - B2 (numeric `got $v` at `SparkJobSettings:184, 187, 191`);
  - the stale comment at `:163`;
  - N6 (the "escaped" wording in a spec title);
  - P1-M6 (pending the human);
  - the `Decoders` record echoes (pending scope).
- **entity-resolution-engineer:** the record and cache diagnostics in `ErIo`, `ErContext`, `Adjudication`, and the `GoldEvalCli` paths (pending scope).
- **storage-engineer:**
  - P2-m4 (evidence liveness judged per incarnation);
  - P2-m5 (explain re-reads the session; docs say 3 reads);
  - N1 (strengthen the `DynamoRunLoaderSpec` pin);
  - N2 (a reference integrity conflict at begin wedges the key until TTL);
  - N4 (stale Scaladoc in QueryRef and QuerySession);
  - Q3 (item equality on a real DynamoDB round trip, in the adapter step);
  - the session-ID echoes through `ObjectStoreRules.show`.
- **rag-engineer:**
  - P2-m3 (drop default-ignorable code points in CONTEXT quotes, and run the T-B oracle);
  - P2-n1 (initialise `VisargaLike` eagerly and pin it);
  - N3 (carry `transient` in `QueryRefWarning`);
  - N5 (report the best-effort `recordFailure` status);
  - the Phase 9 backlog items still open.
- **service-engineer:**
  - P2-m1 (a post-begin ConflictingContent should give 500 INTEGRITY_FAILURE; the post-ANSWERED audit failure text);
  - P2-n3, P3-n1 (explain examples for malformed and expired IDs);
  - N7 (the `Resilience:257-258` comment);
  - `RefreshSpec:130` (an injectable scheduler);
  - the Phase 10 backlog (m2, m3, n1, F5, F6, F8, N1).
- **test-engineer:**
  - P3-m7 (`FaultInjectionLiveSpec`: enforce the USD cap, fix test 16's key and cleanup, no coverage credit for tests 15 and 17);
  - P1-N1, N2 (rename the KNOWN DEFECT titles; build characters from code points);
  - tests that pin a null queryId in a 202 and a sync 409 without one, once the human decides.
- **documentation-engineer:**
  - the stale prevent_destroy text in contract 3.3 and 4.1;
  - the changelog order;
  - P3-m5 (stale citations; section 4.1 item kinds).
- **infra-engineer:**
  - m-a (`revoke_rules_on_delete` on the EMR security groups);
  - m-b and F4 (test strength);
  - n-a (the tf-* role protections);
  - Q-a, Q-c, Q-d, Q-e, Q-g (verify at the first apply or the destroy rehearsal);
  - a hosted-zone inventory in `scripts/cleanup.sh` (12c);
  - 12c scripts by Nov 8.
- **factory-engineer:**
  - write the D-10 standing rule into the agent files;
  - a lock helper (the stale locks this phase);
  - the guard false positives seen in this phase (`opaque-redirect-target` for a variable defined in the same command, `unknown-cwd-target` for `rmdir`/`sed` after `cd`, and `secret-read` on `each.key` and `b.key`);
  - restate the escalation rule-6 thresholds against the USD 50 budget.
- **build-engineer:** none new.

## Evidence reviewed

- **Session records:** `prompt.md`, `decisions.md` D-01 to D-10.
- **Agent reports:** `agent-report-01` to `-06`.
- **Test reports:** `test-report-01` to `-05`.
- **Repairs:** `repair-01` to `-15`.
- **Reviews:** `review-report-01` to `-05`.
- **Gate:** `gate-attempt-01`, `gate-attempt-02`, `gate-final`.
- **D-07 to D-10 progress entries:** R-S3, T-G, S-10, S-11 and the rag timing sweep. These are summarized in `decisions.md`, with no separate report files.

## Artifact classification

- **Agent-generated:**
  - `modules/core/**` (domain);
  - `modules/hadoop/**` (hadoop);
  - `modules/entity-resolution/**` (ER);
  - `modules/spark/**` (spark);
  - `modules/storage/**` (storage);
  - `modules/rag/**` (rag);
  - `modules/services/**` (services);
  - `tests/**` (test);
  - `docs/integration-contract.md` (documentation);
  - `infra/terraform/**` (infra; separate commit).
- **Orchestrator-assembled evidence:** `docs/agent-runs/phase-11/*.md`, except the human decisions recorded in `decisions.md` and the constraints in `prompt.md`.
- **Human-authored:** the `prompt.md` constraints, the decisions in `decisions.md`, and `human-gate.md` and `commit.txt` (still to be written).
- **No manual source edits** were made by the human or the orchestrator.
- **Process incidents:**
  - 2 probe runs were killed for low memory, and the human stopped the orphaned JVMs;
  - several stale locks were removed by the orchestrator after checking that only the Metals JVMs were running;
  - 1 agent was terminated by a network error and resumed.

## Ratification

I, Ahmad, ratify Phase 11 of ScholarChain (adversarial testing and the full-repository review) as complete, and the Phase 12b Terraform (infra/terraform, committed separately, never planned or applied) as reviewed. Ratified with it: the M5 (API) and B3 (EMR intra-cluster) plaintext exceptions, the rule that staging is code-only and never applied in this account, and the accepted IAM residuals. The scope deviations are deliberate decisions made to meet the Nov 25 deadline, and the remaining risks above are accepted as known, not resolved.

Accepted commit hash: recorded in `commit.txt`.
