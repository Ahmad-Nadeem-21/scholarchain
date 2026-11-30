# Phase 16 v2: code-reviewer pass on the review-07 repair (P16-V2-R2), assembled by the orchestrator

Scope: the uncommitted repairs by storage-engineer (P16-V2-S2), rag-engineer (P16-V2-R2), service-engineer (P16-V2-SV1), experiment-engineer (P16-V2-X2) and documentation-engineer (P16-V2-D1, `docs/limitations.md` §22). No agent made an AWS call. The reviewer ran no commands. Test counts are as reported: storage 1812/0, rag 863/0, services 220/0, experiments/E 52.

**Verdict: REQUEST_CHANGES** (critical 0, major 1, minor 4, nit 2).

Prior findings:
- **Closed:** M1, M3, m2 (in code), m3, m4, m5, m6, n1, n2, n3, n4. m1 is closed for a new `--out-dir`, but see finding 2.
- **Partly closed:** M2. `rank-fusion (exploratory)` is separate. `fused` refuses honestly with no call, pending the human's decision on how to implement it, but see finding 1.

Confirmed:
- rag builds no AWS client.
- services takes the lock, then opens the ledger, then builds the clients, and pins the query port to the vector run ID.
- The loader and the retriever share one ledger, one lock and one price table.
- Dry runs build no client, take no lock and write nothing.
- The ledger has no admit/record race within a JVM, and the lock covers it across processes.
- Reconciliation is correct.

| # | Sev | Owner | Finding |
|---|---|---|---|
| 1 | major | experiment-engineer | `fused` stays in `MODES` and is the default (`retrieval_contract.py:35`, `run_retrieval.py:87`), and the harness and manifest present it as supplied. A default run would score `fused` as 0 for all 293 queries, under the label "fused (runtime RetrievalMode.FUSED)". It would also produce unflagged paired comparisons (`score_retrieval.py:174-215`). Fix: mark `fused` unavailable, drop it from the defaults, and make the scorer refuse modes with no ok lines and flag paired rows. |
| 2 | minor | storage-engineer, service-engineer | The ledger and lock paths are relative to the working directory (`SpendLedger.scala:27`, `QuotaLock.scala:68`). Launching from another directory, or naming a new ledger path, starts a fresh USD 0.50 cap and a separate lock. Only the loader warns when no ledger exists. |
| 3 | minor | experiment-engineer, rag-engineer | The docs still call the implemented guards "pending" (`run_retrieval.py:25`, `HARNESS-E-RETRIEVAL-v1.md:61,73`, `manifest.yaml:162,179,182-183`). The bridge docstring omits the `-Dscholarchain.offline.outDir` property, which a live session needs (otherwise it exits 3). |
| 4 | minor | documentation-engineer | `docs/limitations.md:271` still names the old caller in rag. The caller is now `OfflineRetrievalServiceMain.scala:107`. |
| 5 | minor | rag-engineer (or human acceptance) | `LocalGraphIndex.scala:9-11,154-155` builds storage's concrete local, non-AWS adapters itself (`LocalDirObjectStore`, `ParquetGraphRowSource`). The source-scan test's name claims "ports only" but does not forbid them. |
| 6 | nit | storage-engineer | A cut-off last ledger line merges with the next record. The ledger then fails closed and blocks later runs. |
| 7 | nit | service-engineer | QueryVectors retries inside the port are recorded but not admitted beforehand. The possible overshoot is tiny. |

Unverified: whether GetIndex calls are billed (they are not on the ledger); retry settings in `SdkVectorStore.readSide`; all unit prices.
