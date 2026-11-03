# Bounded pipeline state machine (Step Functions, STANDARD):
#
#   CreateCluster (EMR, transient) -> HadoopStep -> SparkStep -> TerminateCluster
#     -> GraphLoad -> RunLoad -> VectorLoad -> Succeeded
#
# Any failure after the cluster exists goes through TerminateClusterAfterFailure and then Fails,
# so a failed run never leaves a billed cluster behind (the cluster also has an idle-timeout
# auto-termination policy and every task has a timeout). Loaders are one-off Fargate tasks of the
# three loader task definitions (contract C-7).
#
# The state machine holds NO secret and NO job-specific value. The execution input (built by the
# approved scripts/run-bounded-pipeline.sh, 12c) supplies:
#   {
#     "runId": "...",
#     "hadoop": { "args": [ "hadoop-jar", "s3://.../job.jar", ... ] },
#     "spark":  { "args": [ "spark-submit", "--deploy-mode", "cluster", ... ] },
#     "loaders": { "graph": { "command": [...] }, "run": { "command": [...] }, "vector": { "command": [...] } }
#   }
# The cluster is created, scaled (managed scaling, at most var.emr.max_total_instances in total),
# tagged and terminated entirely by this definition. No EventBridge rule is created by Terraform:
# Step Functions manages its own rules for the .sync integrations at run time.

terraform {
  required_version = ">= 1.10.0, < 2.0.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "6.71.0"
    }
  }
}

data "aws_caller_identity" "current" {}
data "aws_partition" "current" {}

