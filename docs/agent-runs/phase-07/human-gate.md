# Phase 7 human gate

Ratified by Ahmad (project architect), 2026-10-29.

> Provenance: this file was drafted by Claude (advisor chat) from the orchestrator's draft and the phase records, at Ahmad's request. Ahmad reviewed and approved it, and the ratification below is his decision.

## Verdict

**ACCEPTED.** Phase 7 (the storage layer: ordinary S3, DynamoDB, Neptune and S3 Vectors loaders and read sides, all against in-process fakes) is ratified as complete, with the scope deviations, decisions, remaining risks and carried-forward items below recorded explicitly.

## Basis for acceptance

- **Foreground `sbt check` gates, all run by the human and verified by the orchestrator:**

  | Gate | File | Result | Tests |
  |---|---|---|---|
  | Fix round | `gate-fixround.md` | EXIT=0 (after a JDK 23 false start, D-10) | |
  | S1 repair round | `gate-s1-repair.md` | EXIT=0 | 1186 passed, 1 canceled (A7) |
  | S2 | `gate-s2.md` | EXIT=0 | 1431 passed, 1 canceled |
  | S3, `clean check` | `gate-s3.md` | EXIT=0 | 1801 passed, 1 canceled |
  | S4, `clean check` | `gate-s4.md` | EXIT=0 | 2058 passed, 0 failed, 1 canceled. core 353, storage 906, entity resolution 153 (+A7), crossModuleTests 419, spark 88, hadoop 139 |
  | Final, `clean check`, after the Hadoop `String.trim` change (`agent-report-25`) | `gate-final.md` | EXIT=0, 1332 s, 2026-10-29 01:49:25, marker FRESH | 2068 passed, 0 failed, 1 canceled (A7). core 353, storage 906, entity resolution 153, hadoop 149, crossModuleTests 419, spark 88 |

- **Code review:** `review-report-01` to `-13`. The last S4 round, `review-report-13-s4.md`, gave APPROVE: 0 critical, major or security findings. Its minors and nits were fixed under D-31 item 3a (`agent-report-22`).
- **Real-Spark pins:** Spark's real output goes through storage for:
  - S3, DynamoDB and Neptune, with Neptune read-back (`test-report-07` to `-12`);
  - S3 Vectors manifest and decode (`test-report-13`);
  - S3 Vectors text writer, loader and query port (`test-report-14`).
- **AWS:** no AWS resource was created, and no AWS call or integration test was run. All store behaviour is tested against in-process fakes.

## Scope deviations

1. **S5 folded into S4 (D-41 item 2).** The "local fakes and integration-test profile" sub-step was not run separately.
   - In-process fakes exist for every store: S3, DynamoDB, Neptune, S3 Vectors and the embedder.
   - The `scholarchain.RequiresAws` tag is defined, and `sbt check` excludes it.
   - No test uses the tag yet. The bounded AWS integration suite is deferred to the Phase 14 combined session.
2. **Amendment A-1 (D-26 item 3).**
   - Not built: DERIVED_FROM and SUPPORTED_BY edges, and Component, Community and Path nodes.
   - Instead, `cmp:` and `cmty:` are per-window Researcher properties, and `pth:` paths stay in ordinary S3.
   - Revisit in Phase 8.
3. **EntityLinkCache stores pairwise MatchDecisions** (D-19 item 1), not mention-to-researcher. That mapping table is deferred.
4. **OpenSearch:** not built (`prompt.md` item 5).

## Decisions made during this phase

