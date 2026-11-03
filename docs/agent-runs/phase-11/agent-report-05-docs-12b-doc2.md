# Agent report 05: documentation-engineer, 12b-doc2 (contract 7.4 and the M5 exception)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** COMPLETE.
- **File modified:** `docs/integration-contract.md` only. The status stays APPROVED and the version stays v1.
- **Link check:** PASS. The file has no markdown links, and the cited files exist.

## Changes

| Section | Change |
|---|---|
| 3.3 and 4.1 | The stale "prevent_destroy outside cleanup mode" and "deletion protection on for non-ephemeral environments" proposals are replaced by the section 10 position. Dev has no protection. Staging uses the `protect_stateful` protected variants with `prevent_destroy`, plus deletion protection. Source: `infra/terraform/README.md`. |
| New 6.2 | The encryption-in-transit exception for the API path (D-04 item 4). The ALB is internal, access is through SSM port forwarding, and the load generators run inside the VPC. The plaintext hops (client in the VPC to the ALB, the ALB to the task, the /metrics scrape) are inside the VPC. There is no end-to-end TLS. The residual risk (mirroring, or a compromised in-VPC component, can read the bearer key) is accepted, not resolved. |
| 7.4 | The EMR instance profile gets `s3:DeleteObject` only on `curated/env=<env>/*`, `graph/env=<env>/scope=<scope>/*` and `logs/env=<env>/scope=<scope>/*`. It gets no delete elsewhere. |
| Changelog | Entry dated 2026-11-02, citing D-04 items 3 and 4. |

## Not verified (marked in the text)

- The Terraform source. The deletion-protection mechanism is taken from the README only.
- "No custom committer in modules/**", repeated from the work order. (The orchestrator's read-only grep confirmed it; see `review-report-01-infra-12b.md`.)
- Whether AWS-service traffic keeps TLS.

## Open

- The 7.4 text must match infra-engineer's 12b-R1 policy. The re-review compares the two.
- The IAM change again raises the question of bumping the contract version to v2. The human decides.
