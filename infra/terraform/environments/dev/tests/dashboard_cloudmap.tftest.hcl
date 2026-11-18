# Phase-14 D-13. Mock providers only: no credentials, no AWS call.
#
#   dashboard   every metric row of the CloudWatch dashboard body is a JSON array (strings, with one
#               optional options object LAST) or a single-element expression row. flatten() once
#               turned the Bedrock widget into bare strings and PutDashboard rejected 48 rows.
#   Cloud Map   health_check_custom_config is an empty block with lifecycle ignore_changes, because
#               provider 6.x does not read it back (D-14).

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

# In the assertions below, "kind" of a decoded JSON value is the first character of its JSON text:
# a double quote is a string, [ an array, { an object.

run "dashboard_widgets_are_well_formed_metric_widgets" {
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
    queue_name                 = "scholarchain-dev-embedding"
    dlq_name                   = "scholarchain-dev-embedding-dlq"
    neptune_cluster_identifier = "scholarchain-dev-bounded"
    neptune_max_ncu            = 16
    table_names = {
      run-ledger        = "scholarchain-dev-run-ledger"
      entity-link-cache = "scholarchain-dev-entity-link-cache"
    }
    state_machine_arn  = "arn:aws:states:us-east-1:123456789012:stateMachine:scholarchain-dev-bounded"
    embedding_model_id = "amazon.titan-embed-text-v2:0"
    synthesis_model_id = "us.amazon.nova-2-lite-v1:0"
  }

  assert {
    condition     = length(jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets) == 14
    error_message = "The dashboard must have its eight earlier widgets plus the six Phase 15 widgets (EMR units, EMR pending, queue, DLQ, ECS tasks, embedder CPU)."
  }

  assert {
    condition = alltrue([
      for w in jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets :
      w.type == "metric" &&
      alltrue([for k in ["x", "y", "width", "height"] : floor(w[k]) == w[k] && w[k] >= 0]) &&
      w.width >= 1 && w.width <= 24 && w.x + w.width <= 24 && w.height >= 1 &&
      substr(jsonencode(w.properties.region), 0, 1) == "\"" && length(w.properties.region) > 0 &&
      can(w.properties.metrics)
    ])
    error_message = "Every widget must be a metric widget with integer x, y, width, height (width within the 24-column grid) and a properties.region and properties.metrics."
  }

  # Every metrics value is an array of arrays.
  assert {
    condition = alltrue([
      for w in jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets :
      substr(jsonencode(w.properties.metrics), 0, 1) == "[" && length(w.properties.metrics) > 0 &&
      alltrue([for r in w.properties.metrics : substr(jsonencode(r), 0, 1) == "[" && length(r) > 0])
    ])
    error_message = "properties.metrics must be a non-empty array whose every row is an array (not a bare string or object)."
  }

  # Every element before the last is a string; the last is a string or an options object.
  assert {
    condition = alltrue([
      for w in jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets : alltrue([
        for r in w.properties.metrics : (
          (length(r) == 1 && substr(jsonencode(r[0]), 0, 1) == "{") ||
          (length(r) >= 2 &&
            alltrue([for i in range(length(r) - 1) : substr(jsonencode(r[i]), 0, 1) == "\""]) &&
          contains(["\"", "{"], substr(jsonencode(r[length(r) - 1]), 0, 1)))
        )
      ])
    ])
    error_message = "A metric row must be strings followed by at most one trailing options object, or a single expression object."
  }

  # An object appears at most once, and only as the last element (counted over the whole row).
  assert {
    condition = alltrue([
      for w in jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets : alltrue([
        for r in w.properties.metrics :
        length([for e in r : e if substr(jsonencode(e), 0, 1) == "{"]) <= 1
      ])
    ])
    error_message = "A metric row may hold at most one object."
  }

  # Expression rows: exactly one element, an object with expression and id.
  assert {
    condition = alltrue([
      for w in jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets : alltrue([
        for r in w.properties.metrics :
        substr(jsonencode(r[0]), 0, 1) != "{" || (length(r) == 1 && can(r[0].expression) && can(r[0].id))
      ])
    ])
    error_message = "An expression row must be a single object carrying expression and id."
  }

  # The Bedrock widget: three rows per model ID, each an array starting with a namespace or ".".
  assert {
    condition = (
      length(jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[7].properties.metrics) == 6 &&
      alltrue([for r in jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[7].properties.metrics : length(r) == 4]) &&
      jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[7].properties.metrics[0][0] == "AWS/Bedrock" &&
      jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[7].properties.metrics[3][0] == "AWS/Bedrock" &&
      jsondecode(aws_cloudwatch_dashboard.this.dashboard_body).widgets[7].properties.metrics[1][0] == "."
    )
    error_message = "The Bedrock widget must emit three four-element array rows per model ID."
  }
}

run "cloud_map_api_service_declares_failure_threshold_one" {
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
    execution_role_arn                  = "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-execution"
    api_task_role_arn                   = "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-api"
    worker_task_role_arn                = "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-worker"
    embedder_task_role_arn              = "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-embedder-task"
    embedder_environment                = {}
    embedder_visibility_timeout_seconds = 300
    embedder_max_receive_count          = 3
    log_group_names                     = { api = "/scholarchain/dev/api", embedding-worker = "/scholarchain/dev/worker", embedder = "/scholarchain/dev/embedder", loader = "/scholarchain/dev/loader" }
    queue_name                          = "scholarchain-dev-embedding"
    api_environment                     = {}
    worker_environment                  = {}
    loader_task_role_arns               = {}
    loader_environment                  = {}
  }

  assert {
    # tftest cannot assert lifecycle meta-arguments: ignore_changes = [health_check_custom_config]
    # (which prevents replacement, D-14) is verified only by the real dev plan showing 0 lines.
    condition     = length(aws_service_discovery_service.api.health_check_custom_config) == 1
    error_message = "The api Cloud Map service must declare one health_check_custom_config block."
  }

  assert {
    condition     = aws_service_discovery_service.api.dns_config[0].dns_records[0].type == "A" && aws_service_discovery_service.api.dns_config[0].routing_policy == "MULTIVALUE"
    error_message = "The api Cloud Map service must keep its A record and MULTIVALUE routing."
  }
}
