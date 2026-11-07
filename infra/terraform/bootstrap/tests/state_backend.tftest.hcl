# Phase-13 D-02 items 13 and 14, D-03 item 6, closing review-4 m3 and residual R3. Mock providers
# only: no credentials, no AWS call.
#
#   exact state key   the roles reach <env>/terraform.tfstate (and the .tflock object where they
#                     write the lock), never a prefix wildcard
#   state backend     the bootstrap creates the state bucket (versioning, public access block,
#                     SSE-KMS, deny non-TLS, no expiry) and its own KMS key (policy for exactly the
#                     four roles plus the account administration statement, tag Environment=shared)
#   never destroyed   the cleanup role has explicit Denies on the backend and no Allow reaching it

mock_provider "aws" {
  mock_data "aws_caller_identity" {
    defaults = {
      account_id = "123456789012"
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

variables {
  environment         = "dev"
  sso_account_id      = "123456789012"
  sso_role_name       = "AWSReservedSSO_AdministratorAccess_2bba6f730bc64584"
  state_bucket_name   = "scholarchain-tfstate-test"
  budget_alert_emails = ["budget-alerts@example.invalid"]
}

# ---------------------------------------------------------------------------------------------
# Item 13: exact state key.
# ---------------------------------------------------------------------------------------------

run "apply_and_cleanup_state_access_is_the_exact_key_and_its_lock_object" {
  command = plan

  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.state_readwrite.statement :
      s.sid == "ReadWriteThisEnvironmentState" && toset(s.actions) == toset(["s3:GetObject", "s3:PutObject"]) && toset(s.resources) == toset(["arn:aws:s3:::scholarchain-tfstate-test/dev/terraform.tfstate"])
    ])
    error_message = "Apply and cleanup may Get and Put exactly dev/terraform.tfstate."
  }

  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.state_readwrite.statement :
      s.sid == "StateLockfile" && toset(s.actions) == toset(["s3:GetObject", "s3:PutObject", "s3:DeleteObject"]) && toset(s.resources) == toset(["arn:aws:s3:::scholarchain-tfstate-test/dev/terraform.tfstate.tflock"])
    ])
    error_message = "Apply and cleanup may Get, Put and Delete exactly the lock object dev/terraform.tfstate.tflock."
  }

  # No object ARN with a wildcard anywhere in the state grants; ListBucket is on the bucket ARN.
  assert {
    condition = alltrue([
      for s in data.aws_iam_policy_document.state_readwrite.statement :
      contains(s.actions, "s3:ListBucket") || alltrue([for r in s.resources : !strcontains(r, "*")])
    ])
    error_message = "State object grants may not contain a wildcard."
  }

  assert {
    condition = alltrue([
      for s in data.aws_iam_policy_document.state_readwrite.statement :
      !contains(s.actions, "s3:ListBucket") || (toset(s.resources) == toset(["arn:aws:s3:::scholarchain-tfstate-test"]) && anytrue([for c in s.condition : c.variable == "s3:prefix" && toset(c.values) == toset(["env:/*", "dev/*"])]))
    ])
    error_message = "ListBucket is on the bucket ARN only, restricted to the env:/ workspace listing and the dev/ prefix."
  }
}

run "plan_role_state_access_is_the_exact_key_and_a_lock_object" {
  command = plan

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.plan["state-plan"].policy).Statement :
      s.Sid == "ReadThisEnvironmentState" && s.Action == ["s3:GetObject"] && s.Resource == ["arn:aws:s3:::scholarchain-tfstate-test/dev/terraform.tfstate"]
    ])
    error_message = "The plan role reads exactly dev/terraform.tfstate."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.plan["state-plan"].policy).Statement :
      s.Sid == "TakeAndReleaseTheStateLock" && s.Resource == ["arn:aws:s3:::scholarchain-tfstate-test/dev/terraform.tfstate.tflock"]
    ])
    error_message = "The plan role writes only the exact lock object."
  }

  assert {
    condition = alltrue([
      for s in jsondecode(aws_iam_policy.plan["state-plan"].policy).Statement :
      s.Action == ["s3:ListBucket"] || alltrue([for r in s.Resource : !strcontains(r, "*")])
    ])
    error_message = "The plan role's state object grants may not contain a wildcard."
  }
}

run "ops_read_reads_the_exact_state_key_and_nothing_else_in_the_bucket" {
  command = plan

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.ops_read["inventory"].policy).Statement :
      s.Sid == "ReadThisEnvironmentState" && s.Action == ["s3:GetObject"] && s.Resource == ["arn:aws:s3:::scholarchain-tfstate-test/dev/terraform.tfstate"]
    ])
    error_message = "ops-read reads exactly dev/terraform.tfstate (not the lock object, no write)."
  }

  assert {
    condition = alltrue(flatten([
      for k, p in aws_iam_policy.ops_read : [
        for s in jsondecode(p.policy).Statement :
        !anytrue([for r in s.Resource : strcontains(r, "scholarchain-tfstate-test/")]) || (s.Sid == "ReadThisEnvironmentState" && s.Action == ["s3:GetObject"])
      ]
    ]))
    error_message = "The only object-level grant on the state bucket in the ops-read role is GetObject on the state key."
  }
}

