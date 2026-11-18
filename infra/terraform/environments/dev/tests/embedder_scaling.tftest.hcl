# Phase 15 D-03 change set 2 (infra-b1). Mock providers only: no credentials, no AWS call.
# Label (M5): FIXTURE (static plan values), not a measurement.
#
#   ecs        the embedder service: services image with the entry-point override, small Fargate task,
#              min 0 / max 4, STEP scaling (scale out on visible >= 1 -> +1 and >= 100 -> +2, scale in
#              to 0 after 5 idle minutes of visible + in-flight), alarm names under scholarchain-dev-
#   iam        the embedder task role: least privilege, no Delete*, no queue Send, no wildcard on a store
#   dashboard  the Phase 15 widgets (EMR SEARCH rows, SQS work queue and DLQ, ECS task counts)
#   monitoring the api p95 latency alarm over a bounded threshold variable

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

# ---- modules/ecs ----------------------------------------------------------------------------

run "embedder_service_task_and_entry_point" {
  command = plan

  module {
    source = "../../modules/ecs"
  }

  variables {
    cluster_name                        = "scholarchain-dev-bounded"
    region                              = "us-east-1"
    vpc_id                              = "vpc-0123456789abcdef0"
    app_subnet_ids                      = ["subnet-0123456789abcdef0", "subnet-0123456789abcdef1"]
    api_security_group_id               = "sg-0123456789abcdef0"
    worker_security_group_id            = "sg-0123456789abcdef1"
    embedder_security_group_id          = "sg-0123456789abcdef1"
    repository_url                      = "123456789012.dkr.ecr.us-east-1.amazonaws.com/scholarchain-dev-services"
    image_tag                           = "abcdef1"
    execution_role_arn                  = "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-ecs-execution"
    api_task_role_arn                   = "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-api-task"
    worker_task_role_arn                = "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-embedding-worker-task"
    embedder_task_role_arn              = "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-embedder-task"
    log_group_names                     = { api = "/scholarchain/dev/api", embedding-worker = "/scholarchain/dev/worker", embedder = "/scholarchain/dev/embedder", loader = "/scholarchain/dev/loader" }
    queue_name                          = "scholarchain-dev-bounded-embedding-work"
    api_environment                     = {}
    worker_environment                  = {}
    embedder_environment                = { SCHOLARCHAIN_EMBEDDING_QUEUE_URL = "https://sqs.us-east-1.amazonaws.com/123456789012/q", SCHOLARCHAIN_EMBEDDING_MODEL_ID = "amazon.titan-embed-text-v2:0" }
    embedder_visibility_timeout_seconds = 300
    embedder_max_receive_count          = 3
    loader_task_role_arns               = {}
    loader_environment                  = {}
  }

  assert {
    condition     = aws_ecs_service.embedder.name == "scholarchain-dev-bounded-embedder" && aws_ecs_service.embedder.desired_count == 0 && aws_ecs_service.embedder.launch_type == "FARGATE"
    error_message = "The embedder is a Fargate service named <cluster>-embedder that starts at desired count 0."
  }

  assert {
    condition     = !aws_ecs_service.embedder.network_configuration[0].assign_public_ip && toset(aws_ecs_service.embedder.network_configuration[0].security_groups) == toset(["sg-0123456789abcdef1"])
    error_message = "The embedder runs in the private subnets with no public IP, in the security group given."
  }

  # Small task: 0.25 vCPU, 1 GiB (assumption stated in modules/ecs/variables.tf).
  assert {
    condition     = aws_ecs_task_definition.embedder.cpu == "256" && aws_ecs_task_definition.embedder.memory == "1024" && aws_ecs_task_definition.embedder.task_role_arn == "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-embedder-task"
    error_message = "The embedder task is 256 CPU units, 1024 MiB, with its own task role."
  }

  # Services image, entry point override like the loaders, readonly root, awslogs to its own group.
  assert {
    condition = (
      jsondecode(aws_ecs_task_definition.embedder.container_definitions)[0].name == "embedder" &&
      jsondecode(aws_ecs_task_definition.embedder.container_definitions)[0].image == "123456789012.dkr.ecr.us-east-1.amazonaws.com/scholarchain-dev-services:abcdef1" &&
      jsondecode(aws_ecs_task_definition.embedder.container_definitions)[0].readonlyRootFilesystem == true &&
      jsondecode(aws_ecs_task_definition.embedder.container_definitions)[0].logConfiguration.options["awslogs-group"] == "/scholarchain/dev/embedder"
    )
    error_message = "The embedder container uses the immutable-SHA services image, a read-only root filesystem and the embedder log group."
  }

  assert {
    condition = (
      output.embedder_entry_point[0] == "java" && contains(output.embedder_entry_point, "-cp") &&
      output.embedder_entry_point[index(output.embedder_entry_point, "-cp") + 1] == "/app/app.jar" &&
      !contains(output.embedder_entry_point, "-jar") && contains(output.embedder_entry_point, "-XX:MaxRAMPercentage=75.0") &&
      output.embedder_entry_point[length(output.embedder_entry_point) - 1] == "scholarchain.storage.cli.EmbedderMain" &&
      jsondecode(aws_ecs_task_definition.embedder.container_definitions)[0].entryPoint == output.embedder_entry_point
    )
    error_message = "The embedder entry point is java, the image JVM flags, -cp /app/app.jar and the (provisional) main class, and is the container entryPoint."
  }

  assert {
    condition     = contains([for e in jsondecode(aws_ecs_task_definition.embedder.container_definitions)[0].environment : e.name], "SCHOLARCHAIN_EMBEDDING_MODEL_ID")
    error_message = "The embedder environment is the map given (model ID from configuration, never hardcoded in the module)."
  }

  # Queue contract flags (values from variables, which the stack takes from the messaging module),
  # stage timeout above the long poll, stopTimeout 60.
  assert {
    condition = (
      jsondecode(aws_ecs_task_definition.embedder.container_definitions)[0].command == ["--visibility-timeout-seconds", "300", "--max-receive-count", "3", "--concurrency", "2", "--receive-batch", "5", "--wait-seconds", "10", "--max-requests-per-minute", "13"] &&
      jsondecode(aws_ecs_task_definition.embedder.container_definitions)[0].stopTimeout == 60 &&
      one([for e in jsondecode(aws_ecs_task_definition.embedder.container_definitions)[0].environment : e.value if e.name == "SCHOLARCHAIN_RUNTIME_STAGE_TIMEOUT_MS"]) == "30000" &&
      tonumber(one([for e in jsondecode(aws_ecs_task_definition.embedder.container_definitions)[0].environment : e.value if e.name == "SCHOLARCHAIN_RUNTIME_STAGE_TIMEOUT_MS"])) > 10 * 1000 + 1000
    )
    error_message = "The embedder command carries the queue contract, concurrency 2, receive batch 5, wait 10 and the request budget 13 per minute (Phase 15 D-07 item 14); stopTimeout 60; stage timeout above wait x 1000 + 1000."
  }

  # The one-off enqueue task: vector loader role, loader entry-point pattern, no service.
  assert {
    condition = (
      length(aws_ecs_task_definition.enqueue) == 0 &&
      output.enqueue_task_definition_family == null
    )
    error_message = "With no vector loader role given there is no enqueue task definition."
  }

  # Scaling bounds: min 0, max 4; the target is the embedder service.
  assert {
    condition     = aws_appautoscaling_target.embedder.min_capacity == 0 && aws_appautoscaling_target.embedder.max_capacity == 4 && aws_appautoscaling_target.embedder.resource_id == "service/scholarchain-dev-bounded/scholarchain-dev-bounded-embedder"
    error_message = "The embedder scalable target is min 0, max 4."
  }

  # Scale-out: StepScaling, +1 for [1,100) and +2 for [100,inf) (bounds relative to the threshold 1).
  assert {
    condition = (
      aws_appautoscaling_policy.embedder_scale_out.policy_type == "StepScaling" &&
      aws_appautoscaling_policy.embedder_scale_out.step_scaling_policy_configuration[0].adjustment_type == "ChangeInCapacity" &&
      aws_appautoscaling_policy.embedder_scale_out.step_scaling_policy_configuration[0].cooldown == 90 &&
      length(aws_appautoscaling_policy.embedder_scale_out.step_scaling_policy_configuration[0].step_adjustment) == 2 &&
      anytrue([for s in aws_appautoscaling_policy.embedder_scale_out.step_scaling_policy_configuration[0].step_adjustment : s.scaling_adjustment == 1 && s.metric_interval_lower_bound == "0" && s.metric_interval_upper_bound == "99"]) &&
      anytrue([for s in aws_appautoscaling_policy.embedder_scale_out.step_scaling_policy_configuration[0].step_adjustment : s.scaling_adjustment == 2 && s.metric_interval_lower_bound == "99" && s.metric_interval_upper_bound == null])
    )
    error_message = "Scale-out: StepScaling, +1 task for 1 to 99 visible (threshold 1), +2 tasks from 100 visible, cooldown 90 s (within 60 to 120)."
  }

  assert {
    condition = (
      aws_cloudwatch_metric_alarm.embedder_scale_out.alarm_name == "scholarchain-dev-bounded-embedder-backlog-scale-out" &&
      aws_cloudwatch_metric_alarm.embedder_scale_out.namespace == "AWS/SQS" &&
      aws_cloudwatch_metric_alarm.embedder_scale_out.metric_name == "ApproximateNumberOfMessagesVisible" &&
      aws_cloudwatch_metric_alarm.embedder_scale_out.comparison_operator == "GreaterThanOrEqualToThreshold" &&
      aws_cloudwatch_metric_alarm.embedder_scale_out.threshold == 1 &&
      aws_cloudwatch_metric_alarm.embedder_scale_out.period == 60 &&
      aws_cloudwatch_metric_alarm.embedder_scale_out.evaluation_periods == 1 &&
      startswith(aws_cloudwatch_metric_alarm.embedder_scale_out.alarm_name, "scholarchain-dev-")
    )
    error_message = "The scale-out alarm is ApproximateNumberOfMessagesVisible >= 1 on the work queue, named under scholarchain-dev-."
  }

  # Scale-in: exact capacity 0 after 5 consecutive idle minutes (visible + in-flight), cooldown 300 s.
  assert {
    condition = (
      aws_appautoscaling_policy.embedder_scale_in.policy_type == "StepScaling" &&
      aws_appautoscaling_policy.embedder_scale_in.step_scaling_policy_configuration[0].adjustment_type == "ExactCapacity" &&
      aws_appautoscaling_policy.embedder_scale_in.step_scaling_policy_configuration[0].cooldown == 300 &&
      length(aws_appautoscaling_policy.embedder_scale_in.step_scaling_policy_configuration[0].step_adjustment) == 1 &&
      one(aws_appautoscaling_policy.embedder_scale_in.step_scaling_policy_configuration[0].step_adjustment).scaling_adjustment == 0 &&
      one(aws_appautoscaling_policy.embedder_scale_in.step_scaling_policy_configuration[0].step_adjustment).metric_interval_upper_bound == "0"
    )
    error_message = "Scale-in: StepScaling to exact capacity 0, cooldown 300 s."
  }

  assert {
    condition = (
      aws_cloudwatch_metric_alarm.embedder_scale_in.alarm_name == "scholarchain-dev-bounded-embedder-idle-scale-in" &&
      aws_cloudwatch_metric_alarm.embedder_scale_in.comparison_operator == "LessThanThreshold" &&
      aws_cloudwatch_metric_alarm.embedder_scale_in.threshold == 1 &&
      aws_cloudwatch_metric_alarm.embedder_scale_in.evaluation_periods == 5 &&
      aws_cloudwatch_metric_alarm.embedder_scale_in.datapoints_to_alarm == 5 &&
      aws_cloudwatch_metric_alarm.embedder_scale_in.treat_missing_data == "notBreaching" &&
      length(aws_cloudwatch_metric_alarm.embedder_scale_in.metric_query) == 3 &&
      anytrue([for q in aws_cloudwatch_metric_alarm.embedder_scale_in.metric_query : q.expression == "visible + inflight" && q.return_data]) &&
      toset([for q in aws_cloudwatch_metric_alarm.embedder_scale_in.metric_query : q.metric[0].metric_name if length(q.metric) > 0]) == toset(["ApproximateNumberOfMessagesVisible", "ApproximateNumberOfMessagesNotVisible"])
    )
    error_message = "The scale-in alarm is metric math visible + in-flight < 1 for 5 of 5 one-minute periods, missing data never breaching."
  }

  # No SNS action: scaling alarms act on their policies only.
  assert {
    condition     = length(aws_cloudwatch_metric_alarm.embedder_scale_out.alarm_actions) == 1 && length(aws_cloudwatch_metric_alarm.embedder_scale_in.alarm_actions) == 1
    error_message = "Each scaling alarm has exactly one action: its scaling policy."
  }

  # The api keeps its CPU target tracking policy.
  assert {
    condition     = aws_appautoscaling_policy.api_cpu.policy_type == "TargetTrackingScaling" && aws_appautoscaling_policy.api_cpu.target_tracking_scaling_policy_configuration[0].target_value == 60
    error_message = "The api CPU target tracking policy stays."
  }

  # Container Insights is off by default and then owns no log group.
  assert {
    condition     = one(aws_ecs_cluster.this.setting).value == "disabled" && length(aws_cloudwatch_log_group.container_insights) == 0
    error_message = "Container Insights defaults to disabled with no performance log group."
  }

  # The worker backlog policy exists when the variable is true (dev.tfvars sets false; the module default is true).
  assert {
    condition     = length(aws_appautoscaling_policy.worker_backlog) == (var.worker_backlog_scaling_enabled ? 1 : 0)
    error_message = "The worker backlog policy follows worker_backlog_scaling_enabled."
  }
}

