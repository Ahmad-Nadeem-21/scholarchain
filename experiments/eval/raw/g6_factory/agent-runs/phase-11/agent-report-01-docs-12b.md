# Agent report 01: documentation-engineer, 12b-doc (contract amendment)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** COMPLETE.
- **Files modified:** `docs/integration-contract.md` only (27 insertions, 10 deletions, per `git diff --stat`). No file was created.
- **Commands:** none in Bash. The agent used Read and Grep only.
- **Validation:** link check PASS. The file has no markdown links, and the new section 6.1 cross-references resolve.

## Changes by section

| Section | Change |
|---|---|
| Status | Amended 2026-11-02 by phase-11 D-02 and D-03. Still APPROVED. |
| 5 | The five variable names were verified against `Config.scala:406-437` and `reference-v1.yaml:41-43`. None was renamed. |
| 6, new 6.1 | Internal ALB only. `/metrics` is VPC-only and gets a fixed 404. Demo access is through SSM port forwarding. Phase 15 load generators run as ECS tasks inside the VPC. |
| 7.1, 7.2, 7.3 | Titan is InvokeModel only. The vector loader gets `s3:GetObject` on curated `semantic-context/env=<env>/summaries/*`. The secretsmanager row cites `modules/api_auth`. |
| 8 | `modules/api_auth` creates the container with no value, and the human sets the value. The required-ARN workaround is removed once the module lands. |
| 9 | The Titan item is InvokeModel only. |
| 10 | Dev endpoints are in one AZ. Endpoints, Neptune and ECS are torn down after every session. Dev has no `prevent_destroy`. Staging stays protected, using infra-engineer's mechanism or the fallback. |
| Changelog | New entry dated 2026-11-02. |

## Open items

- **Version.** The contract stays `integration-contract-v1`. Section 1 says an IAM-action change bumps the version, so whether to bump to v2 is the human's call.
  - Orchestrator correction: the changelog entry says the version stays `v1` "by the human's order". That order came from the orchestrator's work order ("keep the status APPROVED"), not from the human.
- **Stale text.** Sections 3.3 ("prevent_destroy outside cleanup mode") and 4.1 still carry the old proposal. Section 10 supersedes them.
- **Not verified.** Whether infra implements 6.1, 8 and 10 is not checked here. That belongs to the 12b review.
