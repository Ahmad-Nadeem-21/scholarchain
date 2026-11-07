# Phase-13 D-02 items 1, 2 and 8 and D-03 items 2 and 3. Mock providers only: no credentials,
# no AWS call.
#
#   items 1 and 2  synthesis and EMR adjudication use the Amazon Nova 2 Lite geographic profile;
#                  Haiku stays a config-only switch-back
#   DLQ            the worker task gets SCHOLARCHAIN_EMBEDDING_DLQ_URL, and the worker role gets
#                  sqs:GetQueueAttributes on the DLQ and nothing else on it
#   smoke secret   dev only, a container with no value, no role may read it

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

# ---------------------------------------------------------------------------------------------
# Item 1: synthesis -> Nova 2 Lite.
# ---------------------------------------------------------------------------------------------

run "synthesis_model_id_default_is_the_nova_2_lite_profile" {
  command = plan

  assert {
    condition     = output.environment_variables_api["SCHOLARCHAIN_SYNTHESIS_MODEL_ID"] == "us.amazon.nova-2-lite-v1:0"
    error_message = "SCHOLARCHAIN_SYNTHESIS_MODEL_ID must default to us.amazon.nova-2-lite-v1:0."
  }

  assert {
    condition     = !contains(keys(output.environment_variables_worker), "SCHOLARCHAIN_SYNTHESIS_MODEL_ID") && !contains(keys(output.environment_variables_loader), "SCHOLARCHAIN_SYNTHESIS_MODEL_ID")
    error_message = "Only the api task receives the synthesis model ID."
  }
}

run "api_role_invokes_only_the_nova_2_lite_profile_and_its_foundation_models" {
  command = plan

  module {
    source = "../../modules/iam"
  }

  variables {
    name_prefix                 = "scholarchain-dev-bounded"
    environment                 = "dev"
    run_scope                   = "bounded"
    region                      = "us-east-1"
    kms_key_arn                 = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    curated_bucket_arn          = "arn:aws:s3:::scholarchain-dev-curated"
    artifact_bucket_arn         = "arn:aws:s3:::scholarchain-dev-artifacts"
    queue_arn                   = "arn:aws:sqs:us-east-1:123456789012:scholarchain-dev-embedding"
    dlq_arn                     = "arn:aws:sqs:us-east-1:123456789012:scholarchain-dev-embedding-dlq"
    neptune_cluster_resource_id = "cluster-ABCDEFGHIJKLMNOP"
    api_auth_secret_arn         = "arn:aws:secretsmanager:us-east-1:123456789012:secret:scholarchain/dev/api-auth-AbCdEf"
    ecr_repository_arn          = "arn:aws:ecr:us-east-1:123456789012:repository/scholarchain-dev-services"
    ecs_cluster_name            = "scholarchain-dev-bounded"
    log_group_arns              = { api = "arn:aws:logs:us-east-1:123456789012:log-group:/scholarchain/dev/api" }
    table_arns = {
      run-ledger        = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-run-ledger"
      entity-link-cache = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-entity-link-cache"
      artifact-registry = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-artifact-registry"
      query-session     = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-query-session"
      evidence-bundle   = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-evidence-bundle"
    }
    vector_index_arns = {
      a = "arn:aws:s3vectors:us-east-1:123456789012:bucket/scholarchain-dev-vectors/index/a"
    }
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
  }

  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.api.statement :
      s.sid == "InvokeSynthesisProfile" && toset(s.resources) == toset(["arn:aws:bedrock:us-east-1:123456789012:inference-profile/us.amazon.nova-2-lite-v1:0"]) && toset(s.actions) == toset(["bedrock:InvokeModel"])
    ])
    error_message = "The api role must invoke the Nova 2 Lite inference profile ARN (account-scoped, us-east-1) and nothing else in that statement."
  }

  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.api.statement :
      s.sid == "InvokeSynthesisFoundationModelViaProfile" &&
      toset(s.resources) == toset([
        "arn:aws:bedrock:us-east-1::foundation-model/amazon.nova-2-lite-v1:0",
        "arn:aws:bedrock:us-east-2::foundation-model/amazon.nova-2-lite-v1:0",
        "arn:aws:bedrock:us-west-2::foundation-model/amazon.nova-2-lite-v1:0",
      ]) &&
      anytrue([for c in s.condition : c.variable == "bedrock:InferenceProfileArn" && toset(c.values) == toset(["arn:aws:bedrock:us-east-1:123456789012:inference-profile/us.amazon.nova-2-lite-v1:0"])])
    ])
    error_message = "The Nova 2 Lite foundation models (us-east-1, us-east-2, us-west-2) must be reachable only through the inference profile."
  }

  assert {
    condition     = !strcontains(jsonencode(data.aws_iam_policy_document.api.statement), "anthropic")
    error_message = "No Haiku grant may remain in the api role."
  }
}