run "container_insights_variable_enables_it_and_owns_the_log_group" {
  command = plan

  module {
    source = "../../modules/ecs"
  }

  variables {
    cluster_name                        = "scholarchain-dev-bounded"
    region                              = "us-east-1"
    vpc_id                              = "vpc-0123456789abcdef0"
    app_subnet_ids                      = ["subnet-0123456789abcdef0"]
    api_security_group_id               = "sg-0123456789abcdef0"
    worker_security_group_id            = "sg-0123456789abcdef1"
    embedder_security_group_id          = "sg-0123456789abcdef1"
    repository_url                      = "123456789012.dkr.ecr.us-east-1.amazonaws.com/scholarchain-dev-services"
    image_tag                           = "abcdef1"
    execution_role_arn                  = "arn:aws:iam::123456789012:role/e"
    api_task_role_arn                   = "arn:aws:iam::123456789012:role/a"
    worker_task_role_arn                = "arn:aws:iam::123456789012:role/w"
    embedder_task_role_arn              = "arn:aws:iam::123456789012:role/m"
    log_group_names                     = { api = "a", embedding-worker = "w", embedder = "m", loader = "l" }
    queue_name                          = "q"
    api_environment                     = {}
    worker_environment                  = {}
    embedder_environment                = {}
    embedder_visibility_timeout_seconds = 300
    embedder_max_receive_count          = 3
    loader_task_role_arns               = {}
    loader_environment                  = {}
    container_insights                  = true
  }

  assert {
    condition     = one(aws_ecs_cluster.this.setting).value == "enabled" && length(aws_cloudwatch_log_group.container_insights) == 1
    error_message = "container_insights = true enables the cluster setting and creates the performance log group (so the cleanup deletes it)."
  }

  assert {
    condition     = aws_cloudwatch_log_group.container_insights[0].name == "/aws/ecs/containerinsights/scholarchain-dev-bounded/performance" && aws_cloudwatch_log_group.container_insights[0].retention_in_days == 7
    error_message = "The performance log group has the name ECS writes to and a 7 day retention."
  }
}

