# Agent report 01: documentation-engineer, integration contract draft

Archived by the orchestrator from the agent's final report (2026-11-01). The report is summarized here, not quoted verbatim.

- **STATUS:** COMPLETE
- **OWNER:** documentation-engineer
- **WORK ORDER:** Phase 10 infra track, step 1. Draft `docs/integration-contract.md` as a PROPOSAL (`integration-contract-v1`).
- **FILES CREATED:** `docs/integration-contract.md` (375 lines, sections 1-10 plus a changelog).
- **FILES MODIFIED:** none
- **COMMANDS RUN:** none. The agent used only Read, Grep and Glob, and made no AWS or network calls.
- **VALIDATION:** the citations were checked with Read and Grep. AWS facts are not verified: action names, ARN formats, name limits and quotas are all marked "to be verified by infra-engineer" (section 9 checklist).
- **Findings:**
  1. Q3 is effectively constrained by the code. `TargetScope.scala:16-21` allows one recorded run scope per bucket per environment, and `S3RunLoader.scala:161-165` claims it on `runs` and `semantic-context`. So option A (a bucket per environment and scope) works as merged, and option B needs a storage change.
  2. Config gaps. Core has no keys for the Neptune reader and writer role ARNs, the SQS queue URL, the HTTP port or the API auth secret ARN. Five variable names are proposed (C-9, domain-engineer).
  3. The core loader requires every key, including the Spark and entity-resolution ones, at runtime (C-9).
  4. How prompts reach the services image is not fixed (C-10).
  5. The embedding model, dimension and metric are not fixed, and they are immutable once the indexes exist (C-8).
- **Open questions:** C-1 to C-12, in section 10 of the contract.
- **BLOCKED-ON:** none.
- **NEXT GATE:** the human approves the contract.