locals {
  account_id = data.aws_caller_identity.current.account_id
  partition  = data.aws_partition.current.partition
  sm_name    = "${var.name_prefix}-pipeline"

  # Cluster tags: the provider default_tags do not reach RunJobFlow, so they are passed
  # explicitly. The EMR managed-policy tag is required by AmazonEMRServicePolicy_v2.
  cluster_tags = [
    for k in sort(keys(merge(var.required_tags, { "for-use-with-amazon-emr-managed-policies" = "true" }))) : {
      Key   = k
      Value = merge(var.required_tags, { "for-use-with-amazon-emr-managed-policies" = "true" })[k]
    }
  ]

  # Core and task nodes together are capped at (total ceiling - 1 primary).
  max_scalable_units = var.emr.max_total_instances - 1

  loader_names = ["graph", "run", "vector"]

  loader_state = { for n in local.loader_names : n => {
    Type           = "Task"
    Resource       = "arn:${local.partition}:states:::ecs:runTask.sync"
    TimeoutSeconds = var.loader_timeout_seconds
    Parameters = {
      LaunchType     = "FARGATE"
      Cluster        = var.ecs_cluster_arn
      TaskDefinition = var.loader_task_definition_arns[n]
      NetworkConfiguration = {
        AwsvpcConfiguration = {
          Subnets        = var.subnet_ids
          SecurityGroups = [var.loader_security_group_id]
          AssignPublicIp = "DISABLED"
        }
      }
      Overrides = {
        ContainerOverrides = [{
          Name        = var.loader_container_names[n]
          "Command.$" = "$.loaders.${n}.command"
        }]
      }
    }
    ResultPath = "$.${n}LoaderResult"
    Catch      = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.error", Next = "FailPipeline" }]
  } }

  definition = {
    Comment = "ScholarChain bounded pipeline (${var.name_prefix}): transient EMR then the three loaders"
    StartAt = "CreateCluster"
    States = merge(
      {
        CreateCluster = {
          Type           = "Task"
          Resource       = "arn:${local.partition}:states:::elasticmapreduce:createCluster.sync"
          TimeoutSeconds = var.cluster_start_timeout_seconds
          Parameters = {
            Name         = "${var.name_prefix}-pipeline"
            ReleaseLabel = var.emr.release_label
            Applications = [{ Name = "Hadoop" }, { Name = "Spark" }]
            ServiceRole  = var.emr.service_role_name
            JobFlowRole  = var.emr.instance_profile_name
            LogUri       = var.emr.log_uri
            Tags         = local.cluster_tags

            SecurityConfiguration = var.emr.security_configuration_name
            VisibleToAllUsers     = false
            StepConcurrencyLevel  = 1

            BootstrapActions = [{
              Name                  = "scholarchain-bootstrap"
              ScriptBootstrapAction = { Path = var.emr.bootstrap_script_uri }
            }]

            Instances = {
              Ec2SubnetId                   = var.emr_subnet_id
              EmrManagedMasterSecurityGroup = var.emr_master_security_group_id
              EmrManagedSlaveSecurityGroup  = var.emr_core_security_group_id
              ServiceAccessSecurityGroup    = var.emr_service_security_group_id
              KeepJobFlowAliveWhenNoSteps   = true
              TerminationProtected          = false
              InstanceGroups = [
                {
                  Name          = "primary"
                  InstanceRole  = "MASTER"
                  Market        = "ON_DEMAND"
                  InstanceType  = var.emr.instance_type
                  InstanceCount = 1
                },
                {
                  Name          = "core"
                  InstanceRole  = "CORE"
                  Market        = "ON_DEMAND"
                  InstanceType  = var.emr.instance_type
                  InstanceCount = var.emr.core_instance_count
                },
              ]
            }

            ManagedScalingPolicy = {
              ComputeLimits = {
                UnitType                     = "Instances"
                MinimumCapacityUnits         = var.emr.core_instance_count
                MaximumCapacityUnits         = local.max_scalable_units
                MaximumOnDemandCapacityUnits = local.max_scalable_units
                MaximumCoreCapacityUnits     = local.max_scalable_units
              }
            }

            AutoTerminationPolicy = { IdleTimeout = var.emr.idle_timeout_seconds }
          }
          ResultPath = "$.cluster"
          Catch      = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.error", Next = "FailPipeline" }]
          Next       = "HadoopStep"
        }

        HadoopStep = {
          Type           = "Task"
          Resource       = "arn:${local.partition}:states:::elasticmapreduce:addStep.sync"
          TimeoutSeconds = var.step_timeout_seconds
          Parameters = {
            "ClusterId.$" = "$.cluster.ClusterId"
            Step = {
              Name            = "hadoop"
              ActionOnFailure = "CONTINUE"
              HadoopJarStep = {
                Jar      = "command-runner.jar"
                "Args.$" = "$.hadoop.args"
              }
            }
          }
          ResultPath = "$.hadoopResult"
          Catch      = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.error", Next = "TerminateClusterAfterFailure" }]
          Next       = "SparkStep"
        }

        SparkStep = {
          Type           = "Task"
          Resource       = "arn:${local.partition}:states:::elasticmapreduce:addStep.sync"
          TimeoutSeconds = var.step_timeout_seconds
          Parameters = {
            "ClusterId.$" = "$.cluster.ClusterId"
            Step = {
              Name            = "spark"
              ActionOnFailure = "CONTINUE"
              HadoopJarStep = {
                Jar      = "command-runner.jar"
                "Args.$" = "$.spark.args"
              }
            }
          }
          ResultPath = "$.sparkResult"
          Catch      = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.error", Next = "TerminateClusterAfterFailure" }]
          Next       = "TerminateCluster"
        }

        TerminateCluster = {
          Type           = "Task"
          Resource       = "arn:${local.partition}:states:::elasticmapreduce:terminateCluster.sync"
          TimeoutSeconds = var.terminate_timeout_seconds
          Parameters     = { "ClusterId.$" = "$.cluster.ClusterId" }
          ResultPath     = "$.terminateResult"
          Catch          = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.error", Next = "FailPipeline" }]
          Next           = "GraphLoad"
        }

        TerminateClusterAfterFailure = {
          Type           = "Task"
          Resource       = "arn:${local.partition}:states:::elasticmapreduce:terminateCluster.sync"
          TimeoutSeconds = var.terminate_timeout_seconds
          Parameters     = { "ClusterId.$" = "$.cluster.ClusterId" }
          ResultPath     = "$.terminateAfterFailureResult"
          Catch          = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.terminateError", Next = "FailPipeline" }]
          Next           = "FailPipeline"
        }

        GraphLoad  = merge(local.loader_state["graph"], { Next = "RunLoad" })
        RunLoad    = merge(local.loader_state["run"], { Next = "VectorLoad" })
        VectorLoad = merge(local.loader_state["vector"], { Next = "Succeeded" })

        Succeeded = { Type = "Succeed" }

        FailPipeline = {
          Type  = "Fail"
          Error = "ScholarChainPipelineFailed"
          Cause = "A pipeline stage failed; see the execution history. Any EMR cluster was terminated."
        }
      }
    )
  }
}

# ---------------------------------------------------------------------------------------------
# Step Functions execution role. No Delete* data action; EMR and ECS actions are limited to this
# environment's resources by tag, ARN or condition.
# ---------------------------------------------------------------------------------------------

data "aws_iam_policy_document" "assume" {
  statement {
    sid     = "StatesAssume"
    effect  = "Allow"
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["states.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [local.account_id]
    }
    condition {
      test     = "ArnLike"
      variable = "aws:SourceArn"
      values   = ["arn:${local.partition}:states:${var.region}:${local.account_id}:stateMachine:${local.sm_name}"]
    }
  }
}