D-05 to D-43 in `decisions.md` (human decisions recorded by the orchestrator), plus the auto-applied fixes log under D-31 item 3. Key binding decisions:
- **D-05:** `runScope` is in all four load manifests. Every loader refuses a scope mismatch with zero writes, and bounded and full runs never share a target.
- **D-13:** the core `InputSnapshot` type, and AWS SDK 2.55.8.
- **D-21 / D-22:** after retention, a QuerySession key is free again (`expiresAt <= now`).
- **D-31:** the Neptune column contract (12 STORE, 9 IGNORE), and the standing policies for review findings and reporting.
- **D-32 to D-35:** Neptune RunPointer with a generation compare-and-set; per-window `m_<w>_runId`; "previous run or nothing, never a mix"; one loader per (environment, runScope).
- **D-38 to D-40, S3 Vectors:**
  - one shared pointer per (environment, runScope) across the 5 indexes;
  - indexes are created by Terraform only;
  - embedding-model config keys;
  - `storage.vector_max_rejects`, default 0, with the real value to be set in Phase 14;
  - summary-text objects that `textRef` must resolve to;
  - `WindowNotServed` for windows a run does not cover.

## Manual changes (disclosed, escalation rule 8)

- **D-07: MCP grants ratified in-session.**
  - The metals and context7 MCP grants were made outside agent sessions. The orchestrator found them uncommitted after a restart: `docs/agents.md` (six servers), `.mcp.json`, `.claude/mcp-trust.md`, the `tools:` lines of 10 agents, the `validate-agent-files.sh` regex, and `.claude/skills/`.
  - The human ratified them in-session: "Yes, ratified; proceed."
- **Other constitutional and control files** (`constitutional-files-pending.md`; `close-checklist.md` section 1):
  - agent `model:` lines (D-26, D-27);
  - the `notify.sh` and `session-start.sh` hooks;
  - `.claude/settings.json` hook routes and allow entries (the `sbt --client` entries were reverted per D-10);
  - `ratify-phase/preflight.sh`;
  - `.github/workflows/check.yml`;
  - `scripts/check.sh`.

  None was written by an agent in this phase. Decided per `close-review-table.md` (D-43): rows 1–10 and 12–16 confirmed (including `notify.sh`); row 11 reverted (the six `sbt --client` allow entries removed). Follow-ups before Phase 8 work: factory-engineer adds `.claude/skills/**` to the ownership map and removes the warm-sbt block from `session-start.sh`.
- **Metals files.** Metals generated `project/metals.sbt` files. They are gitignored and exempted from `verifyBuildPins` (D-08).
- **Gates.** The human ran every foreground gate.
  - The first fix-round attempt failed on JDK 23 and was rerun on Temurin 17 (D-10).
  - An orphaned check run whose shell was killed for low memory was not counted (D-10).
- **Auto mode.** It was switched off after the classifier outage (D-36). It was on again in the S4 session; the human approved all reserved decisions in chat regardless.
- **Interrupted agent runs.** Each was inventoried and re-dispatched fresh on the human's go:
  - usage limits: D-07 (spark 2b), `repair-05` (domain), `repair-19` (test), `repair-27` (storage D-34), `repair-28` (storage S4b), `repair-29` (storage D-40, no changes);
  - a stream stall: `repair-23` (storage S2c);
  - the classifier outage: `agent-report-17`.
- **Agent process deviations,** each disclosed in its report:
  - one storage test file edited with a Python heredoc instead of Edit/Write (`agent-report-22`);
  - an early probe was refused by the classifier as "Security Weaken", so probes that mutate production code ran only with the human's approval (backlog note);
  - several `guard-dangerous.sh` false blocks, logged for factory-engineer (backlog).

## Remaining risks (carried forward, not resolved)

- **No real store adapters.**
  - Every adapter is an in-process fake, and no AWS call has been made.
  - Not yet verified on AWS: the real Neptune openCypher forms, the bulk-load CSV semantics (empty cells, Double formatting), DynamoDB Condition-to-expression translation (gap 3), and S3 Vectors filter, distance and IAM semantics.
- **No production Parquet reader** (`GraphRowSource`). That is Phase 12.
- **Concurrent loads.**
  - Multi-loader races are out of scope. The operating rule is one load per (environment, runScope). The per-scope lease is Phase 12.
  - Neptune and vector loads are not transactional. A failed load can leave unserved partial writes ("previous run or nothing").
