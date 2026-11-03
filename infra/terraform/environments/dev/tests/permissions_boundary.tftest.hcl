# Pins that EVERY IAM role of the dev stack carries the permissions boundary created by
# infra/terraform/bootstrap (phase-11 D-04, 12b review M1), and that the S3 gateway endpoint policy
# allows s3:DeleteObject on the job output prefixes only (M4). Mock providers only.
#
# The stack exposes role_permissions_boundaries: the permissions_boundary attribute of every
# aws_iam_role, by role. A new aws_iam_role must be added to a module's role_permissions_boundaries
# output; this test lists the expected roles by name, so an unlisted or boundary-less role is a
# visible test change (the apply role cannot create a role without the boundary anyway).

variables {
  permissions_boundary_arn      = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
  image_tag                     = "abcdef1"
  create_budget                 = false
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

run "every_dev_role_carries_the_boundary" {
  command = plan

  assert {
    condition = toset(keys(output.role_permissions_boundaries)) == toset([
      "execution", "api", "worker", "graph_loader", "run_loader", "vector_loader", "deploy",
      "emr_service", "emr_ec2", "pipeline_states", "vpc_flow_logs", "neptune_bulk_load", "demo_access",
    ])
    error_message = "The dev stack has exactly these 13 IAM roles (with deploy principals and demo access). Add a new role to its module's role_permissions_boundaries output and to this list."
  }

  assert {
    condition     = alltrue([for k, v in output.role_permissions_boundaries : v == "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"])
    error_message = "Every IAM role of the stack must carry permissions_boundary = the bootstrap boundary ARN."
  }
}

run "s3_endpoint_deletes_job_output_prefixes_only" {
  command = plan

  assert {
    condition = toset(output.s3_endpoint_delete_resources) == toset([
      "arn:aws:s3:::scholarchain-dev-*/curated/env=dev/*",
      "arn:aws:s3:::scholarchain-dev-*/graph/env=dev/scope=bounded/*",
      "arn:aws:s3:::scholarchain-dev-*/logs/env=dev/scope=bounded/*",
    ])
    error_message = "s3:DeleteObject in the endpoint policy is limited to curated/env=<env>/*, graph/env=<env>/scope=<scope>/* and logs/env=<env>/scope=<scope>/*."
  }
}

run "boundary_of_another_environment_is_refused" {
  command = plan

  variables {
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-staging-stack-boundary"
  }

  expect_failures = [var.permissions_boundary_arn]
}

run "a_missing_boundary_is_refused" {
  command = plan

  variables {
    permissions_boundary_arn = ""
  }

  expect_failures = [var.permissions_boundary_arn]
}
