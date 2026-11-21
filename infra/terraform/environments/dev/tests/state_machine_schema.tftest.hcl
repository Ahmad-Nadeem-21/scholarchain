# Phase 15 infra-a12 (S1 incident, 2026-11-18): CreateStateMachine refused the definition with
# "SCHEMA_VALIDATION_FAILED: Field 'TimeoutSeconds' is not supported" because TimeoutSeconds had been put on a Map state.
# Terraform and the mock provider cannot know the Amazon States Language, so this test does: it renders the state machine
# definition of modules/pipeline and walks EVERY state (top level, Map ItemProcessor/Iterator states, Parallel branch
# states) against the fields ASL allows for its Type. TimeoutSeconds, TimeoutSecondsPath and HeartbeatSeconds are
# allowed on Task states only. Mock providers only: no credentials, no AWS call. The real check before an apply is
# `aws stepfunctions validate-state-machine-definition` (scripts/plan.sh).

mock_provider "aws" {
  mock_data "aws_partition" {
    defaults = {
      partition = "aws"
    }
  }

  mock_data "aws_iam_policy_document" {
    defaults = {
      json = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"sts:AssumeRole\",\"Principal\":{\"Service\":\"states.amazonaws.com\"}}]}"
    }
  }
}

variables {
  permissions_boundary_arn      = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
  image_tag                     = "abcdef1"
  snapshot_label                = "2026-09-01"
  deploy_trusted_principal_arns = ["arn:aws:iam::123456789012:role/deployer"]
}