# ---------------------------------------------------------------------------------------------
# Item 14: the state bucket.
# ---------------------------------------------------------------------------------------------

run "state_bucket_is_versioned_private_encrypted_tls_only_and_never_expires" {
  command = plan

  assert {
    condition     = aws_s3_bucket.state.bucket == "scholarchain-tfstate-test" && aws_s3_bucket_versioning.state.versioning_configuration[0].status == "Enabled"
    error_message = "The state bucket exists under var.state_bucket_name and is versioned."
  }

  assert {
    condition     = aws_s3_bucket_public_access_block.state.block_public_acls && aws_s3_bucket_public_access_block.state.block_public_policy && aws_s3_bucket_public_access_block.state.ignore_public_acls && aws_s3_bucket_public_access_block.state.restrict_public_buckets
    error_message = "The state bucket must block all public access."
  }

  assert {
    condition     = one(one(aws_s3_bucket_server_side_encryption_configuration.state.rule).apply_server_side_encryption_by_default).sse_algorithm == "aws:kms"
    error_message = "The state bucket default encryption must be SSE-KMS."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_s3_bucket_policy.state.policy).Statement :
      s.Sid == "DenyInsecureTransport" && s.Effect == "Deny" && s.Principal == "*" && s.Condition.Bool["aws:SecureTransport"] == "false" && contains(s.Resource, "arn:aws:s3:::scholarchain-tfstate-test") && contains(s.Resource, "arn:aws:s3:::scholarchain-tfstate-test/*")
    ])
    error_message = "The state bucket policy must deny non-TLS requests on the bucket and its objects."
  }

  # No lifecycle expiry of any kind (state and its versions are kept).
  assert {
    condition = alltrue([
      for r in aws_s3_bucket_lifecycle_configuration.state.rule :
      length(r.expiration) == 0 && length(r.noncurrent_version_expiration) == 0 && length(r.transition) == 0 && length(r.noncurrent_version_transition) == 0
    ])
    error_message = "The state bucket may have no expiration or transition rule."
  }

  assert {
    condition     = aws_s3_bucket.state.tags["Environment"] == "shared"
    error_message = "The state bucket carries Environment=shared."
  }
}

run "state_key_has_the_shared_tag_rotation_and_a_policy_for_exactly_the_four_roles" {
  command = plan

  assert {
    condition     = aws_kms_key.state.enable_key_rotation && aws_kms_key.state.tags["Environment"] == "shared"
    error_message = "The state key rotates and carries Environment=shared (so no Environment=<env> grant matches it)."
  }

  assert {
    condition     = aws_kms_alias.state.name == "alias/scholarchain-tfstate-dev"
    error_message = "The state key alias is alias/scholarchain-tfstate-<env> (not the stack's alias/scholarchain-<env>)."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_kms_key.state.policy).Statement :
      s.Sid == "AccountAdministration" && s.Principal.AWS == "arn:aws:iam::123456789012:root" && s.Action == "kms:*"
    ])
    error_message = "The state key policy must keep the account administration statement."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_kms_key.state.policy).Statement :
      s.Sid == "StateWritersUseTheKeyThroughS3" && toset(s.Principal.AWS) == toset([
        "arn:aws:iam::123456789012:role/scholarchain-dev-tf-apply",
        "arn:aws:iam::123456789012:role/scholarchain-dev-tf-cleanup",
        "arn:aws:iam::123456789012:role/scholarchain-dev-tf-plan",
      ]) && toset(s.Action) == toset(["kms:Decrypt", "kms:GenerateDataKey"]) && s.Condition.StringEquals["kms:ViaService"] == "s3.us-east-1.amazonaws.com"
    ])
    error_message = "tf-apply, tf-cleanup and tf-plan get Decrypt and GenerateDataKey, through S3 only."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_kms_key.state.policy).Statement :
      s.Sid == "StateReadersUseTheKeyThroughS3" && s.Principal.AWS == ["arn:aws:iam::123456789012:role/scholarchain-dev-ops-read"] && s.Action == ["kms:Decrypt"]
    ])
    error_message = "ops-read gets Decrypt only (it never writes state)."
  }

  # Every statement is one of the four known ones: nobody else is named, and no "*" principal.
  assert {
    condition = alltrue([
      for s in jsondecode(aws_kms_key.state.policy).Statement :
      contains(["AccountAdministration", "StateWritersUseTheKeyThroughS3", "StateReadersUseTheKeyThroughS3", "TerraformRolesDescribeTheKey"], s.Sid) && s.Principal.AWS != "*"
    ])
    error_message = "The state key policy may hold only the four documented statements and no public principal."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_kms_key.state.policy).Statement :
      s.Sid == "TerraformRolesDescribeTheKey" && s.Action == ["kms:DescribeKey"] && length(s.Principal.AWS) == 4
    ])
    error_message = "All four roles may DescribeKey, nothing more."
  }
}

