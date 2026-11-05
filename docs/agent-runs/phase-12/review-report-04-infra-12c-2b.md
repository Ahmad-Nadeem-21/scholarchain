# Review report 04: code-reviewer, infra 12c-2b (read-only)

Archived by the orchestrator from the reviewer's final report (2026-11-04). Condensed.

**Verdict: APPROVE.** 0 critical, 0 major, 3 minor, 2 nit. Under D-01 the minors and nits go to the backlog.

## Verified
- **SSO trust:** `local.sso_trust_policy` (`bootstrap/main.tf:696-707`) is applied to the apply (:1669), plan (:1718) and ops-read (:1745) roles. The cleanup role still uses its MFA trust (:181-196, :1691).
  - Inputs are validated (`variables.tf:38-41`, :49-52).
  - Neither the apply role nor any stack role can create a role that matches the pattern: `CreateRole` is limited to `role/scholarchain-<env>-*` (:82, :1209-1216), and the boundary has no `iam:Create*`.
- **tf-plan:**
  - the only writes are on `<env>/*.tflock` (:550-555);
  - `refresh_read` (:387-487) is Describe, Get and List only;
  - `plan-extra` is as reported (:565-588).
- **ops-read:** Describe, Get and List only (:599-691). No `GetSecretValue`, no `kms:Decrypt`, and no data-object read except the state.
  - Reading the state is **not blocking**:
    - the stack has no secret, password, key or `sensitive` output (whole-tree search; README:186);
    - the state is SSE-KMS, and ops-read has no IAM `Decrypt`, so the human's key policy decides;
    - only the human's SSO role can assume ops-read.
- **Refresh-read refactor:** a union of `refresh_read` and `state_readwrite` (:492-518, :522-527) with distinct Sids, used by apply and cleanup (:1646, :1652).
  - The boundary gains `ListTagsForResource` on `bucket/scholarchain-<env>-*/index/*` (:246-247).
  - The identity Denies use `tf-*` and `ops-read` (:88-91, used at :373, :1306, :1629).
- **ListTagsForResource:** on `local.index_arns` only (`modules/iam/main.tf:51, 128-134, 475-487`). The loader environment variable is on the loader task only (`modules/stack/main.tf:68-79, 269`), and the test at `permissions_boundary.tftest.hcl:137-142` pins it.
- **EMR:**
  - the capacity precondition (`modules/emr/main.tf:56-93`) fails closed for an unknown type, and both the largest and the initial cluster must fit;
  - the bounds are 2 to 5 instances and 4 to 64 vCPUs;
  - the pipeline's instance values are literals (`modules/pipeline/main.tf:116-141`), so the execution input cannot override them.
- **`--param`:** name and value character sets are restricted, built-in placeholders cannot be shadowed, the result is JSON-validated, and `cygpath` fails safe (`run-bounded-pipeline.sh:238-297`).

## Findings (backlog, infra-engineer)
1. **minor:** the start step's approved-instances check re-reads an outputs file that is not snapshotted. `--outputs-file` can point anywhere (`run-bounded-pipeline.sh:504`, :178, :435-445), so the m3 control can be defeated. Cost stays bounded by Terraform's ceiling. Fix: bind the outputs hash and the deployed maximum into the bundle, and snapshot the file in start.
2. **minor (security hardening):** `AWSReservedSSO_<name>_*` (`bootstrap/main.tf:696`) also matches a permission set named `<name>_Something` (for example `AdministratorAccess_ReadOnly`). Holding such a permission set would allow assuming tf-apply. No such set exists today. Fix: a fixed-length suffix of `?` characters after confirming the real ARN's suffix length, plus a test.
3. **minor:** state reads are on `<env>/*`, not on the exact state key (:543-546, :678-683). Fix: limit the read to `<env>/terraform.tfstate`.
4. **nit:** the credential check misses a 40-character secret access key (`run-bounded-pipeline.sh:255`).
5. **nit:** tf-plan's `kms:Decrypt` has no `kms:ViaService` condition (:575-580).

## Not verifiable
- **Q1:** byte equality of the apply and cleanup refresh-read with HEAD. The first real plan must show "no change".
- **Q2:** the tf-plan lock `PutObject` needs `kms:GenerateDataKey` on the state key, which IAM does not grant (the key policy, human decision 5). Without it, plan fails closed.
- **Q3:** the SSO role path has no Region segment only when the Identity Center home Region is us-east-1. Confirm with `sts get-caller-identity`.
- **Q4:** the MFA cleanup trust lock-out (already raised with the human).