- **Head-call cost.** The vector loader does one `head` per served summary on every load. Measure it in the bounded profile.
- **Remaining Hadoop `.trim` reads on config** (D-42): RunInputs, SourceNormalizeJob, DblpExtractJob, HadoopPipeline; backlog before Phase 12, since they feed run identity.
- **Run identity includes input paths** (D-14 item 2). Decide on content-only identity before any real run.
- **Two netty versions on one classpath** (D-14 item 4), before any cluster run.
- **Index mode.** ENHANCED vs. CLASSIC, and encryption for the vector bucket. That is Phase 12.
- **Synthetic data.** All Phase 7 data is synthetic fixtures. The real vector reject count is 0 on the fixture only.

## Carried-forward items

See the `decisions.md` "Backlog" section. Main owners:
- **infra-engineer (Phase 12):**
  - S3 Vectors indexes per the storage README spec;
  - the reader/loader IAM split, with the reader needing `s3vectors:GetVectors` to be verified;
  - Neptune read-only IAM;
  - `run-bounded-pipeline.sh`;
  - pinning GitHub Actions to SHAs (if the workflow is kept).
- **storage-engineer (with the real adapters):** gap 3 (TransactWrite, `ALL_OLD`, `AttributeAtMost`); the atomic RunPointer write; the load lease; per-property hashes; relationship property removals.
- **rag-engineer (Phase 8):**
  - deterministic scores, or keep scores out of bundle identity;
  - a distinct query ID per query;
  - reopen read ports after each load;
  - `textRef` is evidence only after the writer has run.
- **service-engineer (Phase 10):** the `EmbeddingModelMismatch` class; the `NoCurrentRun` and `WindowNotServed` mapping.
- **domain-engineer:** a shared `MatchPath` type; the `identityStatus` core enum.
- **build-engineer:** the netty duplication; Q-c `services/assembly` with the SDK; the JDK 17 fail-fast and test `-Xmx` proposals (D-10).
- **factory-engineer:** the guard false-block list.
- **Human:**
  - Q-b, the model-call port vs. an allowlist, before Phase 8;
  - the real `storage.vector_max_rejects` (Phase 14);
  - the bucket layout (Nov 4 integration contract);
  - GitHub MCP credentials (401).

## Evidence reviewed

`prompt.md`; `decisions.md` (D-05 to D-43, the auto-applied fixes log and the backlog); `gate-*.md`; `agent-report-01` to `-24`; `review-report-01` to `-13`; `test-report-01` to `-14`; `repair-01` to `-29`; `proposal-01`; `constitutional-files-pending.md`; `close-checklist.md`; `close-review-table.md`; `gate-final.md`.

## Artifact classification (Phase 7 deliverables)

- **Agent-generated:**
  - `modules/storage/**` (storage-engineer);
  - `modules/core/**` changes (domain-engineer);
  - `modules/spark/**` changes (spark-engineer);
  - `modules/hadoop/**` changes (hadoop-engineer);
  - `modules/entity-resolution/**` changes (entity-resolution-engineer);
  - `build.sbt` and `project/*` (build-engineer, dependency-updater);
  - `tests/**` (test-engineer);
  - `scripts/cleanup-inventory.md` (infra-engineer).
- **Orchestrator-assembled evidence:** `docs/agent-runs/phase-07/*.md` other than this file.
- **Human-authored:** `prompt.md` and its amendment A-1, `human-gate.md`, `commit.txt`, and the decisions recorded in `decisions.md`.

## Ratification

I, Ahmad, ratify Phase 7 of ScholarChain as complete. The scope deviations are deliberate decisions made to meet the Nov 25 deadline, and the remaining risks listed above are accepted as known, not resolved.

Accepted commit hash: recorded in `commit.txt`.
