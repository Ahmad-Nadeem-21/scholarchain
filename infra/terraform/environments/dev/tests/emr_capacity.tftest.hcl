# Phase-12 D-03 item 10: the EMR cluster at its largest must fit 16 vCPUs (the account's On-Demand
# Standard vCPU quota) by default, and a larger cluster needs an explicit max_vcpus. Mock providers
# only: no credentials, no AWS call.

variables {
  permissions_boundary_arn      = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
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

run "dev_defaults_fit_sixteen_vcpus" {
  command = plan

  assert {
    condition     = output.contract_outputs.emr_max_total_instances == 4 && output.contract_outputs.emr_max_total_vcpus == 16
    error_message = "The default dev cluster is 1 primary + 3 core of 4-vCPU instances: 4 instances, 16 vCPUs."
  }
}

run "a_larger_cluster_needs_an_explicit_vcpu_ceiling" {
  command = plan

  variables {
    emr_max_total_instances = 5
    emr_max_vcpus           = 20
  }

  assert {
    condition     = output.contract_outputs.emr_max_total_instances == 5 && output.contract_outputs.emr_max_total_vcpus == 20
    error_message = "An explicit emr_max_vcpus = 20 allows the 5-instance (20 vCPU) cluster."
  }
}

run "a_vcpu_ceiling_above_the_quota_request_is_refused" {
  command = plan

  variables {
    emr_max_vcpus = 128
  }

  expect_failures = [var.emr_max_vcpus]
}

run "the_instance_ceiling_of_five_still_holds" {
  command = plan

  variables {
    emr_max_total_instances = 6
    emr_max_vcpus           = 64
  }

  expect_failures = [var.emr_max_total_instances]
}

run "emr_module_refuses_an_unknown_instance_type" {
  command = plan

  module {
    source = "../../modules/emr"
  }

  variables {
    name_prefix              = "scholarchain-dev-bounded"
    environment              = "dev"
    run_scope                = "bounded"
    region                   = "us-east-1"
    kms_key_arn              = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    raw_bucket_arn           = "arn:aws:s3:::scholarchain-dev-raw"
    curated_bucket_arn       = "arn:aws:s3:::scholarchain-dev-curated"
    artifact_bucket_arn      = "arn:aws:s3:::scholarchain-dev-artifacts"
    artifact_bucket_name     = "scholarchain-dev-artifacts"
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
    instance_type            = "m5.24xlarge"
  }

  expect_failures = [terraform_data.capacity_ceiling]
}

run "emr_module_refuses_five_instances_of_four_vcpus_under_the_default_ceiling" {
  command = plan

  module {
    source = "../../modules/emr"
  }

  variables {
    name_prefix              = "scholarchain-dev-bounded"
    environment              = "dev"
    run_scope                = "bounded"
    region                   = "us-east-1"
    kms_key_arn              = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    raw_bucket_arn           = "arn:aws:s3:::scholarchain-dev-raw"
    curated_bucket_arn       = "arn:aws:s3:::scholarchain-dev-curated"
    artifact_bucket_arn      = "arn:aws:s3:::scholarchain-dev-artifacts"
    artifact_bucket_name     = "scholarchain-dev-artifacts"
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
    max_total_instances      = 5
  }

  expect_failures = [terraform_data.capacity_ceiling]
}

run "emr_module_sixteen_vcpu_cluster_passes" {
  command = plan

  module {
    source = "../../modules/emr"
  }

  variables {
    name_prefix              = "scholarchain-dev-bounded"
    environment              = "dev"
    run_scope                = "bounded"
    region                   = "us-east-1"
    kms_key_arn              = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    raw_bucket_arn           = "arn:aws:s3:::scholarchain-dev-raw"
    curated_bucket_arn       = "arn:aws:s3:::scholarchain-dev-curated"
    artifact_bucket_arn      = "arn:aws:s3:::scholarchain-dev-artifacts"
    artifact_bucket_name     = "scholarchain-dev-artifacts"
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
  }

  assert {
    condition     = output.max_total_vcpus == 16 && output.max_vcpus == 16 && output.max_total_instances == 4
    error_message = "The module default is 4 instances x 4 vCPUs = 16 vCPUs, ceiling 16."
  }
}
