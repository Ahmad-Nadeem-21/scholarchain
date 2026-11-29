# Phase 16 v2: code-reviewer pass on the review-10 decision diff (P16-V2-R5), assembled by the orchestrator

## Scope

This review covers the human's decisions on review-10. They are quoted from the human's message, and their numbering is used here and in `deferred-to-phase-17.md`:

1. "Decision 3 applies to all modules: service-engineer removes vectorBucket (and any other settings value) from OfflineRetrievalServiceMain log/console lines (line ~550); add a services-side contract test mirroring the storage log-line rule."
2. "summary.json keeps "vectorBucket" as provenance (resource name, not a secret); documentation-engineer adds it to the threat-model identifiers note."
3. "All other review-10 minors/nits deferred to Phase 17, routed to owners. documentation-engineer adds one docs/limitations.md line now: the offline retrieval main is not covered by the read-only contract."

## Diff reviewed

| Change | Files |
|---|---|
| P16-V2-SV4 | `OfflineRetrievalServiceMain.scala:550`; new `LogLineSettingsRuleSpec.scala` |
| P16-V2-D3 | `docs/threat-model.md` section 6; `docs/limitations.md` section 24 |
| Orchestrator | `deferred-to-phase-17.md` |

Reported test counts:

| Suite | Passed / run |
|---|---|
| services/test | 229/229 |
| crossModuleTests | 1960/1960 |

The known QuerySpec 504 flake failed on two runs and passed on its own and in the final full run.

## Verdict

**APPROVE** (critical 0, major 0, minor 3, nit 3).

Confirmed:

- Line 550 no longer interpolates the bucket name.
- The new test cannot pass vacuously, because `Files.walk` throws on a missing root.
- The `arn:aws:iam` exemption at `:351` is safe today. Only the role name (`:562`) is ever printed.
- `docs/limitations.md` section 24 is accurate.

## Findings

| # | Sev | Owner | Finding |
|---|---|---|---|
| 1 | minor | service-engineer (+ test-engineer) | The lexical rule misses four cases: a value passed through a local variable, `+` concatenation, `.vectorBucket.trim`, and middle lines of multi-line strings. The threat model's "Two rules enforce this" overstates what it does. |
| 2 | minor | documentation-engineer | Section 6 duplicates the existing note at `threat-model.md:27`, which already cites human decision 5. documentation-engineer's report that the note "had never been written" was wrong, and the orchestrator relayed that claim to the human. |
| 3 | minor | documentation-engineer | Section 6 cites `review-report-10.md` for decisions that file does not contain, and numbers the all-modules decision as 3 when it was 1. This file now records the decisions verbatim (above). |
| 4 | nit | service-engineer | One existence assertion can never fail (`LogLineSettingsRuleSpec.scala:54,68`). |
| 5 | nit | service-engineer | The `arn:aws:iam` exemption is broad. |
| 6 | nit | orchestrator | `deferred-to-phase-17.md` paraphrased review-10 item 8 and omitted the unverified items. Corrected in the same session. |

## Unverified

- Whether SDK exception text printed at `OfflineRetrievalServiceMain.scala:502,532` can carry the bucket name or an ARN.
- Spend-ledger lines carry `bucket=<name>` (`LoadSpend.scala:63`).

Both are listed in `deferred-to-phase-17.md`.