run "worker_backlog_policy_can_be_switched_off" {
  command = plan

  module {
    source = "../../modules/ecs"
  }

  variables {
    cluster_name                        = "scholarchain-dev-bounded"
    region                              = "us-east-1"
    vpc_id                              = "vpc-0123456789abcdef0"
    app_subnet_ids                      = ["subnet-0123456789abcdef0"]
    api_security_group_id               = "sg-0123456789abcdef0"
    worker_security_group_id            = "sg-0123456789abcdef1"
    embedder_security_group_id          = "sg-0123456789abcdef1"
    repository_url                      = "123456789012.dkr.ecr.us-east-1.amazonaws.com/scholarchain-dev-services"
    image_tag                           = "abcdef1"
    execution_role_arn                  = "arn:aws:iam::123456789012:role/e"
    api_task_role_arn                   = "arn:aws:iam::123456789012:role/a"
    worker_task_role_arn                = "arn:aws:iam::123456789012:role/w"
    embedder_task_role_arn              = "arn:aws:iam::123456789012:role/m"
    log_group_names                     = { api = "a", embedding-worker = "w", embedder = "m", loader = "l" }
    queue_name                          = "q"
    api_environment                     = {}
    worker_environment                  = {}
    embedder_environment                = {}
    embedder_visibility_timeout_seconds = 300
    embedder_max_receive_count          = 3
    loader_task_role_arns               = {}
    loader_environment                  = {}
    worker_backlog_scaling_enabled      = false
    api_max_tasks                       = 4
  }

  assert {
    condition     = length(aws_appautoscaling_policy.worker_backlog) == 0 && aws_appautoscaling_target.api.max_capacity == 4
    error_message = "worker_backlog_scaling_enabled = false removes the worker policy; api_max_tasks 4 is accepted."
  }
}