run "every_state_of_the_pipeline_definition_uses_only_fields_asl_allows_for_its_type" {
  command = plan

  module {
    source = "../../modules/pipeline"
  }

  variables {
    name_prefix              = "scholarchain-dev-bounded"
    environment              = "dev"
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
    region                   = "us-east-1"
    required_tags = {
      Project     = "scholarchain"
      Environment = "dev"
    }
    emr = {
      instance_type        = "m5.xlarge"
      max_total_instances  = 5
      idle_timeout_seconds = 1800
      service_role_arn     = "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-emr-service"
      service_role_name    = "scholarchain-dev-bounded-emr-service"
      bootstrap_script_uri = "s3://scholarchain-dev-artifacts/emr-code/bootstrap.sh"
      log_uri              = "s3://scholarchain-dev-artifacts/logs/"
    }
    emr_hadoop = {
      release_label               = "emr-7.14.0"
      core_instance_count         = 2
      ec2_role_arn                = "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-emr-ec2"
      instance_profile_name       = "scholarchain-dev-bounded-emr-ec2"
      security_configuration_name = "scholarchain-dev-bounded-emr-security"
      java_home                   = ""
    }
    emr_spark = {
      release_label               = "emr-spark-8.0.0"
      core_instance_count         = 2
      ec2_role_arn                = "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-emr-ec2-spark"
      instance_profile_name       = "scholarchain-dev-bounded-emr-ec2-spark"
      security_configuration_name = "scholarchain-dev-bounded-emr-security-s"
    }
    curated_bucket_arn              = "arn:aws:s3:::scholarchain-dev-curated"
    kms_key_arn                     = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    emr_subnet_id                   = "subnet-0123456789abcdef0"
    emr_master_security_group_id    = "sg-0123456789abcdef0"
    emr_core_security_group_id      = "sg-0123456789abcdef1"
    emr_service_security_group_id   = "sg-0123456789abcdef2"
    subnet_ids                      = ["subnet-0123456789abcdef0"]
    loader_security_group_id        = "sg-0123456789abcdef3"
    ecs_cluster_arn                 = "arn:aws:ecs:us-east-1:123456789012:cluster/scholarchain-dev-bounded"
    ecs_cluster_name                = "scholarchain-dev-bounded"
    execution_role_arn              = "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-exec"
    loader_role_arns                = { graph = "arn:aws:iam::123456789012:role/g", run = "arn:aws:iam::123456789012:role/r", vector = "arn:aws:iam::123456789012:role/v" }
    loader_task_definition_arns     = { graph = "arn:aws:ecs:us-east-1:123456789012:task-definition/g:1", run = "arn:aws:ecs:us-east-1:123456789012:task-definition/r:1", vector = "arn:aws:ecs:us-east-1:123456789012:task-definition/v:1" }
    loader_task_definition_families = { graph = "g", run = "r", vector = "v" }
    loader_container_names          = { graph = "g", run = "r", vector = "v" }
    log_group_arn                   = "arn:aws:logs:us-east-1:123456789012:log-group:/aws/vendedlogs/states/scholarchain-dev-bounded"
  }

  assert {
    condition = alltrue([for k, s in jsondecode(aws_sfn_state_machine.this[0].definition).States : contains(keys({
      Task     = ["Type", "Comment", "Resource", "Parameters", "Arguments", "ResultSelector", "ResultPath", "InputPath", "OutputPath", "Retry", "Catch", "TimeoutSeconds", "TimeoutSecondsPath", "HeartbeatSeconds", "HeartbeatSecondsPath", "Next", "End", "Assign", "Output", "QueryLanguage"]
      Map      = ["Type", "Comment", "ItemProcessor", "Iterator", "ItemsPath", "Items", "ItemSelector", "MaxConcurrency", "MaxConcurrencyPath", "Parameters", "ResultSelector", "ResultPath", "InputPath", "OutputPath", "Retry", "Catch", "Next", "End", "Assign", "Output", "QueryLanguage"]
      Parallel = ["Type", "Comment", "Branches", "Parameters", "Arguments", "ResultSelector", "ResultPath", "InputPath", "OutputPath", "Retry", "Catch", "Next", "End", "Assign", "Output", "QueryLanguage"]
      Choice   = ["Type", "Comment", "Choices", "Default", "InputPath", "OutputPath", "Assign", "Output", "QueryLanguage"]
      Pass     = ["Type", "Comment", "Parameters", "Result", "ResultPath", "InputPath", "OutputPath", "Next", "End", "Assign", "Output", "QueryLanguage"]
      Wait     = ["Type", "Comment", "Seconds", "SecondsPath", "Timestamp", "TimestampPath", "InputPath", "OutputPath", "Next", "End", "Assign", "Output", "QueryLanguage"]
      Succeed  = ["Type", "Comment", "InputPath", "OutputPath", "Assign", "Output", "QueryLanguage"]
      Fail     = ["Type", "Comment", "Error", "ErrorPath", "Cause", "CausePath", "Assign", "Output", "QueryLanguage"]
    }), s.Type)]) && length(setsubtract(keys(jsondecode(aws_sfn_state_machine.this[0].definition)), ["Comment", "StartAt", "States", "TimeoutSeconds"])) == 0
    error_message = "Every top-level state has a known ASL Type, and the definition holds only Comment, StartAt, States and TimeoutSeconds at its top level."
  }

  assert {
    condition = alltrue([for k, s in jsondecode(aws_sfn_state_machine.this[0].definition).States : alltrue([for f in keys(s) : contains({
      Task     = ["Type", "Comment", "Resource", "Parameters", "Arguments", "ResultSelector", "ResultPath", "InputPath", "OutputPath", "Retry", "Catch", "TimeoutSeconds", "TimeoutSecondsPath", "HeartbeatSeconds", "HeartbeatSecondsPath", "Next", "End", "Assign", "Output", "QueryLanguage"]
      Map      = ["Type", "Comment", "ItemProcessor", "Iterator", "ItemsPath", "Items", "ItemSelector", "MaxConcurrency", "MaxConcurrencyPath", "Parameters", "ResultSelector", "ResultPath", "InputPath", "OutputPath", "Retry", "Catch", "Next", "End", "Assign", "Output", "QueryLanguage"]
      Parallel = ["Type", "Comment", "Branches", "Parameters", "Arguments", "ResultSelector", "ResultPath", "InputPath", "OutputPath", "Retry", "Catch", "Next", "End", "Assign", "Output", "QueryLanguage"]
      Choice   = ["Type", "Comment", "Choices", "Default", "InputPath", "OutputPath", "Assign", "Output", "QueryLanguage"]
      Pass     = ["Type", "Comment", "Parameters", "Result", "ResultPath", "InputPath", "OutputPath", "Next", "End", "Assign", "Output", "QueryLanguage"]
      Wait     = ["Type", "Comment", "Seconds", "SecondsPath", "Timestamp", "TimestampPath", "InputPath", "OutputPath", "Next", "End", "Assign", "Output", "QueryLanguage"]
      Succeed  = ["Type", "Comment", "InputPath", "OutputPath", "Assign", "Output", "QueryLanguage"]
      Fail     = ["Type", "Comment", "Error", "ErrorPath", "Cause", "CausePath", "Assign", "Output", "QueryLanguage"]
    }[s.Type], f)])])
    error_message = "Tier 0 (top-level states): every field is allowed for the state Type (no TimeoutSeconds, TimeoutSecondsPath or HeartbeatSeconds on Map, Parallel, Choice, Pass, Wait, Succeed or Fail)."
  }

  assert {
    condition = alltrue([for k, s in merge(flatten([[for k, s in jsondecode(aws_sfn_state_machine.this[0].definition).States : { for n, t in try(s.ItemProcessor.States, try(s.Iterator.States, {})) : "${k}/${n}" => t }], [for k, s in jsondecode(aws_sfn_state_machine.this[0].definition).States : merge([for i, b in try(s.Branches, []) : { for n, t in b.States : "${k}/${i}/${n}" => t }]...)]])...) : alltrue([for f in keys(s) : contains({
      Task     = ["Type", "Comment", "Resource", "Parameters", "Arguments", "ResultSelector", "ResultPath", "InputPath", "OutputPath", "Retry", "Catch", "TimeoutSeconds", "TimeoutSecondsPath", "HeartbeatSeconds", "HeartbeatSecondsPath", "Next", "End", "Assign", "Output", "QueryLanguage"]
      Map      = ["Type", "Comment", "ItemProcessor", "Iterator", "ItemsPath", "Items", "ItemSelector", "MaxConcurrency", "MaxConcurrencyPath", "Parameters", "ResultSelector", "ResultPath", "InputPath", "OutputPath", "Retry", "Catch", "Next", "End", "Assign", "Output", "QueryLanguage"]
      Parallel = ["Type", "Comment", "Branches", "Parameters", "Arguments", "ResultSelector", "ResultPath", "InputPath", "OutputPath", "Retry", "Catch", "Next", "End", "Assign", "Output", "QueryLanguage"]
      Choice   = ["Type", "Comment", "Choices", "Default", "InputPath", "OutputPath", "Assign", "Output", "QueryLanguage"]
      Pass     = ["Type", "Comment", "Parameters", "Result", "ResultPath", "InputPath", "OutputPath", "Next", "End", "Assign", "Output", "QueryLanguage"]
      Wait     = ["Type", "Comment", "Seconds", "SecondsPath", "Timestamp", "TimestampPath", "InputPath", "OutputPath", "Next", "End", "Assign", "Output", "QueryLanguage"]
      Succeed  = ["Type", "Comment", "InputPath", "OutputPath", "Assign", "Output", "QueryLanguage"]
      Fail     = ["Type", "Comment", "Error", "ErrorPath", "Cause", "CausePath", "Assign", "Output", "QueryLanguage"]
    }[s.Type], f)])])
    error_message = "Tier 1 (Map ItemProcessor or Iterator states and Parallel branch states): every field is allowed for the state Type."
  }

  assert {
    condition = alltrue([for k, s in merge(flatten([[for k, s in merge(flatten([[for k, s in jsondecode(aws_sfn_state_machine.this[0].definition).States : { for n, t in try(s.ItemProcessor.States, try(s.Iterator.States, {})) : "${k}/${n}" => t }], [for k, s in jsondecode(aws_sfn_state_machine.this[0].definition).States : merge([for i, b in try(s.Branches, []) : { for n, t in b.States : "${k}/${i}/${n}" => t }]...)]])...) : { for n, t in try(s.ItemProcessor.States, try(s.Iterator.States, {})) : "${k}/${n}" => t }], [for k, s in merge(flatten([[for k, s in jsondecode(aws_sfn_state_machine.this[0].definition).States : { for n, t in try(s.ItemProcessor.States, try(s.Iterator.States, {})) : "${k}/${n}" => t }], [for k, s in jsondecode(aws_sfn_state_machine.this[0].definition).States : merge([for i, b in try(s.Branches, []) : { for n, t in b.States : "${k}/${i}/${n}" => t }]...)]])...) : merge([for i, b in try(s.Branches, []) : { for n, t in b.States : "${k}/${i}/${n}" => t }]...)]])...) : alltrue([for f in keys(s) : contains({
      Task     = ["Type", "Comment", "Resource", "Parameters", "Arguments", "ResultSelector", "ResultPath", "InputPath", "OutputPath", "Retry", "Catch", "TimeoutSeconds", "TimeoutSecondsPath", "HeartbeatSeconds", "HeartbeatSecondsPath", "Next", "End", "Assign", "Output", "QueryLanguage"]
      Map      = ["Type", "Comment", "ItemProcessor", "Iterator", "ItemsPath", "Items", "ItemSelector", "MaxConcurrency", "MaxConcurrencyPath", "Parameters", "ResultSelector", "ResultPath", "InputPath", "OutputPath", "Retry", "Catch", "Next", "End", "Assign", "Output", "QueryLanguage"]
      Parallel = ["Type", "Comment", "Branches", "Parameters", "Arguments", "ResultSelector", "ResultPath", "InputPath", "OutputPath", "Retry", "Catch", "Next", "End", "Assign", "Output", "QueryLanguage"]
      Choice   = ["Type", "Comment", "Choices", "Default", "InputPath", "OutputPath", "Assign", "Output", "QueryLanguage"]
      Pass     = ["Type", "Comment", "Parameters", "Result", "ResultPath", "InputPath", "OutputPath", "Next", "End", "Assign", "Output", "QueryLanguage"]
      Wait     = ["Type", "Comment", "Seconds", "SecondsPath", "Timestamp", "TimestampPath", "InputPath", "OutputPath", "Next", "End", "Assign", "Output", "QueryLanguage"]
      Succeed  = ["Type", "Comment", "InputPath", "OutputPath", "Assign", "Output", "QueryLanguage"]
      Fail     = ["Type", "Comment", "Error", "ErrorPath", "Cause", "CausePath", "Assign", "Output", "QueryLanguage"]
    }[s.Type], f)])])
    error_message = "Tier 2: every field is allowed for the state Type."
  }

  assert {
    condition     = length(merge(flatten([[for k, s in merge(flatten([[for k, s in merge(flatten([[for k, s in jsondecode(aws_sfn_state_machine.this[0].definition).States : { for n, t in try(s.ItemProcessor.States, try(s.Iterator.States, {})) : "${k}/${n}" => t }], [for k, s in jsondecode(aws_sfn_state_machine.this[0].definition).States : merge([for i, b in try(s.Branches, []) : { for n, t in b.States : "${k}/${i}/${n}" => t }]...)]])...) : { for n, t in try(s.ItemProcessor.States, try(s.Iterator.States, {})) : "${k}/${n}" => t }], [for k, s in merge(flatten([[for k, s in jsondecode(aws_sfn_state_machine.this[0].definition).States : { for n, t in try(s.ItemProcessor.States, try(s.Iterator.States, {})) : "${k}/${n}" => t }], [for k, s in jsondecode(aws_sfn_state_machine.this[0].definition).States : merge([for i, b in try(s.Branches, []) : { for n, t in b.States : "${k}/${i}/${n}" => t }]...)]])...) : merge([for i, b in try(s.Branches, []) : { for n, t in b.States : "${k}/${i}/${n}" => t }]...)]])...) : { for n, t in try(s.ItemProcessor.States, try(s.Iterator.States, {})) : "${k}/${n}" => t }], [for k, s in merge(flatten([[for k, s in merge(flatten([[for k, s in jsondecode(aws_sfn_state_machine.this[0].definition).States : { for n, t in try(s.ItemProcessor.States, try(s.Iterator.States, {})) : "${k}/${n}" => t }], [for k, s in jsondecode(aws_sfn_state_machine.this[0].definition).States : merge([for i, b in try(s.Branches, []) : { for n, t in b.States : "${k}/${i}/${n}" => t }]...)]])...) : { for n, t in try(s.ItemProcessor.States, try(s.Iterator.States, {})) : "${k}/${n}" => t }], [for k, s in merge(flatten([[for k, s in jsondecode(aws_sfn_state_machine.this[0].definition).States : { for n, t in try(s.ItemProcessor.States, try(s.Iterator.States, {})) : "${k}/${n}" => t }], [for k, s in jsondecode(aws_sfn_state_machine.this[0].definition).States : merge([for i, b in try(s.Branches, []) : { for n, t in b.States : "${k}/${i}/${n}" => t }]...)]])...) : merge([for i, b in try(s.Branches, []) : { for n, t in b.States : "${k}/${i}/${n}" => t }]...)]])...) : merge([for i, b in try(s.Branches, []) : { for n, t in b.States : "${k}/${i}/${n}" => t }]...)]])...)) == 0
    error_message = "The definition nests no deeper than three tiers (a deeper state would not be looked at by this test)."
  }

  # The bound that replaced the Map TimeoutSeconds: the top-level execution timeout is the worst case of the single "all"
  # execution, 2 x 1800 + 2 x 9000 + 2 x 900 + 3 x 3600 = 34200 s, capped at the session wall clock: min(34200, 21600) = 21600 s with the defaults; every Task state keeps its own bound.
  assert {
    condition = (
      jsondecode(aws_sfn_state_machine.this[0].definition).TimeoutSeconds == 21600 &&
      !contains(keys(jsondecode(aws_sfn_state_machine.this[0].definition).States.RunHadoopSizes), "TimeoutSeconds") &&
      !contains(keys(jsondecode(aws_sfn_state_machine.this[0].definition).States.RunSparkSizes), "TimeoutSeconds") &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunHadoopSizes.ItemProcessor.States.HadoopStep.TimeoutSeconds == 7200 &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunHadoopSizes.ItemProcessor.States.ErStep.TimeoutSeconds == 7200 &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunSparkSizes.ItemProcessor.States.SparkStep.TimeoutSeconds == 7200
    )
    error_message = "The Map states carry no TimeoutSeconds; the whole execution is bounded by the top-level TimeoutSeconds (21600 s by default) and each EMR step by step_timeout_seconds."
  }

  assert {
    condition = alltrue([
      for k, s in merge(jsondecode(aws_sfn_state_machine.this[0].definition).States, merge(flatten([[for k, s in jsondecode(aws_sfn_state_machine.this[0].definition).States : { for n, t in try(s.ItemProcessor.States, try(s.Iterator.States, {})) : "${k}/${n}" => t }], [for k, s in jsondecode(aws_sfn_state_machine.this[0].definition).States : merge([for i, b in try(s.Branches, []) : { for n, t in b.States : "${k}/${i}/${n}" => t }]...)]])...)) : s.Type != "Task" || contains(keys(s), "TimeoutSeconds")
    ])
    error_message = "Every Task state of the definition has its own TimeoutSeconds (the cluster, step, terminate and loader bounds)."
  }

  # INLINE Map hygiene (review 08): ItemProcessor holds ProcessorConfig, StartAt and States only; ProcessorConfig holds
  # Mode only and Mode is INLINE. The distributed-only Map fields (ItemReader, ItemBatcher, ResultWriter,
  # ToleratedFailure*, Label) are refused by the allowed-field walk above and again here by name.
  assert {
    condition = alltrue([
      for k, s in jsondecode(aws_sfn_state_machine.this[0].definition).States : s.Type != "Map" || (
        length(setsubtract(keys(s.ItemProcessor), ["ProcessorConfig", "StartAt", "States"])) == 0 &&
        length(setsubtract(keys(s.ItemProcessor.ProcessorConfig), ["Mode"])) == 0 &&
        s.ItemProcessor.ProcessorConfig.Mode == "INLINE"
      )
    ])
    error_message = "Every Map has ItemProcessor with only ProcessorConfig, StartAt and States, ProcessorConfig with only Mode, and Mode INLINE (distributed-only fields are not allowed on an inline Map)."
  }

  assert {
    condition = alltrue([
      for k, s in jsondecode(aws_sfn_state_machine.this[0].definition).States : s.Type != "Map" || length(setintersection(keys(s), ["ItemReader", "ItemBatcher", "ResultWriter", "ToleratedFailureCount", "ToleratedFailureCountPath", "ToleratedFailurePercentage", "ToleratedFailurePercentagePath", "Label", "TimeoutSeconds", "TimeoutSecondsPath", "HeartbeatSeconds"])) == 0
    ])
    error_message = "No distributed-only field, and no timeout or heartbeat field, on a Map state."
  }

  # The size guard: more than max_sizes (5) sizes are refused before any cluster is created.
  assert {
    condition = (
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CheckSizeCount.Choices[1].NumericGreaterThan == 5 && jsondecode(aws_sfn_state_machine.this[0].definition).States.CheckSizeCount.Choices[0].NumericLessThan == 1 && jsondecode(aws_sfn_state_machine.this[0].definition).States.CheckSizeCount.Choices[0].Next == "FailBadSizes" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CheckSizeCount.Default == "CreateClusterH" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RoutePhase.Choices[1].Next == "SizesPresent" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RoutePhase.Choices[2].Next == "SizesPresent"
    )
    error_message = "RoutePhase for emr and all goes through SizesPresent and CheckSizeCount (at most 5 sizes) before CreateClusterH."
  }
}

