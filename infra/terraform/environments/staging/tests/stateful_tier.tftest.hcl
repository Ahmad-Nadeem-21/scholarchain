# Pins the staging tier: prevent_destroy variants, deletion protection and two endpoint AZs
# (phase-11 D-02 items 1 and 4). Mock providers only; run from environments/staging.

variables {
  permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-staging-stack-boundary"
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

run "staging_keeps_prevent_destroy_and_two_endpoint_azs" {
  command = plan

  variables {
    image_tag      = "abcdef1"
    snapshot_label = "2026-09-01"
  }

  assert {
    condition = alltrue([
      output.stateful_protection.kms == true,
      output.stateful_protection.buckets == true,
      output.stateful_protection.tables == true,
      output.stateful_protection.vectors == true,
      output.stateful_protection.ecr == true,
    ])
    error_message = "staging must build the protected (prevent_destroy) variants."
  }

  # The ACTUAL resource attributes (aws_neptune_cluster.deletion_protection, all five
  # aws_dynamodb_table.deletion_protection_enabled, aws_lb.enable_deletion_protection), not the
  # input variable (12b review m3).
  assert {
    condition     = output.stateful_protection.neptune == true && output.stateful_protection.dynamodb == true && output.stateful_protection.dynamodb_any == true && output.stateful_protection.alb == true
    error_message = "staging must have deletion protection on Neptune, every DynamoDB table and the load balancer."
  }

  # phase-11 D-04 m5: staging keeps a final Neptune snapshot.
  assert {
    condition     = output.stateful_protection.neptune_skip_snap == false
    error_message = "staging must keep the final Neptune snapshot (skip_final_snapshot = false)."
  }

  assert {
    condition     = output.stateful_protection.endpoints == 2
    error_message = "staging may keep interface endpoints in two Availability Zones."
  }
}