run "embedder_maximum_above_four_is_refused" {
  command = plan

  module {
    source = "../../modules/ecs"
  }

  variables {
    cluster_name                        = "scholarchain-dev-bounded"
    region                              = "us-east-1"
    vpc_id                              = "vpc-0123456789abcdef0"
    app_subnet_ids                      = ["subnet-0123456789abcdef0"]
    api_security_group_id               = "sg-0123456789abcdef0"
    worker_security_group_id            = "sg-0123456789abcdef1"
    embedder_security_group_id          = "sg-0123456789abcdef1"
    repository_url                      = "123456789012.dkr.ecr.us-east-1.amazonaws.com/scholarchain-dev-services"
    image_tag                           = "abcdef1"
    execution_role_arn                  = "arn:aws:iam::123456789012:role/e"
    api_task_role_arn                   = "arn:aws:iam::123456789012:role/a"
    worker_task_role_arn                = "arn:aws:iam::123456789012:role/w"
    embedder_task_role_arn              = "arn:aws:iam::123456789012:role/m"
    log_group_names                     = { api = "a", embedding-worker = "w", embedder = "m", loader = "l" }
    queue_name                          = "q"
    api_environment                     = {}
    worker_environment                  = {}
    embedder_environment                = {}
    embedder_visibility_timeout_seconds = 300
    embedder_max_receive_count          = 3
    loader_task_role_arns               = {}
    loader_environment                  = {}
    embedder_max_tasks                  = 5
  }

  expect_failures = [var.embedder_max_tasks]
}

# Phase 15 D-07 item 14: --max-requests-per-minute is a variable, whole number 1..6000.
run "embedder_request_budget_above_6000_is_refused" {
  command = plan

  module {
    source = "../../modules/ecs"
  }

  variables {
    cluster_name                        = "scholarchain-dev-bounded"
    region                              = "us-east-1"
    vpc_id                              = "vpc-0123456789abcdef0"
    app_subnet_ids                      = ["subnet-0123456789abcdef0"]
    api_security_group_id               = "sg-0123456789abcdef0"
    worker_security_group_id            = "sg-0123456789abcdef1"
    embedder_security_group_id          = "sg-0123456789abcdef1"
    repository_url                      = "123456789012.dkr.ecr.us-east-1.amazonaws.com/scholarchain-dev-services"
    image_tag                           = "abcdef1"
    execution_role_arn                  = "arn:aws:iam::123456789012:role/e"
    api_task_role_arn                   = "arn:aws:iam::123456789012:role/a"
    worker_task_role_arn                = "arn:aws:iam::123456789012:role/w"
    embedder_task_role_arn              = "arn:aws:iam::123456789012:role/m"
    log_group_names                     = { api = "a", embedding-worker = "w", embedder = "m", loader = "l" }
    queue_name                          = "q"
    api_environment                     = {}
    worker_environment                  = {}
    embedder_environment                = {}
    embedder_visibility_timeout_seconds = 300
    embedder_max_receive_count          = 5
    loader_task_role_arns               = {}
    loader_environment                  = {}
    embedder_max_requests_per_minute    = 6001
  }

  expect_failures = [var.embedder_max_requests_per_minute]
}

