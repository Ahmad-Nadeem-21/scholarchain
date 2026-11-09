# NOT ACTIVE. Terraform ignores this file because it does not end in .tf.
#
# The bootstrap starts with LOCAL state: the state bucket it creates does not exist yet, so it
# cannot store its own state there (chicken and egg). After the first successful bootstrap apply,
# the human moves the bootstrap state into the bucket it just created:
#
#   1. copy this file to backend.tf (same directory);
#   2. write an untracked backend config file, for example ~/scholarchain/bootstrap-dev.s3.tfbackend:
#        bucket     = "<state_bucket_name output>"
#        key        = "bootstrap/<env>/terraform.tfstate"
#        kms_key_id = "<state_kms_key_arn output>"
#      (replace <env> with dev or staging; the region, encrypt and use_lockfile settings are
#      below). The key is NOT in this committed template, so no environment name is hard-coded;
#   3. terraform -chdir=infra/terraform/bootstrap init -migrate-state -backend-config=<that file>
#      and answer yes to copy the local state to the bucket;
#   4. check with: terraform -chdir=infra/terraform/bootstrap state list (the same addresses);
#   5. keep the local terraform.tfstate until step 4 is verified, then delete it.
#
# The key bootstrap/<env>/ keeps this state apart from the stack state: the roles reach only
# <env>/terraform.tfstate and its lock object, so they can never touch it.

terraform {
  backend "s3" {
    region       = "us-east-1"
    encrypt      = true
    use_lockfile = true
  }
}
