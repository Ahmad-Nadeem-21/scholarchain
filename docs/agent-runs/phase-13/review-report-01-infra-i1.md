# Review report 01: code-reviewer, 13-I1 Terraform

Archived by the orchestrator from the reviewer's report (2026-11-05). Condensed. Read-only, with no diff tool: the "no regression" judgement rests on the current Deny statements.

**Verdict: APPROVE.** 0 critical, 0 major, 4 minor, 4 nit (all infra-engineer).

## Focus items (all hold)
1. **Trust:** all four roles use `local.sso_trust_policy` (`bootstrap/main.tf:698-707`), with the account root and `ArnEquals aws:PrincipalArn` on the full role ARN and no MFA. The validation refuses `*`, `?` and `/` (`variables.tf:48-51`). The identity-protection Denies are intact.
2. **State backend:**
   - The exact-key grants are confirmed.
   - The `env:/*` prefix is list-only, safe and needed (still unverified live).
   - The KMS key policy has the root admin statement (no lock-out) and grants through `kms:ViaService`.
   - The `Environment=shared` tag takes the key out of every apply, cleanup and boundary tag grant.
   - Neither the cleanup role nor any stack role can delete or re-key the bucket, key or alias.
3. **Nova 2 Lite:** the profile plus three foundation-model ARNs are conditioned on the profile. A single `var.synthesis_model_id` feeds both the environment variable and the IAM grant. The EMR grant is gated and off by default.
4. **DLQ:** the worker has `sqs:GetQueueAttributes` on the DLQ only, and the environment variable is on the worker only.
5. **Smoke token:** dev only, no value, no reader. Session teardown cannot destroy it; full cleanup can. The EMR defaults and the cost figure are consistent.

## Findings (folded into 13-I2 by the orchestrator)
- **m1:** the state bucket name check refuses only its own environment prefix (`bootstrap/variables.tf:59`). Refuse `^scholarchain-(dev|staging)-` and add a test.
- **m2:** the EMR adjudication variables are not passed through `modules/stack/main.tf:298-316`, so "config only" (README:250, 252; D-02 item 2) is not met. Expose them through the stack and the environment roots.
- **m3:** README:240 (R9) still says the cleanup is MFA-gated.
- **m4:** `sso_account_id` is not checked against the bootstrap account. Add a precondition.
- **n1 to n4:** stale comments (`bootstrap/main.tf:1008-1009`, `:1541-1543`, `:1094-1097`), R3's stale line numbers (README:234), and the hard-coded `bootstrap/<env>/` key in the committed backend template (pass it through the untracked backend config instead).

## For the human's runbook (unverified)
- The SSO role path: check `aws iam get-role` for the Path. A non-us-east-1 home Region would add a segment, which fails closed (lock-out).
- The `env:/*` prefix needs a live check at the first init.
- A KMS key-policy propagation retry on the first bootstrap apply.
