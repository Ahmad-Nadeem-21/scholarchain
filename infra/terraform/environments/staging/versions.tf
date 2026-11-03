terraform {
  required_version = ">= 1.10.0, < 2.0.0"

  required_providers {
    aws = {
      source = "hashicorp/aws"
      # Exact pin, identical to dev (see environments/dev/versions.tf for the verification note).
      # The lock file .terraform.lock.hcl in this directory records the checksums and is committed.
      version = "6.71.0"
    }
  }
}