data "aws_iam_policy_document" "run" {
  statement {
    sid       = "LaunchTaggedEmrCluster"
    effect    = "Allow"
    actions   = ["elasticmapreduce:RunJobFlow"]
    resources = ["*"]
    condition {
      test     = "StringEquals"
      variable = "aws:RequestTag/Environment"
      values   = [var.environment]
    }
  }

  statement {
    sid    = "ManageTaggedEmrCluster"
    effect = "Allow"
    actions = [
      "elasticmapreduce:DescribeCluster",
      "elasticmapreduce:ListSteps",
      "elasticmapreduce:DescribeStep",
      "elasticmapreduce:AddJobFlowSteps",
      "elasticmapreduce:CancelSteps",
      "elasticmapreduce:TerminateJobFlows",
      "elasticmapreduce:AddTags",
      "elasticmapreduce:PutManagedScalingPolicy",
      "elasticmapreduce:PutAutoTerminationPolicy", # RunJobFlow carries AutoTerminationPolicy (12b review Q4, defensive)
    ]
    resources = ["arn:${local.partition}:elasticmapreduce:${var.region}:${local.account_id}:cluster/*"]
    condition {
      test     = "StringEquals"
      variable = "aws:ResourceTag/Environment"
      values   = [var.environment]
    }
  }

  statement {
    sid       = "PassEmrRoles"
    effect    = "Allow"
    actions   = ["iam:PassRole"]
    resources = [var.emr.service_role_arn, var.emr.ec2_role_arn]
    condition {
      test     = "StringEquals"
      variable = "iam:PassedToService"
      values   = ["elasticmapreduce.amazonaws.com", "ec2.amazonaws.com"]
    }
  }

  statement {
    sid       = "RunLoaderTasks"
    effect    = "Allow"
    actions   = ["ecs:RunTask"]
    resources = [for f in values(var.loader_task_definition_families) : "arn:${local.partition}:ecs:${var.region}:${local.account_id}:task-definition/${f}:*"]
    condition {
      test     = "ArnEquals"
      variable = "ecs:cluster"
      values   = [var.ecs_cluster_arn]
    }
  }

  statement {
    sid       = "StopAndDescribeLoaderTasks"
    effect    = "Allow"
    actions   = ["ecs:StopTask", "ecs:DescribeTasks"]
    resources = ["arn:${local.partition}:ecs:${var.region}:${local.account_id}:task/${var.ecs_cluster_name}/*"]
  }

  statement {
    sid       = "PassLoaderRolesToEcs"
    effect    = "Allow"
    actions   = ["iam:PassRole"]
    resources = concat([var.execution_role_arn], values(var.loader_role_arns))
    condition {
      test     = "StringEquals"
      variable = "iam:PassedToService"
      values   = ["ecs-tasks.amazonaws.com"]
    }
  }

  # Managed EventBridge rules that Step Functions creates for the .sync integrations.
  statement {
    sid     = "SyncIntegrationRules"
    effect  = "Allow"
    actions = ["events:PutTargets", "events:PutRule", "events:DescribeRule"]
    resources = [
      "arn:${local.partition}:events:${var.region}:${local.account_id}:rule/StepFunctionsGetEventsForEMR*",
      "arn:${local.partition}:events:${var.region}:${local.account_id}:rule/StepFunctionsGetEventsForECSTaskRule",
    ]
  }

  # Execution logging (these log-delivery actions do not support resource-level permissions).
  statement {
    sid    = "DeliverExecutionLogs"
    effect = "Allow"
    actions = [
      "logs:CreateLogDelivery",
      "logs:GetLogDelivery",
      "logs:UpdateLogDelivery",
      "logs:DeleteLogDelivery",
      "logs:ListLogDeliveries",
      "logs:PutResourcePolicy",
      "logs:DescribeResourcePolicies",
      "logs:DescribeLogGroups",
    ]
    resources = ["*"]
  }
}

resource "aws_iam_role" "this" {
  name                 = "${var.name_prefix}-pipeline-states"
  description          = "Bounded pipeline state machine: transient EMR cluster and loader tasks"
  assume_role_policy   = data.aws_iam_policy_document.assume.json
  permissions_boundary = var.permissions_boundary_arn
}

resource "aws_iam_role_policy" "this" {
  name   = "run-bounded-pipeline"
  role   = aws_iam_role.this.id
  policy = data.aws_iam_policy_document.run.json
}

resource "aws_sfn_state_machine" "this" {
  #checkov:skip=CKV_AWS_284: X-Ray tracing is not enabled; execution data is not logged and the definition holds no secret, and X-Ray adds cost
  #checkov:skip=CKV_AWS_285: logging is enabled at ERROR level only (execution data excluded); ALL would copy run inputs into logs
  name     = local.sm_name
  role_arn = aws_iam_role.this.arn
  type     = "STANDARD"

  definition = jsonencode(local.definition)

  logging_configuration {
    log_destination        = "${var.log_group_arn}:*"
    include_execution_data = false
    level                  = "ERROR"
  }

  tracing_configuration {
    enabled = false
  }
}