run "state_backend_outputs_the_backend_config_values_and_the_bootstrap_key" {
  command = plan

  assert {
    condition     = output.state_key == "dev/terraform.tfstate" && output.bootstrap_state_key == "bootstrap/dev/terraform.tfstate"
    error_message = "The bootstrap must output the stack state key and the bootstrap state key (the bucket name and key ARN outputs are known after apply)."
  }
}

# ---------------------------------------------------------------------------------------------
# Never destroyable by the stack cleanup role.
# ---------------------------------------------------------------------------------------------

run "cleanup_role_cannot_touch_the_state_backend" {
  command = plan

  # Explicit Denies.
  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-iam"].policy).Statement :
      s.Sid == "ProtectBootstrapStateObjects" && s.Effect == "Deny" && s.Action == ["s3:*"] && s.Resource == ["arn:aws:s3:::scholarchain-tfstate-test/bootstrap/*"]
    ])
    error_message = "The cleanup role must be denied every action on the bootstrap state objects."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-iam"].policy).Statement :
      s.Sid == "ProtectStateKey" && s.Effect == "Deny" && contains(s.Action, "kms:ScheduleKeyDeletion") && contains(s.Action, "kms:PutKeyPolicy") && contains(s.Action, "kms:DisableKey") && s.Condition.StringEquals["aws:ResourceTag/Environment"] == "shared"
    ])
    error_message = "The cleanup role must be denied key deletion, disabling and policy changes on the Environment=shared state key."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-iam"].policy).Statement :
      s.Sid == "ProtectStateKeyAlias" && s.Effect == "Deny" && s.Resource == ["arn:aws:kms:us-east-1:123456789012:alias/scholarchain-tfstate-dev"]
    ])
    error_message = "The cleanup role must be denied alias changes on the state key alias."
  }

  # The bucket-level Deny of the cleanup stores part stays.
  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-stores"].policy).Statement :
      s.Sid == "ProtectStateBucket" && s.Effect == "Deny" && contains(s.Action, "s3:DeleteBucket") && s.Resource == ["arn:aws:s3:::scholarchain-tfstate-test"]
    ])
    error_message = "The cleanup role must keep its explicit bucket-level Deny on the state bucket."
  }

  # No jsonencoded cleanup Allow names the state bucket; the object grant of the cleanup role is the
  # shared exact-key document tested above.
  assert {
    condition = alltrue(flatten([
      for k in ["delete-network", "delete-service", "delete-stores", "delete-iam"] : [
        for s in jsondecode(aws_iam_policy.cleanup[k].policy).Statement :
        s.Effect != "Allow" || !anytrue([for r in s.Resource : strcontains(r, "tfstate")])
      ]
    ]))
    error_message = "No cleanup Allow may name the state bucket."
  }

  # The environment-wide grants do not match the state bucket name.
  assert {
    condition     = !startswith(var.state_bucket_name, "scholarchain-${var.environment}-")
    error_message = "The state bucket name must be outside the scholarchain-<env>-* prefix of every environment grant."
  }
}

run "a_state_bucket_name_inside_the_environment_prefix_is_refused" {
  command = plan

  variables {
    state_bucket_name = "scholarchain-dev-tfstate"
  }

  expect_failures = [var.state_bucket_name]
}

run "a_dev_prefixed_state_bucket_name_is_refused_in_the_staging_bootstrap" {
  command = plan

  variables {
    environment       = "staging"
    state_bucket_name = "scholarchain-dev-tfstate"
  }

  expect_failures = [var.state_bucket_name]
}

run "a_staging_prefixed_state_bucket_name_is_refused_in_the_dev_bootstrap" {
  command = plan

  variables {
    state_bucket_name = "scholarchain-staging-tfstate"
  }

  expect_failures = [var.state_bucket_name]
}

run "an_sso_account_other_than_the_bootstrap_account_is_refused" {
  command = plan

  variables {
    sso_account_id = "999999999999"
  }

  expect_failures = [data.aws_caller_identity.current]
}

run "an_sso_account_other_than_the_allowed_account_is_refused" {
  command = plan

  variables {
    allowed_account_id = "999999999999"
  }

  expect_failures = [var.sso_account_id]
}

run "an_invalid_state_bucket_name_is_refused" {
  command = plan

  variables {
    state_bucket_name = "Scholarchain_State"
  }

  expect_failures = [var.state_bucket_name]
}

run "staging_has_its_own_bucket_and_key_and_the_staging_roles" {
  command = plan

  variables {
    environment       = "staging"
    state_bucket_name = "scholarchain-tfstate-staging-test"
  }

  assert {
    condition     = output.state_key == "staging/terraform.tfstate" && aws_kms_alias.state.name == "alias/scholarchain-tfstate-staging"
    error_message = "Staging keeps its own state key and key alias."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_kms_key.state.policy).Statement :
      s.Sid == "StateReadersUseTheKeyThroughS3" && s.Principal.AWS == ["arn:aws:iam::123456789012:role/scholarchain-staging-ops-read"]
    ])
    error_message = "The staging state key policy names the staging roles."
  }
}