run "embedder_request_budget_zero_is_refused" {
  command = plan

  module {
    source = "../../modules/ecs"
  }

  variables {
    cluster_name                        = "scholarchain-dev-bounded"
    region                              = "us-east-1"
    vpc_id                              = "vpc-0123456789abcdef0"
    app_subnet_ids                      = ["subnet-0123456789abcdef0"]
    api_security_group_id               = "sg-0123456789abcdef0"
    worker_security_group_id            = "sg-0123456789abcdef1"
    embedder_security_group_id          = "sg-0123456789abcdef1"
    repository_url                      = "123456789012.dkr.ecr.us-east-1.amazonaws.com/scholarchain-dev-services"
    image_tag                           = "abcdef1"
    execution_role_arn                  = "arn:aws:iam::123456789012:role/e"
    api_task_role_arn                   = "arn:aws:iam::123456789012:role/a"
    worker_task_role_arn                = "arn:aws:iam::123456789012:role/w"
    embedder_task_role_arn              = "arn:aws:iam::123456789012:role/m"
    log_group_names                     = { api = "a", embedding-worker = "w", embedder = "m", loader = "l" }
    queue_name                          = "q"
    api_environment                     = {}
    worker_environment                  = {}
    embedder_environment                = {}
    embedder_visibility_timeout_seconds = 300
    embedder_max_receive_count          = 5
    loader_task_role_arns               = {}
    loader_environment                  = {}
    embedder_max_requests_per_minute    = 0
  }

  expect_failures = [var.embedder_max_requests_per_minute]
}

run "embedder_scale_out_cooldown_outside_60_to_120_is_refused" {
  command = plan

  module {
    source = "../../modules/ecs"
  }

  variables {
    cluster_name                        = "scholarchain-dev-bounded"
    region                              = "us-east-1"
    vpc_id                              = "vpc-0123456789abcdef0"
    app_subnet_ids                      = ["subnet-0123456789abcdef0"]
    api_security_group_id               = "sg-0123456789abcdef0"
    worker_security_group_id            = "sg-0123456789abcdef1"
    embedder_security_group_id          = "sg-0123456789abcdef1"
    repository_url                      = "123456789012.dkr.ecr.us-east-1.amazonaws.com/scholarchain-dev-services"
    image_tag                           = "abcdef1"
    execution_role_arn                  = "arn:aws:iam::123456789012:role/e"
    api_task_role_arn                   = "arn:aws:iam::123456789012:role/a"
    worker_task_role_arn                = "arn:aws:iam::123456789012:role/w"
    embedder_task_role_arn              = "arn:aws:iam::123456789012:role/m"
    log_group_names                     = { api = "a", embedding-worker = "w", embedder = "m", loader = "l" }
    queue_name                          = "q"
    api_environment                     = {}
    worker_environment                  = {}
    embedder_environment                = {}
    embedder_visibility_timeout_seconds = 300
    embedder_max_receive_count          = 3
    loader_task_role_arns               = {}
    loader_environment                  = {}
    embedder_scale_out_cooldown_seconds = 30
  }

  expect_failures = [var.embedder_scale_out_cooldown_seconds]
}

