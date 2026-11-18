# Pins that EVERY IAM role of the staging stack carries the permissions boundary created by
# infra/terraform/bootstrap (phase-11 D-04, 12b review M1), and that the S3 gateway endpoint policy
# allows s3:DeleteObject on the job output prefixes only (M4). Mock providers only.

variables {
  permissions_boundary_arn      = "arn:aws:iam::123456789012:policy/scholarchain-staging-stack-boundary"
  image_tag                     = "abcdef1"
  snapshot_label                = "2026-09-01"
  deploy_trusted_principal_arns = ["arn:aws:iam::123456789012:role/deployer"]
}

mock_provider "aws" {
  mock_data "aws_availability_zones" {
    defaults = {
      names = ["us-east-1a", "us-east-1b"]
    }
  }

  mock_data "aws_partition" {
    defaults = {
      partition = "aws"
    }
  }

  mock_data "aws_iam_policy_document" {
    defaults = {
      json = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"sts:AssumeRole\",\"Principal\":{\"Service\":\"ec2.amazonaws.com\"}}]}"
    }
  }
}

run "every_staging_role_carries_the_boundary" {
  command = plan

  assert {
    condition = toset(keys(output.role_permissions_boundaries)) == toset([
      "execution", "api", "worker", "embedder", "graph_loader", "run_loader", "vector_loader", "graph_count", "deploy",
      "emr_service", "emr_ec2", "emr_ec2_s", "pipeline_states", "vpc_flow_logs", "neptune_bulk_load",
    ])
    error_message = "The staging stack has exactly these 14 IAM roles (with deploy principals, no demo access). Add a new role to its module's role_permissions_boundaries output and to this list."
  }

  assert {
    condition     = alltrue([for k, v in output.role_permissions_boundaries : v == "arn:aws:iam::123456789012:policy/scholarchain-staging-stack-boundary"])
    error_message = "Every IAM role of the stack must carry permissions_boundary = the bootstrap boundary ARN."
  }
}

run "s3_endpoint_deletes_job_output_prefixes_only" {
  command = plan

  assert {
    condition = toset(output.s3_endpoint_delete_resources) == toset([
      "arn:aws:s3:::scholarchain-staging-*/curated/env=staging/*",
      "arn:aws:s3:::scholarchain-staging-*/graph/env=staging/scope=bounded/*",
      "arn:aws:s3:::scholarchain-staging-*/logs/env=staging/scope=bounded/*",
    ])
    error_message = "s3:DeleteObject in the endpoint policy is limited to curated/env=<env>/*, graph/env=<env>/scope=<scope>/* and logs/env=<env>/scope=<scope>/*."
  }
}

run "boundary_of_another_environment_is_refused" {
  command = plan

  variables {
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
  }

  expect_failures = [var.permissions_boundary_arn]
}
