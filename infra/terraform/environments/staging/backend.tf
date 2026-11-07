# Remote state for staging: the same partial S3 backend as dev (see environments/dev/backend.tf for
# the full design), with the staging key. The bucket and kms_key_id come from an untracked backend
# config file written from the STAGING bootstrap outputs state_bucket_name and state_kms_key_arn
# (staging has its own bucket and key; see infra/terraform/README.md, "State backend").
#
#   export TF_CLI_ARGS_init="-backend-config=/abs/path/to/staging.s3.tfbackend"
#   terraform -chdir=infra/terraform/environments/staging init -reconfigure

terraform {
  backend "s3" {
    key          = "staging/terraform.tfstate"
    region       = "us-east-1"
    encrypt      = true
    use_lockfile = true
  }
}
