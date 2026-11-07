# Remote state for dev (phase-13 D-02 item 14, D-03 item 6). A PARTIAL S3 backend: the settings
# that hold no account-specific value are here; the bucket and the KMS key ARN (which holds the
# account ID) come from an untracked backend config file the human writes from the bootstrap
# outputs state_bucket_name and state_kms_key_arn:
#
#   bucket     = "<bootstrap output state_bucket_name>"
#   kms_key_id = "<bootstrap output state_kms_key_arn>"
#
# The state bucket and its own customer-managed KMS key are created by infra/terraform/bootstrap
# (not by this stack), so a stack cleanup can never destroy the bucket that holds its state. The
# key below is the EXACT object the tf-plan, tf-apply, tf-cleanup and ops-read roles reach (plus its
# native lock object <key>.tflock, use_lockfile, Terraform 1.10 and later: no DynamoDB lock table).
#
# One-time, by the human, after the bootstrap apply (Git Bash), then every script's plain
# `terraform init` picks the file up from the environment variable:
#
#   export TF_CLI_ARGS_init="-backend-config=/abs/path/to/dev.s3.tfbackend"
#   terraform -chdir=infra/terraform/environments/dev init -reconfigure
#
# State files can hold sensitive attributes: they are never committed and never read by agents.
# Outputs in this stack never contain secret values. See infra/terraform/README.md, "State backend".

terraform {
  backend "s3" {
    key          = "dev/terraform.tfstate"
    region       = "us-east-1"
    encrypt      = true
    use_lockfile = true
  }
}