run "haiku_is_a_config_only_switch_back" {
  command = plan

  module {
    source = "../../modules/iam"
  }

  variables {
    name_prefix                    = "scholarchain-dev-bounded"
    environment                    = "dev"
    run_scope                      = "bounded"
    region                         = "us-east-1"
    kms_key_arn                    = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    curated_bucket_arn             = "arn:aws:s3:::scholarchain-dev-curated"
    artifact_bucket_arn            = "arn:aws:s3:::scholarchain-dev-artifacts"
    queue_arn                      = "arn:aws:sqs:us-east-1:123456789012:scholarchain-dev-embedding"
    dlq_arn                        = "arn:aws:sqs:us-east-1:123456789012:scholarchain-dev-embedding-dlq"
    neptune_cluster_resource_id    = "cluster-ABCDEFGHIJKLMNOP"
    api_auth_secret_arn            = "arn:aws:secretsmanager:us-east-1:123456789012:secret:scholarchain/dev/api-auth-AbCdEf"
    ecr_repository_arn             = "arn:aws:ecr:us-east-1:123456789012:repository/scholarchain-dev-services"
    ecs_cluster_name               = "scholarchain-dev-bounded"
    log_group_arns                 = { api = "arn:aws:logs:us-east-1:123456789012:log-group:/scholarchain/dev/api" }
    synthesis_inference_profile_id = "us.anthropic.claude-haiku-5-5"
    synthesis_foundation_model_id  = "anthropic.claude-haiku-5-5"
    table_arns = {
      run-ledger        = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-run-ledger"
      entity-link-cache = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-entity-link-cache"
      artifact-registry = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-artifact-registry"
      query-session     = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-query-session"
      evidence-bundle   = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-evidence-bundle"
    }
    vector_index_arns = {
      a = "arn:aws:s3vectors:us-east-1:123456789012:bucket/scholarchain-dev-vectors/index/a"
    }
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
  }

  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.api.statement :
      s.sid == "InvokeSynthesisProfile" && toset(s.resources) == toset(["arn:aws:bedrock:us-east-1:123456789012:inference-profile/us.anthropic.claude-haiku-5-5"])
    ])
    error_message = "Switching back to Haiku must be possible by variables only."
  }
}

# ---------------------------------------------------------------------------------------------
# Item 2: EMR entity-resolution adjudication -> Nova 2 Lite (still gated).
# ---------------------------------------------------------------------------------------------

run "emr_adjudication_is_off_by_default" {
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
    condition     = !anytrue([for s in data.aws_iam_policy_document.ec2.statement : contains(s.actions, "bedrock:InvokeModel")])
    error_message = "allow_adjudication_bedrock = false must grant no Bedrock action to the EMR instance profile."
  }
}

run "emr_adjudication_enabled_grants_the_nova_2_lite_profile_only" {
  command = plan

  module {
    source = "../../modules/emr"
  }

  variables {
    name_prefix                = "scholarchain-dev-bounded"
    environment                = "dev"
    run_scope                  = "bounded"
    region                     = "us-east-1"
    kms_key_arn                = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    raw_bucket_arn             = "arn:aws:s3:::scholarchain-dev-raw"
    curated_bucket_arn         = "arn:aws:s3:::scholarchain-dev-curated"
    artifact_bucket_arn        = "arn:aws:s3:::scholarchain-dev-artifacts"
    artifact_bucket_name       = "scholarchain-dev-artifacts"
    permissions_boundary_arn   = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
    allow_adjudication_bedrock = true
  }

  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.ec2.statement :
      s.sid == "InvokeAdjudicationProfile" && toset(s.resources) == toset(["arn:aws:bedrock:us-east-1:123456789012:inference-profile/us.amazon.nova-2-lite-v1:0"])
    ])
    error_message = "EMR adjudication must be granted the Nova 2 Lite inference profile."
  }

  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.ec2.statement :
      s.sid == "InvokeAdjudicationFoundationModelViaProfile" && toset(s.resources) == toset([
        "arn:aws:bedrock:us-east-1::foundation-model/amazon.nova-2-lite-v1:0",
        "arn:aws:bedrock:us-east-2::foundation-model/amazon.nova-2-lite-v1:0",
        "arn:aws:bedrock:us-west-2::foundation-model/amazon.nova-2-lite-v1:0",
      ])
    ])
    error_message = "EMR adjudication foundation-model grants must be the three Nova 2 Lite destination Regions."
  }

  assert {
    condition     = !strcontains(jsonencode(data.aws_iam_policy_document.ec2.statement), "anthropic")
    error_message = "No Haiku grant may remain in the EMR instance profile."
  }
}