# The render-only instance (what scripts/plan.sh validates when the real definition is unknown until apply): it creates
# nothing and its definition is the same code with the same fields.
run "the_render_only_instance_creates_nothing_and_has_the_same_states" {
  command = plan

  module {
    source = "../../modules/pipeline"
  }

  variables {
    render_only              = true
    name_prefix              = "scholarchain-dev-bounded"
    environment              = "dev"
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
    region                   = "us-east-1"
    required_tags            = { Project = "scholarchain" }
    emr = {
      instance_type        = "m5.xlarge"
      max_total_instances  = 5
      idle_timeout_seconds = 1800
      service_role_arn     = "arn:aws:iam::000000000000:role/p"
      service_role_name    = "p"
      bootstrap_script_uri = "s3://p/b.sh"
      log_uri              = "s3://p/l/"
    }
    emr_hadoop = {
      release_label               = "emr-7.14.0"
      core_instance_count         = 2
      ec2_role_arn                = "arn:aws:iam::000000000000:role/p"
      instance_profile_name       = "p"
      security_configuration_name = "p"
      java_home                   = ""
    }
    emr_spark = {
      release_label               = "emr-spark-8.0.0"
      core_instance_count         = 2
      ec2_role_arn                = "arn:aws:iam::000000000000:role/p"
      instance_profile_name       = "p"
      security_configuration_name = "p"
    }
    curated_bucket_arn              = "arn:aws:s3:::p"
    kms_key_arn                     = "arn:aws:kms:us-east-1:000000000000:key/00000000-0000-0000-0000-000000000000"
    emr_subnet_id                   = "subnet-0"
    emr_master_security_group_id    = "sg-0"
    emr_core_security_group_id      = "sg-1"
    emr_service_security_group_id   = "sg-2"
    subnet_ids                      = ["subnet-0"]
    loader_security_group_id        = "sg-3"
    ecs_cluster_arn                 = "arn:aws:ecs:us-east-1:000000000000:cluster/p"
    ecs_cluster_name                = "p"
    execution_role_arn              = "arn:aws:iam::000000000000:role/p"
    loader_role_arns                = { graph = "arn:aws:iam::000000000000:role/g", run = "arn:aws:iam::000000000000:role/r", vector = "arn:aws:iam::000000000000:role/v" }
    loader_task_definition_arns     = { graph = "arn:aws:ecs:us-east-1:000000000000:task-definition/g:1", run = "arn:aws:ecs:us-east-1:000000000000:task-definition/r:1", vector = "arn:aws:ecs:us-east-1:000000000000:task-definition/v:1" }
    loader_task_definition_families = { graph = "g", run = "r", vector = "v" }
    loader_container_names          = { graph = "g", run = "r", vector = "v" }
    log_group_arn                   = "arn:aws:logs:us-east-1:000000000000:log-group:/p"
  }

  assert {
    condition     = length(aws_sfn_state_machine.this) == 0 && length(aws_iam_role.this) == 0 && length(aws_iam_role_policy.this) == 0 && output.state_machine_arn == null
    error_message = "The render-only instance creates no state machine, no role and no policy."
  }

  assert {
    condition     = jsondecode(output.definition_json).StartAt == "RoutePhase" && contains(keys(jsondecode(output.definition_json).States), "CheckSizeCount") && jsondecode(output.definition_json).TimeoutSeconds == 21600
    error_message = "The render-only definition is the real definition code (same states and the same top-level bound)."
  }
}

