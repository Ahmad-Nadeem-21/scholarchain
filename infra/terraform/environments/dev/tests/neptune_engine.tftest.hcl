# Pins the Neptune engine version and the parameter group family (phase-14 D-10).
#
# The first smoke apply failed with InvalidParameterCombination: a neptune1.3 cluster parameter
# group with a 1.4.x engine. The family is now DERIVED from an explicit four-part engine version,
# so a mismatch cannot be written. Mock providers only; run from environments/dev with
# `terraform test`.

mock_provider "aws" {
  mock_data "aws_partition" {
    defaults = {
      partition = "aws"
    }
  }

  mock_data "aws_caller_identity" {
    defaults = {
      account_id = "123456789012"
    }
  }

  mock_data "aws_iam_policy_document" {
    defaults = {
      json = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"sts:AssumeRole\",\"Principal\":{\"Service\":\"rds.amazonaws.com\"}}]}"
    }
  }
}

variables {
  permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
}

run "default_engine_is_an_explicit_1_4_version_with_the_neptune1_4_family" {
  command = plan

  module {
    source = "../../modules/neptune"
  }

  variables {
    name_prefix         = "scholarchain-dev-bounded"
    environment         = "dev"
    run_scope           = "bounded"
    data_subnet_ids     = ["subnet-00000000000000001", "subnet-00000000000000002"]
    security_group_id   = "sg-00000000000000001"
    kms_key_arn         = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    curated_bucket_arn  = "arn:aws:s3:::scholarchain-dev-curated"
    deletion_protection = false
    skip_final_snapshot = true
  }

  assert {
    condition     = aws_neptune_cluster.this.engine_version == "1.4.8.1" && aws_neptune_cluster.this.engine == "neptune"
    error_message = "The cluster must pin the explicit engine version 1.4.8.1 (never the engine default)."
  }

  assert {
    condition     = aws_neptune_cluster_parameter_group.this.family == "neptune1.4"
    error_message = "A 1.4.x engine needs the neptune1.4 parameter group family (neptune1.3 gave InvalidParameterCombination)."
  }

  # The family is part of the name, so a family change never collides with the old group, and the
  # group is created before the old one is destroyed.
  assert {
    condition     = aws_neptune_cluster_parameter_group.this.name == "scholarchain-dev-bounded-graph-params-neptune1-4"
    error_message = "The parameter group name must carry the family (scholarchain-<env>-<scope>-graph-params-neptune1-4)."
  }

  # The two parameters Terraform sets are the same in the 1.3 and 1.4 families.
  assert {
    condition = toset([for p in aws_neptune_cluster_parameter_group.this.parameter : p.name]) == toset(["neptune_enable_audit_log", "neptune_query_timeout"]) && (
      [for p in aws_neptune_cluster_parameter_group.this.parameter : p.value if p.name == "neptune_enable_audit_log"] == ["1"]
    )
    error_message = "The cluster parameter group must set exactly neptune_enable_audit_log=1 and neptune_query_timeout."
  }

  # Serverless, IAM authentication and encryption are unchanged.
  assert {
    condition     = aws_neptune_cluster_instance.writer.instance_class == "db.serverless" && aws_neptune_cluster.this.iam_database_authentication_enabled == true && aws_neptune_cluster.this.storage_encrypted == true
    error_message = "The cluster must stay serverless with IAM database authentication and storage encryption."
  }

  assert {
    condition     = aws_neptune_cluster.this.neptune_cluster_parameter_group_name == aws_neptune_cluster_parameter_group.this.name
    error_message = "The cluster must use the parameter group created by this module."
  }
}

run "a_1_3_engine_derives_the_neptune1_3_family" {
  command = plan

  module {
    source = "../../modules/neptune"
  }

  variables {
    name_prefix         = "scholarchain-dev-bounded"
    environment         = "dev"
    run_scope           = "bounded"
    data_subnet_ids     = ["subnet-00000000000000001", "subnet-00000000000000002"]
    security_group_id   = "sg-00000000000000001"
    kms_key_arn         = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    curated_bucket_arn  = "arn:aws:s3:::scholarchain-dev-curated"
    deletion_protection = false
    skip_final_snapshot = true
    engine_version      = "1.3.4.0"
  }

  assert {
    condition     = aws_neptune_cluster.this.engine_version == "1.3.4.0" && aws_neptune_cluster_parameter_group.this.family == "neptune1.3"
    error_message = "A 1.3.x engine must derive the neptune1.3 family (family and version cannot drift)."
  }
}

run "the_engine_default_or_a_partial_version_is_refused" {
  command = plan

  module {
    source = "../../modules/neptune"
  }

  variables {
    name_prefix         = "scholarchain-dev-bounded"
    environment         = "dev"
    run_scope           = "bounded"
    data_subnet_ids     = ["subnet-00000000000000001", "subnet-00000000000000002"]
    security_group_id   = "sg-00000000000000001"
    kms_key_arn         = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    curated_bucket_arn  = "arn:aws:s3:::scholarchain-dev-curated"
    deletion_protection = false
    skip_final_snapshot = true
    engine_version      = "1.4"
  }

  expect_failures = [var.engine_version]
}

run "the_1_5_line_is_refused_until_reviewed" {
  command = plan

  module {
    source = "../../modules/neptune"
  }

  variables {
    name_prefix         = "scholarchain-dev-bounded"
    environment         = "dev"
    run_scope           = "bounded"
    data_subnet_ids     = ["subnet-00000000000000001", "subnet-00000000000000002"]
    security_group_id   = "sg-00000000000000001"
    kms_key_arn         = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    curated_bucket_arn  = "arn:aws:s3:::scholarchain-dev-curated"
    deletion_protection = false
    skip_final_snapshot = true
    engine_version      = "1.5.0.0"
  }

  expect_failures = [var.engine_version]
}
