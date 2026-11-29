# Phase 16 v2: code-reviewer pass on the review-08 repair (P16-V2-R3), assembled by the orchestrator

Scope: the review-08 repairs in the uncommitted working tree:
- storage P16-V2-S3: `SpendPaths`, ledger tail repair, `--new-spend-ledger`, profile evidence;
- services P16-V2-SV2: repo-anchored absolute paths, missing-ledger refusal, every QueryVectors wire call checked against the cap;
- rag P16-V2-R3: bridge docstring, the accepted local Parquet readers, the `fused` refusal text;
- experiments P16-V2-X3/X4: `fused` NOT EVALUATED, rank-fusion as the evaluated method, scorer skips modes with no ok results, profile in run-meta, "pending" wording removed;
- docs P16-V2-D2: `docs/limitations.md` §10, §22, §23.

The reviewer ran no commands. Test counts are as reported: storage 1823/0, services 225/0, rag 864/0, experiments/E 58.

**Verdict: APPROVE** (critical 0, major 0, minor 0, nit 4). All seven review-08 findings are closed.

What the reviewer confirmed:
- Every live laptop path that can spend under phase16-v2 goes through the repo-anchored ledger and the quota lock, with absolute paths and an explicit first-use acknowledgement.
- The loader and the retriever handle a missing ledger the same way.
- A relative path given through the `-D` property is exit 3.
- `fused` is NOT EVALUATED end to end: contract, runner, scorer and rag.
- The profile name and `leastPrivilege=false` are recorded in the services banner, the loader `summary.json` and run-meta. The D-24 citation (`docs/agent-runs/phase-15/decisions.md:615`) is correct.
- Ownership is clean.

| # | Sev | Owner | Finding |
|---|---|---|---|
| 1 | nit | documentation-engineer | `docs/limitations.md:273,284` cite stale line numbers. They should be `OfflineRetrievalServiceMain.scala:114` and `LocalGraphIndex.scala:163-164`. |
| 2 | nit | rag-engineer | `offline-retrieval-v1.json:12` (`maxQueryVectorsCallsPerSession: 900`) and `OfflineModesAndSpendSpec.scala:193-196` still size the session for three vector modes including `fused`. The plan is now 586. The ledger cap still binds. |
| 3 | nit | rag-engineer | `OfflineModesAndSpendSpec.scala:147` and `LocalGraphIndex.scala:28` claim that only the three accepted storage classes may be used. The scan forbids only AWS and SDK names. |
| 4 | nit | storage-engineer, rag-engineer | The `LocalVectorLoadMain.scala:233-235` scaladoc still says "should be least-privilege". The bridge docstring does not mention `-Dscholarchain.offline.newSpendLedger=true`. |

Still unverified, unchanged from review-08: whether GetIndex is billed, and the unit prices. A pre-existing observation: in `run_retrieval.py:156` an error line records `aws_calls` 0 even after a successful embedding. The spend ledger remains the authoritative count.

The reviewer judged that no repair is needed for the gate, and that the nits may be deferred to the Phase 17 final review at the human's discretion.