# ---------------------------------------------------------------------------------------------
# DLQ (D-02 item 8, D-03 item 2).
# ---------------------------------------------------------------------------------------------

run "worker_task_gets_the_dlq_url_and_no_other_task_does" {
  command = plan

  assert {
    condition     = contains(keys(output.environment_variables_worker), "SCHOLARCHAIN_EMBEDDING_DLQ_URL") && contains(keys(output.environment_variables_worker), "SCHOLARCHAIN_EMBEDDING_QUEUE_URL")
    error_message = "The worker task must receive SCHOLARCHAIN_EMBEDDING_DLQ_URL next to the work queue URL (the value is the messaging module dlq_url, known after apply)."
  }

  assert {
    condition     = !contains(keys(output.environment_variables_api), "SCHOLARCHAIN_EMBEDDING_DLQ_URL") && !contains(keys(output.environment_variables_loader), "SCHOLARCHAIN_EMBEDDING_DLQ_URL")
    error_message = "Only the embedding-worker task receives the DLQ URL."
  }
}

run "worker_role_reads_dlq_attributes_and_nothing_else_on_it" {
  command = plan

  module {
    source = "../../modules/iam"
  }

  variables {
    name_prefix                 = "scholarchain-dev-bounded"
    environment                 = "dev"
    run_scope                   = "bounded"
    region                      = "us-east-1"
    kms_key_arn                 = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    curated_bucket_arn          = "arn:aws:s3:::scholarchain-dev-curated"
    artifact_bucket_arn         = "arn:aws:s3:::scholarchain-dev-artifacts"
    queue_arn                   = "arn:aws:sqs:us-east-1:123456789012:scholarchain-dev-embedding"
    dlq_arn                     = "arn:aws:sqs:us-east-1:123456789012:scholarchain-dev-embedding-dlq"
    neptune_cluster_resource_id = "cluster-ABCDEFGHIJKLMNOP"
    api_auth_secret_arn         = "arn:aws:secretsmanager:us-east-1:123456789012:secret:scholarchain/dev/api-auth-AbCdEf"
    ecr_repository_arn          = "arn:aws:ecr:us-east-1:123456789012:repository/scholarchain-dev-services"
    ecs_cluster_name            = "scholarchain-dev-bounded"
    log_group_arns              = { api = "arn:aws:logs:us-east-1:123456789012:log-group:/scholarchain/dev/api" }
    table_arns = {
      run-ledger        = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-run-ledger"
      entity-link-cache = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-entity-link-cache"
      artifact-registry = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-artifact-registry"
      query-session     = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-query-session"
      evidence-bundle   = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-evidence-bundle"
    }
    vector_index_arns = {
      a = "arn:aws:s3vectors:us-east-1:123456789012:bucket/scholarchain-dev-vectors/index/a"
    }
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
  }

  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.worker.statement :
      s.sid == "ReadDeadLetterQueueAttributes" && s.effect == "Allow" && toset(s.actions) == toset(["sqs:GetQueueAttributes"]) && toset(s.resources) == toset([var.dlq_arn])
    ])
    error_message = "The worker role must hold exactly sqs:GetQueueAttributes on the DLQ ARN."
  }

  # The DLQ ARN appears in that one statement only (no receive, send or delete on it).
  assert {
    condition = alltrue([
      for s in data.aws_iam_policy_document.worker.statement :
      !contains(s.resources, var.dlq_arn) || s.sid == "ReadDeadLetterQueueAttributes"
    ])
    error_message = "The DLQ ARN may appear only in the ReadDeadLetterQueueAttributes statement of the worker role."
  }

  # No other role of the module touches the DLQ.
  assert {
    condition = alltrue([
      for d in [
        data.aws_iam_policy_document.api.statement,
        data.aws_iam_policy_document.execution.statement,
        data.aws_iam_policy_document.ledger_writer.statement,
        data.aws_iam_policy_document.graph_loader.statement,
        data.aws_iam_policy_document.run_loader.statement,
        data.aws_iam_policy_document.vector_loader.statement,
      ] : alltrue([for s in d : !contains(s.resources, var.dlq_arn)])
    ])
    error_message = "Only the worker role may name the DLQ ARN."
  }
}

