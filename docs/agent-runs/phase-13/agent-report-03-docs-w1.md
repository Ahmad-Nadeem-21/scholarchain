# Agent report 03: documentation-engineer, 13-W1 (contract v3)

Archived by the orchestrator from the agent's final report (2026-11-05). Condensed. Only `docs/integration-contract.md` changed. No command was run; every cited line was read in the working tree.

**STATUS:** COMPLETE.

## Changes
- **Label:** `integration-contract-v3`: the title, status line, section 1 and one Changelog row. The row counts DOC-12-1, DOC-12-2 and DOC-12-3 plus this order.
- **C-8:**
  - Nova 2 Lite `us.amazon.nova-2-lite-v1:0` for synthesis and adjudication, in sections 5, 7.1, 7.4, 9 and 11. Haiku is a config-only switch-back.
  - The `thinking` field is cited at `BedrockLlmPort.scala:52,146-158`.
  - The model card URL comes from `iam/variables.tf:94` (not fetched).
  - The Haiku rows of the section 9 checklist are marked obsolete or replaced.
- **DLQ:** new rows in 2.2, 4.4 and 5; the worker IAM row in 7.2 (`sqs:GetQueueAttributes` on the DLQ only), with core and Terraform citations.
- **Section 8:** a new "API-key secret format" subsection (`CachedApiKeyStore.scala`, `ApiKeyAuth.scala` citations), plus the dev-only smoke-token container `tf:smoke_token_secret_arn`.
- **Section 7.5:** rows for the exact-role SSO trust (cleanup included, no MFA) and for the per-environment state backend.
- **Section 10:** EMR at 5 instances and 20 vCPUs (fallback 4 and 16), and the bootstrap budget.
- **Sections 3.3 and 4.1:** re-read; nothing contradicts section 10, so they are unchanged.

## Open items
- **Taken from report 02 without re-reading the source:** the ops-read state read, the KMS grants, the smoke-secret teardown behaviour, the budget amounts.
- **The per-environment state backend deviation** needs the human's confirmation.
- **Tag drift:** `Contract = "integration-contract-v1"` at `bootstrap/main.tf:56`, `environments/dev/main.tf:12` and `environments/staging/main.tf:13`. Goes to infra-engineer in 13-I2.
- **Still unverified:** the 64-vCPU quota, live Nova access, Haiku denial.
