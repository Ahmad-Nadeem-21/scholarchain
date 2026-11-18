# Dashboards and alarms for the session stack: API latency and errors (ALB), ECS services, SQS
# backlog, Neptune, DynamoDB throttling, the bounded pipeline (Step Functions, which also bounds the
# EMR run time) and Bedrock usage. Alarms notify the SNS topic from modules/observability.
#
# Not covered by a static alarm, on purpose:
#   - EMR cluster metrics (the clusters are created per run, so their JobFlowIds are unknown at plan
#     time): the pipeline execution-time and failure alarms plus the cluster idle timeout bound it.
#     The DASHBOARD does show them (Phase 15 D-03 item 4), through SEARCH expressions on the
#     JobFlowId dimension, which picks up cluster H and cluster S (and any other) without a plan-time
#     ID.
#   - S3 Vectors client metrics: S3 Vectors publishes no CloudWatch metric the course relies on;
#     the api /metrics endpoint (scraped inside the VPC) carries client-side counters.
# The Bedrock alarms use the ModelId dimension with the configured model and profile IDs. Whether
# the metric appears under the profile ID or the foundation-model ID is UNVERIFIED until a call is
# made, so these alarms treat missing data as not breaching.

terraform {
  required_version = ">= 1.10.0, < 2.0.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "6.71.0"
    }
  }
}

locals {
  tables       = var.table_names
  bedrock_ids  = toset(compact([var.embedding_model_id, var.synthesis_model_id]))
  alb_dims     = { LoadBalancer = var.alb_arn_suffix }
  tg_dims      = { LoadBalancer = var.alb_arn_suffix, TargetGroup = var.target_group_arn_suffix }
  api_svc_dims = { ClusterName = var.cluster_name, ServiceName = var.api_service_name }
  wrk_svc_dims = { ClusterName = var.cluster_name, ServiceName = var.worker_service_name }

  # EMR cluster metrics (namespace AWS/ElasticMapReduce, dimension JobFlowId). SEARCH matches every
  # cluster that published the metric in the dashboard time range: with two sequential clusters per
  # run (H for Hadoop and the ER step, S for Spark) each cluster is its own line, labelled by its
  # JobFlowId. YARN metrics (ContainerPending, AppsPending) exist on the Hadoop cluster; whether the
  # Spark-only emr-spark-8.0.0 cluster publishes them is UNVERIFIED (it ships no Hadoop application).
  emr_search = {
    for m in ["TotalUnitsRequested", "TotalUnitsRunning", "ContainerPending", "AppsPending"] :
    m => "SEARCH('{AWS/ElasticMapReduce,JobFlowId} MetricName=\"${m}\"', 'Maximum', 60)"
  }
}

# ---------------------------------------------------------------------------------------------
# Alarms
# ---------------------------------------------------------------------------------------------

resource "aws_cloudwatch_metric_alarm" "api_5xx" {
  alarm_name          = "${var.name_prefix}-api-5xx"
  alarm_description   = "api targets returned 5xx responses"
  namespace           = "AWS/ApplicationELB"
  metric_name         = "HTTPCode_Target_5XX_Count"
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = var.api_5xx_threshold
  comparison_operator = "GreaterThanOrEqualToThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = var.alarm_actions
  dimensions          = local.alb_dims
}

resource "aws_cloudwatch_metric_alarm" "api_latency_p95" {
  alarm_name          = "${var.name_prefix}-api-latency-p95"
  alarm_description   = "api p95 target response time above the bound"
  namespace           = "AWS/ApplicationELB"
  metric_name         = "TargetResponseTime"
  extended_statistic  = "p95"
  period              = 300
  evaluation_periods  = 2
  threshold           = var.api_latency_p95_seconds
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = var.alarm_actions
  dimensions          = local.alb_dims
}

resource "aws_cloudwatch_metric_alarm" "api_unhealthy_targets" {
  alarm_name          = "${var.name_prefix}-api-unhealthy-targets"
  alarm_description   = "api targets failing the /readyz health check"
  namespace           = "AWS/ApplicationELB"
  metric_name         = "UnHealthyHostCount"
  statistic           = "Maximum"
  period              = 60
  evaluation_periods  = 3
  threshold           = 0
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = var.alarm_actions
  dimensions          = local.tg_dims
}

resource "aws_cloudwatch_metric_alarm" "api_cpu" {
  alarm_name          = "${var.name_prefix}-api-cpu"
  alarm_description   = "api service CPU is above 85 percent (autoscaling maximum may be reached)"
  namespace           = "AWS/ECS"
  metric_name         = "CPUUtilization"
  statistic           = "Average"
  period              = 300
  evaluation_periods  = 2
  threshold           = 85
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = var.alarm_actions
  dimensions          = local.api_svc_dims
}

