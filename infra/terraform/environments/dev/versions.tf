terraform {
  required_version = ">= 1.10.0, < 2.0.0"

  required_providers {
    aws = {
      source = "hashicorp/aws"
      # Exact pin. 6.71.0 was installed by `terraform init` from the registry on 2026-11-01 and its
      # schema contains aws_s3vectors_vector_bucket, aws_s3vectors_index, aws_neptune_cluster
      # (serverless_v2_scaling_configuration), aws_budgets_budget. The lock file
      # .terraform.lock.hcl in this directory records the checksums and is committed.
      # Raising the pin is a reviewed change (dependency-style update), never a floating range.
      version = "6.71.0"
    }
  }
}
