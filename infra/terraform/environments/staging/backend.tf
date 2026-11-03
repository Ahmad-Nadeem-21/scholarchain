# Remote state design for staging: same bucket as dev, different key. See environments/dev/backend.tf
# for the full design (bootstrap bucket created once by the human, native S3 locking, SSE-KMS with a
# key that is not the environment key, never committed, never read by agents). Not initialized in 12a.
#
# terraform {
#   backend "s3" {
#     bucket       = "scholarchain-tfstate-<ACCOUNT_ID>"
#     key          = "staging/terraform.tfstate"
#     region       = "us-east-1"
#     encrypt      = true
#     use_lockfile = true
#   }
# }