resource "aws_cloudwatch_metric_alarm" "worker_cpu" {
  alarm_name          = "${var.name_prefix}-worker-cpu"
  alarm_description   = "embedding-worker CPU is above 85 percent"
  namespace           = "AWS/ECS"
  metric_name         = "CPUUtilization"
  statistic           = "Average"
  period              = 300
  evaluation_periods  = 2
  threshold           = 85
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = var.alarm_actions
  dimensions          = local.wrk_svc_dims
}

resource "aws_cloudwatch_metric_alarm" "queue_age" {
  alarm_name          = "${var.name_prefix}-embedding-queue-age"
  alarm_description   = "Embedding work is waiting longer than the bound (embedder stuck, failing or scaled to zero; a poison message is retried for about 3 x the visibility timeout before it moves to the dead-letter queue)"
  namespace           = "AWS/SQS"
  metric_name         = "ApproximateAgeOfOldestMessage"
  statistic           = "Maximum"
  period              = 300
  evaluation_periods  = 1
  threshold           = var.queue_age_seconds
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = var.alarm_actions
  dimensions          = { QueueName = var.queue_name }
}

resource "aws_cloudwatch_metric_alarm" "pipeline_failed" {
  alarm_name          = "${var.name_prefix}-pipeline-failed"
  alarm_description   = "A bounded pipeline execution failed or timed out"
  namespace           = "AWS/States"
  metric_name         = "ExecutionsFailed"
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 0
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = var.alarm_actions
  dimensions          = { StateMachineArn = var.state_machine_arn }
}

resource "aws_cloudwatch_metric_alarm" "pipeline_timed_out" {
  alarm_name          = "${var.name_prefix}-pipeline-timed-out"
  alarm_description   = "A bounded pipeline execution timed out"
  namespace           = "AWS/States"
  metric_name         = "ExecutionsTimedOut"
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 0
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = var.alarm_actions
  dimensions          = { StateMachineArn = var.state_machine_arn }
}

resource "aws_cloudwatch_metric_alarm" "pipeline_long_running" {
  alarm_name          = "${var.name_prefix}-pipeline-long-running"
  alarm_description   = "A pipeline execution (and therefore its EMR cluster) ran longer than the cost bound"
  namespace           = "AWS/States"
  metric_name         = "ExecutionTime"
  statistic           = "Maximum"
  period              = 300
  evaluation_periods  = 1
  threshold           = var.pipeline_max_seconds * 1000
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = var.alarm_actions
  dimensions          = { StateMachineArn = var.state_machine_arn }
}

resource "aws_cloudwatch_metric_alarm" "neptune_cpu" {
  alarm_name          = "${var.name_prefix}-neptune-cpu"
  alarm_description   = "Neptune CPU above 80 percent"
  namespace           = "AWS/Neptune"
  metric_name         = "CPUUtilization"
  statistic           = "Average"
  period              = 300
  evaluation_periods  = 2
  threshold           = 80
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = var.alarm_actions
  dimensions          = { DBClusterIdentifier = var.neptune_cluster_identifier }
}

resource "aws_cloudwatch_metric_alarm" "neptune_capacity" {
  alarm_name          = "${var.name_prefix}-neptune-capacity"
  alarm_description   = "Neptune serverless capacity averaged 90 percent of the declared maximum NCU for 60 minutes (Average over 4 x 15 minutes; Phase 15 D-01 item 1 replaced the 5-minute Maximum, which fired on short load spikes)"
  namespace           = "AWS/Neptune"
  metric_name         = "ServerlessDatabaseCapacity"
  statistic           = "Average"
  period              = 900
  evaluation_periods  = 4
  datapoints_to_alarm = 4
  threshold           = var.neptune_max_ncu * 0.9
  comparison_operator = "GreaterThanOrEqualToThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = var.alarm_actions
  dimensions          = { DBClusterIdentifier = var.neptune_cluster_identifier }
}