run "a_larger_sizes_allowance_moves_the_execution_bound" {
  command = plan

  module {
    source = "../../modules/pipeline"
  }

  variables {
    name_prefix              = "scholarchain-dev-bounded"
    environment              = "dev"
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
    region                   = "us-east-1"
    required_tags = {
      Project     = "scholarchain"
      Environment = "dev"
    }
    emr = {
      instance_type        = "m5.xlarge"
      max_total_instances  = 5
      idle_timeout_seconds = 1800
      service_role_arn     = "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-emr-service"
      service_role_name    = "scholarchain-dev-bounded-emr-service"
      bootstrap_script_uri = "s3://scholarchain-dev-artifacts/emr-code/bootstrap.sh"
      log_uri              = "s3://scholarchain-dev-artifacts/logs/"
    }
    emr_hadoop = {
      release_label               = "emr-7.14.0"
      core_instance_count         = 2
      ec2_role_arn                = "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-emr-ec2"
      instance_profile_name       = "scholarchain-dev-bounded-emr-ec2"
      security_configuration_name = "scholarchain-dev-bounded-emr-security"
      java_home                   = ""
    }
    emr_spark = {
      release_label               = "emr-spark-8.0.0"
      core_instance_count         = 2
      ec2_role_arn                = "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-emr-ec2-spark"
      instance_profile_name       = "scholarchain-dev-bounded-emr-ec2-spark"
      security_configuration_name = "scholarchain-dev-bounded-emr-security-s"
    }
    curated_bucket_arn              = "arn:aws:s3:::scholarchain-dev-curated"
    kms_key_arn                     = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    emr_subnet_id                   = "subnet-0123456789abcdef0"
    emr_master_security_group_id    = "sg-0123456789abcdef0"
    emr_core_security_group_id      = "sg-0123456789abcdef1"
    emr_service_security_group_id   = "sg-0123456789abcdef2"
    subnet_ids                      = ["subnet-0123456789abcdef0"]
    loader_security_group_id        = "sg-0123456789abcdef3"
    ecs_cluster_arn                 = "arn:aws:ecs:us-east-1:123456789012:cluster/scholarchain-dev-bounded"
    ecs_cluster_name                = "scholarchain-dev-bounded"
    execution_role_arn              = "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-exec"
    loader_role_arns                = { graph = "arn:aws:iam::123456789012:role/g", run = "arn:aws:iam::123456789012:role/r", vector = "arn:aws:iam::123456789012:role/v" }
    loader_task_definition_arns     = { graph = "arn:aws:ecs:us-east-1:123456789012:task-definition/g:1", run = "arn:aws:ecs:us-east-1:123456789012:task-definition/r:1", vector = "arn:aws:ecs:us-east-1:123456789012:task-definition/v:1" }
    loader_task_definition_families = { graph = "g", run = "r", vector = "v" }
    loader_container_names          = { graph = "g", run = "r", vector = "v" }
    log_group_arn                   = "arn:aws:logs:us-east-1:123456789012:log-group:/aws/vendedlogs/states/scholarchain-dev-bounded"
    sizes_timeout_seconds           = 3600
  }

  assert {
    condition     = jsondecode(aws_sfn_state_machine.this[0].definition).TimeoutSeconds == min(2 * 1800 + 2 * 3600 + 2 * 900 + 3 * 3600, 21600)
    error_message = "The top-level TimeoutSeconds follows sizes_timeout_seconds (2 x cluster start + 2 x sizes + 2 x terminate + 3 x loader)."
  }
}