run "enqueue_task_runs_under_the_vector_loader_role_with_the_enqueue_main" {
  command = plan

  module {
    source = "../../modules/ecs"
  }

  variables {
    cluster_name                        = "scholarchain-dev-bounded"
    region                              = "us-east-1"
    vpc_id                              = "vpc-0123456789abcdef0"
    app_subnet_ids                      = ["subnet-0123456789abcdef0"]
    api_security_group_id               = "sg-0123456789abcdef0"
    worker_security_group_id            = "sg-0123456789abcdef1"
    embedder_security_group_id          = "sg-0123456789abcdef1"
    repository_url                      = "123456789012.dkr.ecr.us-east-1.amazonaws.com/scholarchain-dev-services"
    image_tag                           = "abcdef1"
    execution_role_arn                  = "arn:aws:iam::123456789012:role/e"
    api_task_role_arn                   = "arn:aws:iam::123456789012:role/a"
    worker_task_role_arn                = "arn:aws:iam::123456789012:role/w"
    embedder_task_role_arn              = "arn:aws:iam::123456789012:role/m"
    log_group_names                     = { api = "a", embedding-worker = "w", embedder = "m", loader = "l" }
    queue_name                          = "q"
    api_environment                     = {}
    worker_environment                  = {}
    embedder_environment                = {}
    embedder_visibility_timeout_seconds = 300
    embedder_max_receive_count          = 5
    loader_task_role_arns               = { vector = "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-vector-loader-task" }
    loader_environment                  = {}
  }

  assert {
    condition = (
      aws_ecs_task_definition.enqueue[0].family == "scholarchain-dev-bounded-enqueue" &&
      aws_ecs_task_definition.enqueue[0].task_role_arn == "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-vector-loader-task" &&
      jsondecode(aws_ecs_task_definition.enqueue[0].container_definitions)[0].name == "enqueue" &&
      jsondecode(aws_ecs_task_definition.enqueue[0].container_definitions)[0].entryPoint[length(jsondecode(aws_ecs_task_definition.enqueue[0].container_definitions)[0].entryPoint) - 1] == "scholarchain.storage.cli.EnqueueMain" &&
      output.enqueue_task_definition_family == "scholarchain-dev-bounded-enqueue" && output.enqueue_container_name == "enqueue"
    )
    error_message = "The enqueue task definition is <cluster>-enqueue, runs EnqueueMain under the vector loader task role, container name enqueue."
  }

  # The redrive count passed to the embedder follows the variable (a higher value for a load run).
  assert {
    condition     = contains(jsondecode(aws_ecs_task_definition.embedder.container_definitions)[0].command, "5") && index(jsondecode(aws_ecs_task_definition.embedder.container_definitions)[0].command, "--max-receive-count") + 1 == index(jsondecode(aws_ecs_task_definition.embedder.container_definitions)[0].command, "5")
    error_message = "--max-receive-count follows embedder_max_receive_count."
  }
}

# ---- modules/iam ----------------------------------------------------------------------------

run "embedder_task_role_is_least_privilege" {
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
    queue_arn                   = "arn:aws:sqs:us-east-1:123456789012:scholarchain-dev-bounded-embedding-work"
    dlq_arn                     = "arn:aws:sqs:us-east-1:123456789012:scholarchain-dev-bounded-embedding-work-dlq"
    neptune_cluster_resource_id = "cluster-ABCDEFGHIJKLMNOP"
    api_auth_secret_arn         = "arn:aws:secretsmanager:us-east-1:123456789012:secret:scholarchain/dev/api-auth-AbCdEf"
    ecr_repository_arn          = "arn:aws:ecr:us-east-1:123456789012:repository/scholarchain-dev-services"
    ecs_cluster_name            = "scholarchain-dev-bounded"
    log_group_arns              = { api = "arn:aws:logs:us-east-1:123456789012:log-group:/scholarchain/dev/api", embedder = "arn:aws:logs:us-east-1:123456789012:log-group:/scholarchain/dev/embedder" }
    table_arns = {
      run-ledger        = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-run-ledger"
      entity-link-cache = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-entity-link-cache"
      artifact-registry = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-artifact-registry"
      query-session     = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-query-session"
      evidence-bundle   = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-evidence-bundle"
    }
    vector_index_arns = {
      a = "arn:aws:s3vectors:us-east-1:123456789012:bucket/scholarchain-dev-vectors/index/a"
      b = "arn:aws:s3vectors:us-east-1:123456789012:bucket/scholarchain-dev-vectors/index/b"
    }
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
  }

  assert {
    condition     = aws_iam_role.embedder.name == "scholarchain-dev-bounded-embedder-task" && aws_iam_role.embedder.permissions_boundary == "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
    error_message = "The embedder role is scholarchain-dev-bounded-embedder-task and carries the stack boundary."
  }

  # Queue: receive, delete, change visibility, attributes - and no Send. The DLQ: attributes only.
  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.embedder.statement :
      s.sid == "ConsumeEmbeddingQueue" && toset(s.actions) == toset(["sqs:ReceiveMessage", "sqs:DeleteMessage", "sqs:ChangeMessageVisibility", "sqs:GetQueueAttributes"]) && s.resources == toset([var.queue_arn])
    ])
    error_message = "The embedder consumes the work queue (receive, delete, change visibility, attributes) and nothing else."
  }

  # The exact statement set (storage report 37, tightened in infra-b2): nothing else.
  assert {
    condition = toset([for s in data.aws_iam_policy_document.embedder.statement : s.sid]) == toset([
      "ConsumeEmbeddingQueue", "VectorsPutAndRead", "ReadSummaryTexts", "InvokeEmbeddingModel", "EnvironmentKeyUse",
    ]) && length(data.aws_iam_policy_document.embedder.statement) == 5
    error_message = "The embedder policy is exactly five statements: queue consume, vectors put and read, summary text read, Titan, key. No DLQ, no S3 write, no ListBucket."
  }

  # S3 Vectors: four actions on the index ARNs only (no ListVectors, no QueryVectors).
  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.embedder.statement :
      s.sid == "VectorsPutAndRead" && s.actions == toset(["s3vectors:GetIndex", "s3vectors:PutVectors", "s3vectors:GetVectors", "s3vectors:ListTagsForResource"]) && s.resources == toset(values(var.vector_index_arns))
    ])
    error_message = "PutVectors, GetVectors, GetIndex and ListTagsForResource on the five environment index ARNs only."
  }

  assert {
    condition = alltrue([
      for s in data.aws_iam_policy_document.embedder.statement : alltrue([
        for a in s.actions : !startswith(a, "s3:") || a == "s3:GetObject"
      ])
    ])
    error_message = "The only S3 action of the embedder is s3:GetObject."
  }

  # S3: the summary texts prefix, read by exact key.
  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.embedder.statement :
      s.sid == "ReadSummaryTexts" && s.actions == toset(["s3:GetObject"]) && s.resources == toset(["arn:aws:s3:::scholarchain-dev-curated/semantic-context/env=dev/summaries/*"])
    ])
    error_message = "The embedder reads the summary texts prefix of the curated bucket only."
  }

  # Titan only: InvokeModel on the configured embedding model, no Converse, no streaming.
  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.embedder.statement :
      s.sid == "InvokeEmbeddingModel" && s.actions == toset(["bedrock:InvokeModel"]) && s.resources == toset(["arn:aws:bedrock:us-east-1::foundation-model/amazon.titan-embed-text-v2:0"])
    ])
    error_message = "The embedder may invoke the Titan embedding model only."
  }

  # Whole policy: no Delete*, no wildcard action, no queue send, no graph, no DynamoDB, no secrets,
  # no IAM, and no statement resource that is a bare wildcard.
  assert {
    condition = alltrue([
      for s in data.aws_iam_policy_document.embedder.statement : alltrue([
        for a in s.actions : !strcontains(lower(a), "delete") || a == "sqs:DeleteMessage"
      ])
    ])
    error_message = "The embedder holds no Delete* action except consuming (deleting) its own queue messages."
  }

  assert {
    condition = alltrue([
      for s in data.aws_iam_policy_document.embedder.statement : alltrue([
        for a in s.actions : a != "*" && !endswith(a, ":*") && !startswith(a, "neptune-db:") && !startswith(a, "dynamodb:") && !startswith(a, "secretsmanager:") && !startswith(a, "iam:") && a != "sqs:SendMessage"
      ]) && !contains(s.resources, "*")
    ])
    error_message = "No wildcard action or resource, no graph, DynamoDB, secret, IAM or queue send in the embedder policy."
  }

  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.embedder.statement :
      s.sid == "EnvironmentKeyUse" && s.actions == toset(["kms:Decrypt", "kms:GenerateDataKey"]) && s.resources == toset([var.kms_key_arn])
    ])
    error_message = "KMS: Decrypt and GenerateDataKey on the environment key only (as the loader roles)."
  }

}