# One alarm per table on read plus write throttle events (metric math keeps the alarm count down).
resource "aws_cloudwatch_metric_alarm" "dynamodb_throttles" {
  for_each = local.tables

  alarm_name          = "${var.name_prefix}-ddb-throttles-${each.key}"
  alarm_description   = "DynamoDB table ${each.value} is throttling reads or writes"
  evaluation_periods  = 1
  threshold           = 0
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = var.alarm_actions

  metric_query {
    id          = "total"
    expression  = "reads + writes"
    label       = "throttle events"
    return_data = true
  }

  metric_query {
    id = "reads"
    metric {
      namespace   = "AWS/DynamoDB"
      metric_name = "ReadThrottleEvents"
      period      = 300
      stat        = "Sum"
      dimensions  = { TableName = each.value }
    }
  }

  metric_query {
    id = "writes"
    metric {
      namespace   = "AWS/DynamoDB"
      metric_name = "WriteThrottleEvents"
      period      = 300
      stat        = "Sum"
      dimensions  = { TableName = each.value }
    }
  }
}

resource "aws_cloudwatch_metric_alarm" "bedrock_throttles" {
  for_each = local.bedrock_ids

  alarm_name          = "${var.name_prefix}-bedrock-throttles-${substr(md5(each.value), 0, 8)}"
  alarm_description   = "Bedrock invocations are being throttled for ${each.value} (UNVERIFIED dimension, see module comment)"
  namespace           = "AWS/Bedrock"
  metric_name         = "InvocationThrottles"
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 0
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = var.alarm_actions
  dimensions          = { ModelId = each.value }
}

# ---------------------------------------------------------------------------------------------
# Dashboard
# ---------------------------------------------------------------------------------------------

