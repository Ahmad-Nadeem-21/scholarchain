# Remote state design (documented; NOT initialized in 12a: validate runs with `init -backend=false`).
#
# Until the human approves the backend, state stays local and untracked (*.tfstate is ignored and
# secret-denied). The intended backend is an S3 bucket in the same account with native S3 locking
# (use_lockfile, Terraform 1.10 and later), so no DynamoDB lock table is needed:
#
#   bucket   scholarchain-tfstate-<ACCOUNT_ID>     one bucket for both environments
#   key      dev/terraform.tfstate                 staging uses staging/terraform.tfstate
#   region   us-east-1
#   encrypt  true, with a KMS key owned by the state bucket (not the environment key, so that the
#            environment key can be removed in cleanup without locking the state)
#
# The state bucket is a bootstrap resource created ONCE by the human, outside this stack
# (versioning on, public access blocked, SSE-KMS, deny non-TLS, no lifecycle expiry, access limited
# to the human plan/apply identity). It is deliberately not in this Terraform: a stack cannot
# create the bucket that stores its own state, and cleanup must never destroy the state bucket.
# State files can contain sensitive attributes, so they are never committed and never read by
# agents. Outputs in this stack never contain secret values.
#
# To enable (human, after the bucket exists), uncomment, replace <ACCOUNT_ID>, then run
# `terraform init -migrate-state` through the approved path:
#
# terraform {
#   backend "s3" {
#     bucket       = "scholarchain-tfstate-<ACCOUNT_ID>"
#     key          = "dev/terraform.tfstate"
#     region       = "us-east-1"
#     encrypt      = true
#     use_lockfile = true
#   }
# }
