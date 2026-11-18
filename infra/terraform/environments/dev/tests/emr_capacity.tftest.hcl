# Phase-13 D-02 item 15: the 64 vCPU On-Demand Standard quota is approved, so the bounded cluster
# defaults to the designed 5-instance ceiling (5 x 4 vCPUs = 20). The 16 vCPU fallback (4 instances,
# 16 vCPUs) stays reachable by variable. A ceiling above the 64 vCPU quota, or above 5 instances,
# is refused. Mock providers only: no credentials, no AWS call.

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

run "dev_defaults_are_the_designed_five_instance_cluster" {
  command = plan

  assert {
    condition     = output.contract_outputs.emr_max_total_instances == 5 && output.contract_outputs.emr_max_total_vcpus == 20
    error_message = "The default dev cluster is 1 primary + 4 core of 4-vCPU instances: 5 instances, 20 vCPUs."
  }
}

run "the_sixteen_vcpu_fallback_is_reachable_by_variable" {
  command = plan

  variables {
    emr_max_total_instances = 4
    emr_max_vcpus           = 16
  }

  assert {
    condition     = output.contract_outputs.emr_max_total_instances == 4 && output.contract_outputs.emr_max_total_vcpus == 16
    error_message = "emr_max_total_instances = 4 with emr_max_vcpus = 16 must remain a valid fallback for a 16 vCPU quota."
  }
}

run "a_vcpu_ceiling_above_the_approved_quota_is_refused" {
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

# Phase 15 D-07 item 7 and D-08 item 5: the Hadoop step reads the DTD (raw/dblp/snapshot_date=<D>/dblp.dtd) and the
# uncompressed subset (subset/dblp/...). Both keys are under the raw bucket, and the cluster H instance role
# (the one that runs the dblp-extract mappers) may read every object of it (GetObject, no write, no delete) and list it.
run "cluster_h_role_reads_the_dtd_and_the_uncompressed_subset_from_the_raw_bucket" {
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
    condition = anytrue([
      for s in data.aws_iam_policy_document.ec2.statement :
      s.sid == "ReadRaw" && s.actions == toset(["s3:GetObject"]) && s.resources == toset(["arn:aws:s3:::scholarchain-dev-raw/*"])
    ])
    error_message = "The cluster H instance role reads any object of the raw bucket (the DTD under raw/dblp/, the subset under subset/dblp/), read only."
  }

  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.ec2.statement :
      s.sid == "ListRawBucket" && contains(s.actions, "s3:ListBucket") && s.resources == toset(["arn:aws:s3:::scholarchain-dev-raw"])
      ]) && !anytrue([
      for s in data.aws_iam_policy_document.ec2.statement :
      length([for r in s.resources : r if strcontains(r, "scholarchain-dev-raw")]) > 0 && anytrue([for a in s.actions : a == "s3:PutObject" || startswith(a, "s3:Delete")])
    ])
    error_message = "The raw bucket is listable and never writable or deletable by the cluster H instance role."
  }
}

run "emr_module_refuses_five_instances_of_four_vcpus_under_a_sixteen_vcpu_ceiling" {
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
    max_vcpus                = 16
  }

  expect_failures = [terraform_data.capacity_ceiling]
}

run "emr_module_default_is_five_instances_and_twenty_vcpus" {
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
    condition     = output.max_total_vcpus == 20 && output.max_vcpus == 20 && output.max_total_instances == 5
    error_message = "The module default is 5 instances x 4 vCPUs = 20 vCPUs, ceiling 20."
  }
}

run "emr_module_sixteen_vcpu_fallback_passes" {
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
    max_total_instances      = 4
    max_vcpus                = 16
  }

  assert {
    condition     = output.max_total_vcpus == 16 && output.max_vcpus == 16 && output.max_total_instances == 4
    error_message = "The 16 vCPU fallback is 4 instances x 4 vCPUs = 16 vCPUs, ceiling 16."
  }
}