locals {
  region = var.region

  widgets = [
    {
      type = "metric", x = 0, y = 0, width = 12, height = 6
      properties = {
        title   = "API requests and 5xx (ALB)"
        region  = local.region
        view    = "timeSeries"
        stat    = "Sum"
        period  = 60
        metrics = [["AWS/ApplicationELB", "RequestCount", "LoadBalancer", var.alb_arn_suffix], [".", "HTTPCode_Target_5XX_Count", ".", "."], [".", "HTTPCode_Target_4XX_Count", ".", "."]]
      }
    },
    {
      type = "metric", x = 12, y = 0, width = 12, height = 6
      properties = {
        title   = "API latency p50 / p95 / p99"
        region  = local.region
        view    = "timeSeries"
        period  = 60
        metrics = [["AWS/ApplicationELB", "TargetResponseTime", "LoadBalancer", var.alb_arn_suffix, { stat = "p50" }], ["...", { stat = "p95" }], ["...", { stat = "p99" }]]
      }
    },
    {
      type = "metric", x = 0, y = 6, width = 12, height = 6
      properties = {
        title   = "ECS CPU and memory (api, embedding-worker)"
        region  = local.region
        view    = "timeSeries"
        stat    = "Average"
        period  = 60
        metrics = [["AWS/ECS", "CPUUtilization", "ClusterName", var.cluster_name, "ServiceName", var.api_service_name], [".", "MemoryUtilization", ".", ".", ".", "."], [".", "CPUUtilization", ".", ".", "ServiceName", var.worker_service_name], [".", "MemoryUtilization", ".", ".", ".", "."]]
      }
    },
    {
      type = "metric", x = 12, y = 6, width = 12, height = 6
      properties = {
        title   = "Embedding queue depth, age and DLQ"
        region  = local.region
        view    = "timeSeries"
        stat    = "Maximum"
        period  = 60
        metrics = [["AWS/SQS", "ApproximateNumberOfMessagesVisible", "QueueName", var.queue_name], [".", "ApproximateAgeOfOldestMessage", ".", "."], [".", "ApproximateNumberOfMessagesVisible", "QueueName", var.dlq_name]]
      }
    },
    {
      type = "metric", x = 0, y = 12, width = 12, height = 6
      properties = {
        title   = "Neptune capacity and CPU"
        region  = local.region
        view    = "timeSeries"
        stat    = "Maximum"
        period  = 60
        metrics = [["AWS/Neptune", "ServerlessDatabaseCapacity", "DBClusterIdentifier", var.neptune_cluster_identifier], [".", "CPUUtilization", ".", "."]]
      }
    },
    {
      type = "metric", x = 12, y = 12, width = 12, height = 6
      properties = {
        title   = "DynamoDB throttle events (all tables)"
        region  = local.region
        view    = "timeSeries"
        stat    = "Sum"
        period  = 300
        metrics = [for k, t in local.tables : ["AWS/DynamoDB", "WriteThrottleEvents", "TableName", t]]
      }
    },
    {
      type = "metric", x = 0, y = 18, width = 12, height = 6
      properties = {
        title   = "Bounded pipeline executions"
        region  = local.region
        view    = "timeSeries"
        stat    = "Sum"
        period  = 300
        metrics = [["AWS/States", "ExecutionsStarted", "StateMachineArn", var.state_machine_arn], [".", "ExecutionsSucceeded", ".", "."], [".", "ExecutionsFailed", ".", "."], [".", "ExecutionsTimedOut", ".", "."]]
      }
    },
    {
      type = "metric", x = 12, y = 18, width = 12, height = 6
      properties = {
        title  = "Bedrock usage (embedding model and synthesis profile)"
        region = local.region
        view   = "timeSeries"
        stat   = "Sum"
        period = 300
        # concat with expansion joins the per-model row lists one level only. flatten() would also
        # flatten every row into bare strings, which PutDashboard rejects.
        metrics = concat([for id in sort(tolist(local.bedrock_ids)) : [["AWS/Bedrock", "Invocations", "ModelId", id], [".", "InvocationThrottles", ".", "."], [".", "InvocationClientErrors", ".", "."]]]...)
      }
    },
    # ---- Phase 15 D-03 item 4. Keep the Bedrock widget above at index 7 (D-13 test). ----
    {
      type = "metric", x = 0, y = 24, width = 12, height = 6
      properties = {
        title  = "EMR units requested and running (every cluster: H = Hadoop and ER, S = Spark)"
        region = local.region
        view   = "timeSeries"
        period = 60
        stat   = "Maximum"
        metrics = [
          [{ expression = local.emr_search["TotalUnitsRequested"], id = "units_requested" }],
          [{ expression = local.emr_search["TotalUnitsRunning"], id = "units_running" }],
        ]
      }
    },
    {
      type = "metric", x = 12, y = 24, width = 12, height = 6
      properties = {
        title  = "EMR containers pending and applications pending (every cluster)"
        region = local.region
        view   = "timeSeries"
        period = 60
        stat   = "Maximum"
        metrics = [
          [{ expression = local.emr_search["ContainerPending"], id = "containers_pending" }],
          [{ expression = local.emr_search["AppsPending"], id = "apps_pending" }],
        ]
      }
    },
    {
      type = "metric", x = 0, y = 30, width = 12, height = 6
      properties = {
        title  = "Embedding work queue: sent, deleted, in-flight, visible"
        region = local.region
        view   = "timeSeries"
        period = 60
        metrics = [
          ["AWS/SQS", "NumberOfMessagesSent", "QueueName", var.queue_name, { stat = "Sum" }],
          [".", "NumberOfMessagesDeleted", ".", ".", { stat = "Sum" }],
          [".", "ApproximateNumberOfMessagesNotVisible", ".", ".", { stat = "Maximum" }],
          [".", "ApproximateNumberOfMessagesVisible", ".", ".", { stat = "Maximum" }],
        ]
      }
    },
    {
      type = "metric", x = 12, y = 30, width = 12, height = 6
      properties = {
        title  = "Embedding dead-letter queue: visible and sent"
        region = local.region
        view   = "timeSeries"
        period = 60
        metrics = [
          ["AWS/SQS", "ApproximateNumberOfMessagesVisible", "QueueName", var.dlq_name, { stat = "Maximum" }],
          [".", "NumberOfMessagesSent", ".", ".", { stat = "Sum" }],
        ]
      }
    },
    {
      type = "metric", x = 0, y = 36, width = 24, height = 6
      properties = {
        title  = "ECS desired and running tasks per service (needs container_insights = true; otherwise poll describe-services)"
        region = local.region
        view   = "timeSeries"
        period = 60
        stat   = "Maximum"
        metrics = [
          ["ECS/ContainerInsights", "DesiredTaskCount", "ClusterName", var.cluster_name, "ServiceName", var.api_service_name],
          [".", "RunningTaskCount", ".", ".", ".", "."],
          [".", "DesiredTaskCount", ".", ".", "ServiceName", var.worker_service_name],
          [".", "RunningTaskCount", ".", ".", ".", "."],
          [".", "DesiredTaskCount", ".", ".", "ServiceName", var.embedder_service_name],
          [".", "RunningTaskCount", ".", ".", ".", "."],
        ]
      }
    },
    {
      type = "metric", x = 0, y = 42, width = 12, height = 6
      properties = {
        title   = "embedder CPU and memory"
        region  = local.region
        view    = "timeSeries"
        stat    = "Average"
        period  = 60
        metrics = [["AWS/ECS", "CPUUtilization", "ClusterName", var.cluster_name, "ServiceName", var.embedder_service_name], [".", "MemoryUtilization", ".", ".", ".", "."]]
      }
    },
  ]
}

resource "aws_cloudwatch_dashboard" "this" {
  dashboard_name = "${var.name_prefix}-overview"
  dashboard_body = jsonencode({ widgets = local.widgets })
}
