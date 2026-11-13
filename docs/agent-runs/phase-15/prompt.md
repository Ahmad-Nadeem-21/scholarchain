PHASE 15 — STEP 0 WORK ORDER (planning only)

FIRST ACTION: Save this entire message verbatim to docs/agent-runs/phase-15/prompt.md.
That is the ONLY file you may write in Step 0. No other edits, no commits, no AWS calls.
When the report is delivered, STOP and wait for my approval.

== CONTEXT ==
- Phases 0-14 done and committed. HEAD = 3a4eb1b (Phase 14 cost fix). Phase 14 closed
  (accepted for dev, scope (b)): close commit bd1adbb, commit.txt 956c07f.
  Evidence: docs/agent-runs/phase-14/human-gate-close.md,
  reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md.
- AWS now: session stack destroyed (no VPC/endpoints/ALB/Neptune/instances). Data tier
  retained: S3 buckets, DynamoDB, S3 Vectors indexes, ECR, KMS, secrets, SQS.
- Phase 14 smoke (e33dcc9): healthz/readyz/auth/idempotency/graph-node/graph-neighbors PASS
  in both windows; query-answered ABSTAINED and claim-evidence FAIL (D-07). Graph 31 nodes /
  50 edges, 19 vectors (fixture only).
- Bedrock: Titan Embed v2 works. Nova 2 Lite reachable but planner/synthesis abstain (D-07).
  Claude Haiku access denied (support case open). Do not plan on Haiku being available.
- Runtime is CONSOLIDATED (api + worker services), not the spec's per-component layout.
  Map every spec experiment onto our actual services and say where that changes the design.

GAPS vs the course spec (ranked; Phase 15 must close 1-4):
 1. No real dataset retrieved (all manifest snapshot_date = PENDING; samples only). Core
    requirement: real DBLP + >=3 linked datasets, >=100k works.
 2. Hadoop/Spark never ran on EMR (Phase 4/6 gates were local only). EMR never deployed.
 3. LLM abstains (D-07). Core requires an evidence-backed answer.
 4. Vectors: 19 vs required >=10,000.
 5. Minor (Phase 17 unless trivially closable): gold set 168 < 200; benchmark 28 < 30
    (part2 empty); docs/agent-runs/phase-12/prompt.md missing; README lacks agent catalog,
    "Reproducing the agentic workflow" section, student identity.
 6. Phase 15 experiments not started (no experiments/ or load-tests/ dirs).

Phase 14 doc corrections (PROPOSE ONLY, apply later as a separate change set):
 - human-gate-close.md line 44: Neptune was avg 1.6 NCU, not "pinned".
 - Remove/replace the "offset by credits" cost line: the Free Tier USD 100 credit EXPIRED
   2026-11-04, so Phase 14 usage (~USD 10-17) is likely real spend.

== BUDGET ==
- Hard cap USD 50 total for the project. Assume Phase 14 already consumed ~USD 10-17 real.
- Thresholds: USD 8 per AWS session; USD 20 for all of Phase 15; USD 50 total.
- Neptune: dev max capacity 2 NCU (propose the Terraform change + alarm window fix).
- Every experiment needs a USD estimate with the unit prices you used, a hard stop
  condition, and teardown at session end. Prefer the cheapest compute that satisfies the
  rubric (e.g. compare EMR Serverless vs EMR on EC2 with spot/small instances).

== READ THE SPEC ==
Read the Phase 15 section (and Phase 16 gate dependencies) of the course spec README at
github.com/0x1DOCD00D/ScholarChain (or a vendored copy in the repo if one exists). Treat it
as authoritative for experiments A-F, experiment rules, the scaling table, and the gate.
Quote section names, not long passages.

== STEP 0 DELIVERABLE: report on (a), (b), (c) ==
(a) D-07 FIX
  - Root-cause why Nova 2 Lite planner/synthesis abstain, using code + existing logs and
    reports only (no live calls). Check: prompt format vs Nova's Converse schema, response
    parsing/JSON extraction, max tokens/stop sequences, evidence threshold/abstain logic,
    retrieval returning too little evidence with 19 vectors.
  - Proposed fix, files, tests (unit + contract; D-10 applies if wire format changes),
    and the exact live verification I should run. Fallback plan if Nova stays unusable.

(b) REAL-DATA RETRIEVAL PLAN
  - DBLP + >=3 linked datasets named in the spec: source URLs, licenses, download sizes,
    join keys, subset strategy reaching >=100k works, where the download runs (my machine
    vs direct-to-S3), manifest snapshot_date population.
  - Embedding plan for >=10,000 vectors: count, Titan v2 cost, batching, S3 Vectors load.
  - Graph load size vs Neptune 2-NCU limit.

(c) EMR READINESS
  - Hadoop -> Spark pipeline on EMR: which jobs, inputs/outputs, packaging, cluster type
    and size, runtime and USD estimate.
  - FULL IAM action list needed (bootstrap diff for tf-plan/tf-apply/ops-read/tf-cleanup),
    including logs:DescribeLogGroups for ops-read.
  - Scaling policies for experiment C (worker scale-out/in), Neptune 2-NCU max, alarms.

For each of (a)(b)(c): time estimate, USD estimate, risks, files to touch, owning
subagents, gate plan. Then: updated schedule against the dates below, a numbered list of
decisions you need from me, and the list of AWS commands I will run (you never run them).

Schedule to validate:
 - Nov 12: D-07 fix, dataset plan, EMR/IAM audit (local) + gate
 - Nov 13-14: experiment A — real data -> EMR Hadoop->Spark -> load (>=10k vectors) ->
   real evidence-backed answer (close Phase 4/6/8 deferrals as gate addenda)
 - Nov 15-17: C (worker scale-out/in), F (DLQ + task kill + incident report),
   D (load), E (retrieval modes); B only if budget allows
 - Nov 17-19 Phase 16; Nov 19-23 Phase 17; Nov 24-25 buffer. Due Nov 25, 11 PM CST.

== EXPERIMENT RULES (for the plan) ==
Each experiment: hypothesis, metric(s), procedure, expected result, USD estimate, stop
condition, teardown, evidence paths under experiments/<id>/ and load-tests/, report file.
No result may be claimed without a raw artifact (logs, metrics export, or command output).

== STANDING RULES ==
- No AWS calls by agents. I run every AWS command in Git Bash.
- One code-reviewer pass per change set; only critical/major/security findings block.
- D-10: wire-format repairs re-run the contract suites.
- One foreground `sbt -batch check 2>&1 | tee .ops/gate.log` per phase on an idle machine.
- Stop on usage limits. Append to decisions.md only with the Edit tool.
- Orchestrator doc edits get stashed around applies; tree must be clean at plan time.
- package.sh tags HEAD and task defs use the plan commit: never commit between package
  and plan.

== KNOWN BACKLOG (fix when touched, else Phase 17) ==
outputs.json indentation; package/plan commit coupling; smoke-test port check (local Apache
owns 8080, use --local-port 18080); cleanup report stale tagging listings; ops-read lacks
logs:DescribeLogGroups; neptune-capacity alarm window + dev max 2 NCU; QuerySpec 504 flake
under load; guard-dangerous over-blocks user-level ~/.claude memory (needs ratification);
Phase 14 human-gate-close wording (above).

Deliver the report, then STOP.
