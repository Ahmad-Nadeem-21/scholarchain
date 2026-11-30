# Phase 16 v2: code-reviewer pass on the laptop vector load and Experiment E (P16-V2-R), assembled by the orchestrator

Scope: uncommitted work orders P16-V2-S1 (storage-engineer: `LocalVectorLoadMain` and related files), P16-V2-R1 (rag-engineer: offline retriever under `modules/rag/.../offline/` and its Python bridge), and P16-V2-X1 (experiment-engineer: `experiments/E/**`, labels E-RELEVANCE-v1). No agent made an AWS call. The reviewer ran no commands.

**Verdict: REQUEST_CHANGES** (critical 0, major 3, minor 6, nit 4).

What the reviewer confirmed holds in the loader's cost guard:
- The pre-flight cap runs before any client is built.
- The mid-run cap uses the token counts Titan actually billed.
- Resume counts spend already recorded in the ledger.
- The cap cannot be set above 0.50.
- The rate limit is at most 55 per process.
- The idempotency key is (index, key, textHash, modelId, modelVersion).
- The dry run writes nothing and prints only the AWS profile name.

| # | Sev | Owner | Finding |
|---|---|---|---|
| M1 | major | rag-engineer (+ service-engineer or factory-engineer) | `OfflineRetrievalMain.scala:17-22, 286-310` and `VectorSideAssembly.scala:9-10` build storage AWS adapters (S3 Vectors and Bedrock clients). The rule is rag uses storage ports only (`CLAUDE.md` module table, boundary rule 4). Fix: (a) move the wiring to a services entry point, or (b) a human-ratified exception. Human decision. |
| M2 | major | rag-engineer / experiment-engineer | The offline "fused" mode is reciprocal rank fusion (rrf-v1). The harness (`HARNESS-E-RETRIEVAL-v1.md:48`) and manifest (`manifest.yaml:119`) define fused as the runtime `RetrievalMode.FUSED` evidence bundle, with no score fusion. Results would be credited to a mode the runtime never runs. Fix: implement bundle-order fused, or rename or redefine the mode in the harness. Human decision. |
| M3 | major | experiment-engineer (+ rag-engineer) | Graph-only (`GraphOnlyRetriever.scala`) replays the label rules one to one (`build_relevance_labels.py:240-386`). That makes the H1 graph-only claims tautological. Only the agent's report says so; no committed file does. |
| m1 | minor | storage-engineer | The cost cap applies to one ledger only. A new `--out-dir` or a deleted ledger starts again at 0, so 4 repeat loads would pass USD 0.50. |
| m2 | minor | experiment-engineer / rag-engineer | Retrieval spend has call-count caps but no USD guard. The docs say it runs "under the USD 0.50 cap", which is not enforced. The residual cost is about USD 0.003 per run. |
| m3 | minor | storage-engineer / rag-engineer | The 55/min limiter is per process. Running the load and the retrieval at the same time could ask for 110/min against a 60/min quota. |
| m4 | minor | storage-engineer | Tokens billed for unusable Titan responses are not counted (`TitanTextEmbedder.scala:171-213`, `LocalVectorLoad.scala:515-536`). That is at most about USD 0.016. |
| m5 | minor | storage-engineer | `LoadPricing.Documented` holds prices recalled from memory, not verified. The dry run does not say they are unverified, and the Region is not checked against us-east-1. |
| m6 | minor | rag-engineer / storage-engineer | The role ARNs (`...-offline-local-reader`, `...-vector-loader-task`) are labels for roles that do not exist. The calls use the caller's own credentials, so read-only access is enforced by types only. |
| n1 | nit | experiment-engineer | The contract declares `notes` as str or null. rag writes an object. |
| n2 | nit | rag-engineer | Placeholder ordinary-S3 bucket names are passed to `RuntimeKeys`. |
| n3 | nit | experiment-engineer | Duplicate edges are resolved by "last row wins" in the label builder. |
| n4 | nit | experiment-engineer | Unlisted files in the labels directory are not detected. |

Unverified: the unit prices (the human must check the AWS pricing pages); the existing placement of `TitanTextEmbedder` in storage against `CLAUDE.md` rule 5, which predates this change; and the test counts, which are as reported.