# ---- modules/monitoring ---------------------------------------------------------------------

run "api_p95_latency_alarm_is_the_alb_p95_over_a_bounded_variable" {
  command = plan

  module {
    source = "../../modules/monitoring"
  }

  variables {
    name_prefix                = "scholarchain-dev-bounded"
    region                     = "us-east-1"
    alarm_actions              = ["arn:aws:sns:us-east-1:123456789012:scholarchain-dev-alarms"]
    cluster_name               = "scholarchain-dev-bounded"
    api_service_name           = "api"
    worker_service_name        = "embedding-worker"
    embedder_service_name      = "scholarchain-dev-bounded-embedder"
    alb_arn_suffix             = "app/scholarchain-dev/0123456789abcdef"
    target_group_arn_suffix    = "targetgroup/scholarchain-dev-api/0123456789abcdef"
    queue_name                 = "scholarchain-dev-bounded-embedding-work"
    dlq_name                   = "scholarchain-dev-bounded-embedding-work-dlq"
    neptune_cluster_identifier = "scholarchain-dev-bounded"
    neptune_max_ncu            = 2.5
    table_names                = { run-ledger = "scholarchain-dev-run-ledger" }
    state_machine_arn          = "arn:aws:states:us-east-1:123456789012:stateMachine:scholarchain-dev-bounded"
    embedding_model_id         = "amazon.titan-embed-text-v2:0"
    synthesis_model_id         = "us.amazon.nova-2-lite-v1:0"
    api_latency_p95_seconds    = 5
  }

  assert {
    condition = (
      aws_cloudwatch_metric_alarm.api_latency_p95.alarm_name == "scholarchain-dev-bounded-api-latency-p95" &&
      aws_cloudwatch_metric_alarm.api_latency_p95.namespace == "AWS/ApplicationELB" &&
      aws_cloudwatch_metric_alarm.api_latency_p95.metric_name == "TargetResponseTime" &&
      aws_cloudwatch_metric_alarm.api_latency_p95.extended_statistic == "p95" &&
      aws_cloudwatch_metric_alarm.api_latency_p95.threshold == 5
    )
    error_message = "The api p95 alarm is the ALB TargetResponseTime p95 over var.api_latency_p95_seconds."
  }

  # Phase 15 dashboard widgets (indexes 8 to 13; the Bedrock widget stays at index 7).
  assert {
    condition = (
      length(jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets) == 14 &&
      length(jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[8].properties.metrics) == 2 &&
      length(jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[9].properties.metrics) == 2 &&
      alltrue([
        for i in [8, 9] : alltrue([
          for r in jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[i].properties.metrics :
          length(r) == 1 && strcontains(r[0].expression, "SEARCH('{AWS/ElasticMapReduce,JobFlowId}")
        ])
      ])
    )
    error_message = "The two EMR widgets each hold two single-element SEARCH rows on AWS/ElasticMapReduce with the JobFlowId dimension (clusters H and S)."
  }

  assert {
    condition = (
      anytrue([for r in jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[8].properties.metrics : strcontains(r[0].expression, "TotalUnitsRequested")]) &&
      anytrue([for r in jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[8].properties.metrics : strcontains(r[0].expression, "TotalUnitsRunning")]) &&
      anytrue([for r in jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[9].properties.metrics : strcontains(r[0].expression, "ContainerPending")]) &&
      anytrue([for r in jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[9].properties.metrics : strcontains(r[0].expression, "AppsPending")])
    )
    error_message = "The EMR widgets search TotalUnitsRequested, TotalUnitsRunning, ContainerPending and AppsPending."
  }

  assert {
    condition = (
      toset([for r in jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[10].properties.metrics : r[1]]) == toset(["NumberOfMessagesSent", "NumberOfMessagesDeleted", "ApproximateNumberOfMessagesNotVisible", "ApproximateNumberOfMessagesVisible"]) &&
      jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[10].properties.metrics[0][3] == "scholarchain-dev-bounded-embedding-work" &&
      jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[11].properties.metrics[0][3] == "scholarchain-dev-bounded-embedding-work-dlq" &&
      jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[11].properties.metrics[0][1] == "ApproximateNumberOfMessagesVisible"
    )
    error_message = "The queue widget carries sent, deleted, in-flight and visible for the work queue; the DLQ widget carries its visible count."
  }

  assert {
    condition = (
      length(jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[12].properties.metrics) == 6 &&
      jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[12].properties.metrics[0][0] == "ECS/ContainerInsights" &&
      jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[12].properties.metrics[0][1] == "DesiredTaskCount" &&
      jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[12].properties.metrics[1][1] == "RunningTaskCount" &&
      jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[12].properties.metrics[0][5] == "api" &&
      jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[12].properties.metrics[2][5] == "embedding-worker" &&
      jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[12].properties.metrics[4][5] == "scholarchain-dev-bounded-embedder"
    )
    error_message = "The ECS widget shows DesiredTaskCount and RunningTaskCount for api, embedding-worker and embedder."
  }
}

