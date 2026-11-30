Use the documentation-engineer agent to create the complete ScholarChain documentation from verified repository state and archived experiment evidence.

Required documentation:
- README.md with student name, university email, project summary, architecture, prerequisites, exact build commands, exact local test commands, exact Terraform plan commands, deployment path, bounded data-run path, query examples, cleanup path, and known limitations.
- docs/architecture.md with build-time and runtime diagrams.
- docs/agents.md already owned by factory-engineer and referenced, not rewritten.
- docs/data-lineage.md tracing source dataset to Hadoop output, Spark output, stores, evidence, and answer.
- docs/threat-model.md covering prompt injection, data poisoning, credential exposure, over-permission, denial of service, destructive commands, and provenance tampering.
- docs/service-limits.md recording the current verified limits and Region availability used by the implementation.
- docs/runbook.md covering deployment, smoke tests, common failures, rollback, incident escalation, and cleanup.
- docs/evaluation.md with methods, raw-result pointers, tables, plots, uncertainty, and threats to validity.
- reports/final-report.md with problem, motivation, architecture, implementation, agentic workflow, experiments, results, costs, failures, lessons, and limitations.
- docs/demo-script.md for the final demonstration.
- An API specification or route reference.
- A complete deliverable index.

Rules:
- Replay commands before documenting them.
- Do not invent successful results.
- Link every result table to raw or derived evidence.
- State when an optional component was not implemented.
- Do not edit docs/agents.md or constitutional artifacts; route corrections to factory-engineer.

After documentation, use code-reviewer for a final read-only repository review and test-engineer for a final test run.
Create a release manifest containing commit SHA, image digests, Terraform plan checksum, dataset snapshots, run IDs, prompt versions, model versions, test counts, and artifact checksums.

PROJECT-SPECIFIC CONSTRAINTS (human, 2026-11-29; deadline Mon 2026-11-30 23:00 CST):
1. Scope is documentation and release artifacts only. No production code changes. Final-review code findings become disclosed limitations in docs/limitations.md unless CRITICAL (then stop and tell me). Route only doc/text items from deferred-to-phase-17.md.
2. Do docs/demo-script.md FIRST and report it to me as soon as it is done (I record the video from it). Chapters: 0 intro; 1 agentic factory (live hook probe, STALE→FRESH marker, a repair loop, a human gate); 2 datasets + Hadoop (EMR hadoop-n10000 step log/counters, 10k vs 100k); 3 ER v3 + Spark outputs; 4 storage/runtime (Phase 14 AWS fixture evidence for Neptune/DynamoDB/API/evidence/explain, live laptop S3 Vectors query, live claim-verification tests incl. unsupported claim); 5 Terraform, EMR capacity plot (scale-out measured, scale-in not), incidents, cleanup inventory; 6 evaluation + live scripts/verify-raw-evidence.sh --clone; 7 limitations. Exact commands and file paths per chapter.
3. Label evidence classes everywhere (FIXTURE / AWS-FIXTURE / REAL-DATA LOCAL / REAL-DATA EMR).
4. Final report includes: cost (gross ~USD 28.3, credit-covered, out-of-pocket 0, instructor exception, laptop activity USD 0.132 of 0.50 cap), incidents and findings (15-INC-01..03, SF-1..3, M1, QuerySpec fragility, SSO classpath, orphaned JVMs), agent-generated vs repaired vs manually edited vs human-authored, threats to validity, limitations, lessons, and this disclosure: "/clear was sometimes used between phases instead of a full restart; ratified constitutional changes (A-4, A-5, agent files) may not have been reloaded until the full restart on 2026-11-29; those changes only tightened rules."
5. The README video link is a placeholder; I fill it in.
6. Final test run: test-engineer confirms the latest frozen green gate (experiments/eval/g7-v3) and does NOT start a full sbt run (I run sbt clean check from a clean checkout myself; agent command timeouts have orphaned JVMs before).
7. Write docs/agent-runs/phase-17/{prompt.md (this exact text), agent-report.md, review-report.md, human-gate-draft.md}. Stop for my ratification.