# ---------------------------------------------------------------------------------------------
# Smoke token secret container (D-03 item 3).
# ---------------------------------------------------------------------------------------------

run "dev_has_the_smoke_token_container_and_exports_only_its_arn" {
  command = plan

  assert {
    condition     = output.contract_outputs.smoke_token_secret_name == "scholarchain/dev/smoke-token"
    error_message = "The dev smoke token secret must be named scholarchain/dev/smoke-token."
  }

  assert {
    condition     = contains(keys(output.contract_outputs), "smoke_token_secret_arn") && !contains(keys(output.contract_outputs), "smoke_token_secret_value")
    error_message = "The dev stack must output the smoke token secret ARN (known after apply) and never a value."
  }
}

run "smoke_token_module_is_a_container_without_a_value_encrypted_with_the_environment_key" {
  command = plan

  module {
    source = "../../modules/smoke_token"
  }

  variables {
    environment = "dev"
    kms_key_arn = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
  }

  assert {
    condition     = aws_secretsmanager_secret.this.name == "scholarchain/dev/smoke-token" && aws_secretsmanager_secret.this.kms_key_id == var.kms_key_arn && aws_secretsmanager_secret.this.recovery_window_in_days == 0
    error_message = "The smoke token secret must be scholarchain/dev/smoke-token, encrypted with the environment key, deleted without a recovery window."
  }
}

run "smoke_token_exists_in_dev_only" {
  command = plan

  module {
    source = "../../modules/smoke_token"
  }

  variables {
    environment = "staging"
    kms_key_arn = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
  }

  expect_failures = [var.environment]
}

# No role may read the smoke token: the only GetSecretValue grant of the stack is the api role's, on
# the api auth secret ARN.
run "no_stack_role_can_read_the_smoke_token" {
  command = plan

  module {
    source = "../../modules/iam"
  }

  variables {
    name_prefix                 = "scholarchain-dev-bounded"
    environment                 = "dev"
    run_scope                   = "bounded"
    region                      = "us-east-1"
    kms_key_arn                 = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    curated_bucket_arn          = "arn:aws:s3:::scholarchain-dev-curated"
    artifact_bucket_arn         = "arn:aws:s3:::scholarchain-dev-artifacts"
    queue_arn                   = "arn:aws:sqs:us-east-1:123456789012:scholarchain-dev-embedding"
    dlq_arn                     = "arn:aws:sqs:us-east-1:123456789012:scholarchain-dev-embedding-dlq"
    neptune_cluster_resource_id = "cluster-ABCDEFGHIJKLMNOP"
    api_auth_secret_arn         = "arn:aws:secretsmanager:us-east-1:123456789012:secret:scholarchain/dev/api-auth-AbCdEf"
    ecr_repository_arn          = "arn:aws:ecr:us-east-1:123456789012:repository/scholarchain-dev-services"
    ecs_cluster_name            = "scholarchain-dev-bounded"
    log_group_arns              = { api = "arn:aws:logs:us-east-1:123456789012:log-group:/scholarchain/dev/api" }
    table_arns = {
      run-ledger        = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-run-ledger"
      entity-link-cache = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-entity-link-cache"
      artifact-registry = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-artifact-registry"
      query-session     = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-query-session"
      evidence-bundle   = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-evidence-bundle"
    }
    vector_index_arns = {
      a = "arn:aws:s3vectors:us-east-1:123456789012:bucket/scholarchain-dev-vectors/index/a"
    }
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
  }

  assert {
    condition = alltrue([
      for d in [
        data.aws_iam_policy_document.api.statement,
        data.aws_iam_policy_document.worker.statement,
        data.aws_iam_policy_document.execution.statement,
        data.aws_iam_policy_document.ledger_writer.statement,
        data.aws_iam_policy_document.graph_loader.statement,
        data.aws_iam_policy_document.run_loader.statement,
        data.aws_iam_policy_document.vector_loader.statement,
        ] : alltrue([
          for s in d :
          !anytrue([for a in s.actions : startswith(a, "secretsmanager:")]) || (s.sid == "ReadApiAuthSecret" && toset(s.actions) == toset(["secretsmanager:GetSecretValue"]) && toset(s.resources) == toset([var.api_auth_secret_arn]))
      ])
    ])
    error_message = "The only secretsmanager grant of any stack role is GetSecretValue on the api auth secret ARN, by the api role."
  }
}