run "api_p95_latency_threshold_above_60_seconds_is_refused" {
  command = plan

  module {
    source = "../../modules/monitoring"
  }

  variables {
    name_prefix                = "scholarchain-dev-bounded"
    region                     = "us-east-1"
    alarm_actions              = []
    cluster_name               = "c"
    api_service_name           = "api"
    worker_service_name        = "w"
    alb_arn_suffix             = "app/x/1"
    target_group_arn_suffix    = "targetgroup/x/1"
    queue_name                 = "q"
    dlq_name                   = "dlq"
    neptune_cluster_identifier = "n"
    neptune_max_ncu            = 2.5
    table_names                = { run = "t" }
    state_machine_arn          = "arn:aws:states:us-east-1:123456789012:stateMachine:s"
    embedding_model_id         = "amazon.titan-embed-text-v2:0"
    synthesis_model_id         = "us.amazon.nova-2-lite-v1:0"
    api_latency_p95_seconds    = 61
  }

  expect_failures = [var.api_latency_p95_seconds]
}

# ---- the dev root ---------------------------------------------------------------------------

run "dev_root_wires_the_embedder_and_keeps_api_max_four" {
  command = plan

  variables {
    api_max_tasks                  = 4
    worker_backlog_scaling_enabled = false
  }

  assert {
    condition     = output.contract_outputs.embedder_service_name == "scholarchain-dev-bounded-embedder" && output.embedder_scaling.min_tasks == 0 && output.embedder_scaling.max_tasks == 4
    error_message = "The dev stack exposes the embedder service with min 0 and max 4."
  }

  assert {
    condition     = output.embedder_scaling.scale_out_alarm == "scholarchain-dev-bounded-embedder-backlog-scale-out" && output.embedder_scaling.scale_in_alarm == "scholarchain-dev-bounded-embedder-idle-scale-in"
    error_message = "The scaling alarms are named under scholarchain-dev-."
  }

  # Phase 15 D-07 items 8 and 14: 5 receives (queue redrive and the embedder flag from the one variable) and
  # 13 requests per minute per task, with the maximum of 4 tasks (4 x 13 = 52 of the fixed 60 RPM).
  assert {
    condition = (
      output.embedder_scaling.command[index(output.embedder_scaling.command, "--max-receive-count") + 1] == "5" &&
      output.embedder_scaling.command[index(output.embedder_scaling.command, "--max-requests-per-minute") + 1] == "13" &&
      output.embedder_scaling.max_tasks == 4 && output.embedder_scaling.max_tasks * 13 <= 60
    )
    error_message = "dev: the embedder gets --max-receive-count 5 and --max-requests-per-minute 13, at most 4 tasks (52 requests per minute)."
  }
}
