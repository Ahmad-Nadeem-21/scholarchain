# Pins the prevent_destroy mechanism (phase-11 D-02 item 4) and the one-AZ endpoint decision
# (D-02 item 1). Mock providers only; run from environments/dev with `terraform test`.
#
# lifecycle.prevent_destroy must be a literal, so each stateful resource exists in a protected or
# an unprotected variant selected by var.protect_stateful. These tests assert which variant is
# built, by counting the resources that exist, so a change of the tier is a visible test change.

variables {
  permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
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

run "dev_has_no_prevent_destroy_and_one_endpoint_az" {
  command = plan

  variables {
    image_tag      = "abcdef1"
    snapshot_label = "2026-09-01"
  }

  assert {
    condition = alltrue([
      output.stateful_protection.kms == false,
      output.stateful_protection.buckets == false,
      output.stateful_protection.tables == false,
      output.stateful_protection.vectors == false,
      output.stateful_protection.ecr == false,
    ])
    error_message = "dev must build the unprotected variants (no prevent_destroy)."
  }

  # These outputs report the ACTUAL resource attributes (aws_neptune_cluster.deletion_protection,
  # every aws_dynamodb_table.deletion_protection_enabled, aws_lb.enable_deletion_protection), not the
  # input variable (12b review m3).
  assert {
    condition     = output.stateful_protection.neptune == false && output.stateful_protection.dynamodb == false && output.stateful_protection.dynamodb_any == false && output.stateful_protection.alb == false
    error_message = "dev deletion protection must be off so that session teardown works."
  }

  # phase-11 D-04 m5: dev takes no final Neptune snapshot.
  assert {
    condition     = output.stateful_protection.neptune_skip_snap == true
    error_message = "dev must skip the final Neptune snapshot (skip_final_snapshot = true)."
  }

  assert {
    condition     = output.stateful_protection.endpoints == 1
    error_message = "dev interface endpoints must be placed in exactly one Availability Zone."
  }
}

# Phase 15 D-08 item 1: the S1 session keeps a final snapshot WITHOUT turning on protect_stateful (the data tier
# stays unprotected so that the full cleanup still works), and the S2 session restores from it.
run "dev_s1_keeps_the_final_snapshot_without_protecting_the_data_tier" {
  command = plan

  variables {
    image_tag           = "abcdef1"
    snapshot_label      = "2026-09-01"
    keep_final_snapshot = true
  }

  assert {
    condition     = output.stateful_protection.neptune_skip_snap == false && output.stateful_protection.neptune_restored_from == null
    error_message = "keep_final_snapshot = true makes the cluster keep a final snapshot and restores from none."
  }

  assert {
    condition = alltrue([
      output.stateful_protection.kms == false,
      output.stateful_protection.buckets == false,
      output.stateful_protection.tables == false,
      output.stateful_protection.vectors == false,
      output.stateful_protection.ecr == false,
      output.stateful_protection.neptune == false,
    ])
    error_message = "keep_final_snapshot must not turn on any prevent_destroy or deletion protection (decoupled from protect_stateful)."
  }
}

run "dev_s2_restores_the_graph_from_the_snapshot_s1_kept" {
  command = plan

  variables {
    image_tag                   = "abcdef1"
    snapshot_label              = "2026-09-01"
    neptune_snapshot_identifier = "scholarchain-dev-bounded-graph-final-20261115093000"
  }

  assert {
    condition     = output.stateful_protection.neptune_restored_from == "scholarchain-dev-bounded-graph-final-20261115093000" && output.stateful_protection.neptune_skip_snap == true
    error_message = "S2 restores the named snapshot and (by default) keeps no snapshot of its own."
  }
}

run "dev_snapshot_identifier_of_another_environment_is_refused" {
  command = plan

  variables {
    image_tag                   = "abcdef1"
    snapshot_label              = "2026-09-01"
    neptune_snapshot_identifier = "scholarchain-staging-bounded-graph-final-20261115093000"
  }

  expect_failures = [var.neptune_snapshot_identifier]
}

run "kms_protected_variant" {
  command = plan

  module {
    source = "../../modules/kms"
  }

  variables {
    environment      = "staging"
    region           = "us-east-1"
    protect_stateful = true
  }

  assert {
    condition     = length(aws_kms_key.protected) == 1 && length(aws_kms_key.unprotected) == 0
    error_message = "protect_stateful = true must build only the protected key."
  }
}

run "kms_unprotected_variant" {
  command = plan

  module {
    source = "../../modules/kms"
  }

  variables {
    environment      = "dev"
    region           = "us-east-1"
    protect_stateful = false
  }

  assert {
    condition     = length(aws_kms_key.protected) == 0 && length(aws_kms_key.unprotected) == 1
    error_message = "protect_stateful = false must build only the unprotected key."
  }
}

run "data_lake_protected_variant" {
  command = plan

  module {
    source = "../../modules/data_lake"
  }

  variables {
    environment            = "staging"
    run_scope              = "bounded"
    kms_key_arn            = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    protect_stateful       = true
    access_log_bucket_name = "scholarchain-staging-access-logs-test"
  }

  assert {
    condition     = length(aws_s3_bucket.protected) == 3 && length(aws_s3_bucket.unprotected) == 0
    error_message = "protect_stateful = true must build the three protected buckets only."
  }
}

run "data_lake_unprotected_variant" {
  command = plan

  module {
    source = "../../modules/data_lake"
  }

  variables {
    environment            = "dev"
    run_scope              = "bounded"
    kms_key_arn            = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    protect_stateful       = false
    access_log_bucket_name = "scholarchain-dev-access-logs-test"
  }

  assert {
    condition     = length(aws_s3_bucket.protected) == 0 && length(aws_s3_bucket.unprotected) == 3
    error_message = "protect_stateful = false must build the three unprotected buckets only."
  }

  # Evidence for the checkov findings justified as graph limitations (data_lake bucket skips).
  assert {
    condition     = output.controls.public_access_blocked
    error_message = "Every data-lake bucket must have all four public-access-block settings on."
  }

  assert {
    condition     = output.controls.kms_default_encryption
    error_message = "Every data-lake bucket must default to SSE-KMS."
  }

  assert {
    condition     = output.controls.logged_buckets == 3 && output.controls.versioned_buckets == 2
    error_message = "Three buckets log to the access-log bucket; curated and artifact (not raw) are versioned."
  }

  assert {
    condition     = output.controls.lifecycle_rules.raw == 1 && output.controls.lifecycle_rules.curated == 3 && output.controls.lifecycle_rules.artifact == 3
    error_message = "Raw, curated and artifact buckets each need their lifecycle configuration (1, 3 and 3 rules)."
  }
}

run "dynamodb_protected_variant" {
  command = plan

  module {
    source = "../../modules/dynamodb"
  }

  variables {
    environment         = "staging"
    run_scope           = "bounded"
    kms_key_arn         = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    deletion_protection = true
    protect_stateful    = true
  }

  assert {
    condition     = length(aws_dynamodb_table.durable_protected) == 4 && length(aws_dynamodb_table.durable_unprotected) == 0
    error_message = "protect_stateful = true must build the four durable tables as protected."
  }
}

run "dynamodb_unprotected_variant" {
  command = plan

  module {
    source = "../../modules/dynamodb"
  }

  variables {
    environment         = "dev"
    run_scope           = "bounded"
    kms_key_arn         = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    deletion_protection = false
    protect_stateful    = false
  }

  assert {
    condition     = length(aws_dynamodb_table.durable_protected) == 0 && length(aws_dynamodb_table.durable_unprotected) == 4
    error_message = "protect_stateful = false must build the four durable tables as unprotected."
  }
}

run "s3_vectors_protected_variant" {
  command = plan

  module {
    source = "../../modules/s3_vectors"
  }

  variables {
    environment      = "staging"
    run_scope        = "bounded"
    kms_key_arn      = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    protect_stateful = true
  }

  assert {
    condition     = length(aws_s3vectors_vector_bucket.protected) == 1 && length(aws_s3vectors_vector_bucket.unprotected) == 0 && length(aws_s3vectors_index.protected) == 5 && length(aws_s3vectors_index.unprotected) == 0
    error_message = "protect_stateful = true must build the vector bucket and five indexes as protected."
  }
}

run "s3_vectors_unprotected_variant" {
  command = plan

  module {
    source = "../../modules/s3_vectors"
  }

  variables {
    environment      = "dev"
    run_scope        = "bounded"
    kms_key_arn      = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    protect_stateful = false
  }

  assert {
    condition     = length(aws_s3vectors_vector_bucket.protected) == 0 && length(aws_s3vectors_vector_bucket.unprotected) == 1 && length(aws_s3vectors_index.protected) == 0 && length(aws_s3vectors_index.unprotected) == 5
    error_message = "protect_stateful = false must build the vector bucket and five indexes as unprotected."
  }
}

run "ecr_protected_variant" {
  command = plan

  module {
    source = "../../modules/ecr"
  }

  variables {
    name_prefix      = "scholarchain-staging"
    kms_key_arn      = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    protect_stateful = true
  }

  assert {
    condition     = length(aws_ecr_repository.protected) == 1 && length(aws_ecr_repository.unprotected) == 0
    error_message = "protect_stateful = true must build only the protected repository."
  }
}

run "ecr_unprotected_variant" {
  command = plan

  module {
    source = "../../modules/ecr"
  }

  variables {
    name_prefix      = "scholarchain-dev"
    kms_key_arn      = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    protect_stateful = false
  }

  assert {
    condition     = length(aws_ecr_repository.protected) == 0 && length(aws_ecr_repository.unprotected) == 1
    error_message = "protect_stateful = false must build only the unprotected repository."
  }
}

run "network_places_endpoints_in_the_requested_number_of_azs" {
  command = plan

  module {
    source = "../../modules/network"
  }

  variables {
    name_prefix       = "scholarchain-dev"
    environment       = "dev"
    region            = "us-east-1"
    vpc_cidr          = "10.20.0.0/16"
    kms_key_arn       = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    endpoint_az_count = 1

    run_scope                = "bounded"
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
  }

  assert {
    condition     = output.endpoint_az_count == 1 && output.interface_endpoint_count == 10
    error_message = "One endpoint AZ and ten interface endpoints (no SSM trio without demo access) expected."
  }
}

run "network_demo_access_adds_the_ssm_endpoints" {
  command = plan

  module {
    source = "../../modules/network"
  }

  variables {
    name_prefix        = "scholarchain-dev"
    environment        = "dev"
    region             = "us-east-1"
    vpc_cidr           = "10.20.0.0/16"
    kms_key_arn        = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    endpoint_az_count  = 1
    enable_demo_access = true

    run_scope                = "bounded"
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
  }

  assert {
    condition     = output.interface_endpoint_count == 13 && contains(output.interface_endpoint_services, "ssmmessages")
    error_message = "Demo access must add exactly the ssm, ssmmessages and ec2messages interface endpoints."
  }
}
