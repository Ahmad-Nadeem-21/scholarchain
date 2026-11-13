# Bounded pipeline state machine (Step Functions, STANDARD):
#
#   CreateCluster (EMR, transient)
#     -> RunSizes (Map over $.sizes, one at a time, SAME cluster: HadoopStep -> ErStep -> SparkStep)
#     -> TerminateCluster -> GraphLoad -> RunLoad -> VectorLoad -> Succeeded
#   The loaders run once, for the one size the approved input names (cost bound, Phase 15 D-01 M1).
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
#     "sizes": [ { "label": "10k",
#                  "hadoop": { "jar": "s3://.../job.jar", "mainClass": "...", "args": [ ... ] },
#                  "er":     { "args": [ "bash", "-c", "...", "_", ... ] },
#                  "spark":  { "args": [ "spark-submit", "--deploy-mode", "cluster", ... ] } }, ... ],
#     "graphRun": { "bucket": "<curated bucket>", "pointerKey": "graph/env=<env>/scope=<scope>/size=<loader size>/_pointers/scope=<scope>/snapshot=<snapshot>/attempt=<n>.json" },
#     "loaders": { "graph": { "environment": [ {"Name": "SCHOLARCHAIN_STORAGE_GRAPH_LOAD_...", "Value": "..."} ] } }
#   The loader commands are built by the state machine from the outputDir in the Spark run pointer.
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

  # EMR8-SPECIFIC: emr-spark-8.x takes Applications=[Spark] only; MapReduce (hadoop-mapred 3.4.x) comes
  # from the image. UNVERIFIED until the canary: that the Hadoop custom-JAR step runs without a
  # separate Hadoop application. 7.x keeps [Hadoop, Spark].
  is_emr8      = startswith(var.emr.release_label, "emr-spark-8.")
  applications = local.is_emr8 ? [{ Name = "Spark" }] : [{ Name = "Hadoop" }, { Name = "Spark" }]

  # Core and task nodes together are capped at (total ceiling - 1 primary).
  max_scalable_units = var.emr.max_total_instances - 1

  loader_names = ["graph", "run", "vector"]

  # Intrinsic that builds each loader's container command from the discovered run directory.
  loader_commands = {
    graph  = "States.Array('--output-root', $.graphRunRoot.root)"
    run    = "States.Array('--output-root', $.graphRunRoot.root, '--with-summary-texts')"
    vector = "States.Array('--output-root', $.graphRunRoot.root)"
  }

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
        # The run location is NOT an input: ReadRunPointer below reads the pointer that Spark wrote
        # for the loader size (the Spark run id depends on input content digests, so it is unknown
        # before the run) and BuildGraphRunRoot takes its outputDir as
        # $.graphRunRoot.root. Tuning goes in as environment variables (SCHOLARCHAIN_STORAGE_GRAPH_
        # LOAD_*, read by ConfigLoader), so the command stays a fixed-length array (ASL cannot
        # concatenate arrays).
        ContainerOverrides = [merge({
          Name        = var.loader_container_names[n]
          "Command.$" = local.loader_commands[n]
        }, n == "graph" ? { "Environment.$" = "$.loaders.graph.environment" } : {})]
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
            Applications = local.applications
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
          Next       = "RunSizes"
        }

        # One iteration per dataset size (M1), strictly in order (MaxConcurrency 1), all on the SAME
        # cluster: Hadoop -> entity resolution -> Spark. Any failure inside leaves the Map state and
        # is caught here, so the cluster is terminated. Each item of $.sizes is
        #   { "label": "10k", "hadoop": {jar, mainClass, args}, "er": {args}, "spark": {args} }.
        RunSizes = {
          Type           = "Map"
          MaxConcurrency = 1
          ItemsPath      = "$.sizes"
          TimeoutSeconds = var.sizes_timeout_seconds
          ItemSelector = {
            "ClusterId.$" = "$.cluster.ClusterId"
            "size.$"      = "$$.Map.Item.Value"
          }
          ItemProcessor = {
            ProcessorConfig = { Mode = "INLINE" }
            StartAt         = "HadoopStep"
            States = {
              # Custom-JAR step (Jar = the hadoop jar S3 URI, MainClass, Args). Valid on every EMR
              # release; EMR8-SPECIFIC in motive only: emr-spark-8.x ships hadoop-mapred in the image but
              # not the `hadoop-jar` command-runner form used on 7.x.
              HadoopStep = {
                Type           = "Task"
                Resource       = "arn:${local.partition}:states:::elasticmapreduce:addStep.sync"
                TimeoutSeconds = var.step_timeout_seconds
                Parameters = {
                  "ClusterId.$" = "$.ClusterId"
                  Step = {
                    "Name.$"        = "States.Format('hadoop-{}', $.size.label)"
                    ActionOnFailure = "CONTINUE"
                    HadoopJarStep = {
                      "Jar.$"       = "$.size.hadoop.jar"
                      "MainClass.$" = "$.size.hadoop.mainClass"
                      "Args.$"      = "$.size.hadoop.args"
                    }
                  }
                }
                ResultPath = "$.hadoopResult"
                Next       = "ErStep"
              }

              # Entity resolution on the primary node: command-runner.jar with the fixed wrapper
              # script (modules/emr/files/er-step.sh); the arguments come from the approved input.
              ErStep = {
                Type           = "Task"
                Resource       = "arn:${local.partition}:states:::elasticmapreduce:addStep.sync"
                TimeoutSeconds = var.step_timeout_seconds
                Parameters = {
                  "ClusterId.$" = "$.ClusterId"
                  Step = {
                    "Name.$"        = "States.Format('er-{}', $.size.label)"
                    ActionOnFailure = "CONTINUE"
                    HadoopJarStep = {
                      Jar      = "command-runner.jar"
                      "Args.$" = "$.size.er.args"
                    }
                  }
                }
                ResultPath = "$.erResult"
                Next       = "SparkStep"
              }

              SparkStep = {
                Type           = "Task"
                Resource       = "arn:${local.partition}:states:::elasticmapreduce:addStep.sync"
                TimeoutSeconds = var.step_timeout_seconds
                Parameters = {
                  "ClusterId.$" = "$.ClusterId"
                  Step = {
                    "Name.$"        = "States.Format('spark-{}', $.size.label)"
                    ActionOnFailure = "CONTINUE"
                    HadoopJarStep = {
                      Jar      = "command-runner.jar"
                      "Args.$" = "$.size.spark.args"
                    }
                  }
                }
                ResultPath = "$.sparkResult"
                End        = true
              }
            }
          }
          ResultPath = "$.sizeResults"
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
          Next           = "ReadRunPointer"
        }

        # Read the run pointer that the Spark job of the loader size wrote (writeRunPointer, spark-run-pointer-v1)
        # at a path fixed by the rendered settings: <outputRoot>/_pointers/scope=<scope>/snapshot=<snapshot>/
        # attempt=<attempt>.json. The Spark run id is a hash of the input contents, so the run directory is
        # only known from this pointer. One S3 GetObject (Step Functions AWS SDK integration; the body comes
        # back as a string), then a JSON parse; no compute. A missing pointer fails the pipeline after the
        # cluster was terminated. A rerun with the same snapshot and scope needs a new attempt.
        ReadRunPointer = {
          Type     = "Task"
          Resource = "arn:${local.partition}:states:::aws-sdk:s3:getObject"
          Parameters = {
            "Bucket.$" = "$.graphRun.bucket"
            "Key.$"    = "$.graphRun.pointerKey"
          }
          ResultPath = "$.graphRunPointerRaw"
          Catch      = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.error", Next = "FailNoRunPointer" }]
          Next       = "ParseRunPointer"
        }

        ParseRunPointer = {
          Type       = "Pass"
          Parameters = { "pointer.$" = "States.StringToJson($.graphRunPointerRaw.Body)" }
          ResultPath = "$.graphRunPointer"
          Next       = "RunPointerComplete"
        }

        RunPointerComplete = {
          Type = "Choice"
          Choices = [{
            And = [
              { Variable = "$.graphRunPointer.pointer.pointerVersion", StringEquals = "spark-run-pointer-v1" },
              {
                Or = [
                  { Variable = "$.graphRunPointer.pointer.status", StringEquals = "COMPLETE" },
                  { Variable = "$.graphRunPointer.pointer.status", StringEquals = "ALREADY_COMPLETE" },
                ]
              },
            ]
            Next = "BuildGraphRunRoot"
          }]
          Default = "FailRunNotComplete"
        }

        BuildGraphRunRoot = {
          Type       = "Pass"
          Parameters = { "root.$" = "$.graphRunPointer.pointer.outputDir" }
          ResultPath = "$.graphRunRoot"
          Next       = "GraphLoad"
        }

        FailNoRunPointer = {
          Type  = "Fail"
          Error = "NoRunPointer"
          Cause = "The Spark run pointer of the loader size could not be read (missing object, or no read access). The cluster was already terminated. See the Spark step log; a rerun of the same snapshot and scope needs a new attempt."
        }

        FailRunNotComplete = {
          Type  = "Fail"
          Error = "RunNotComplete"
          Cause = "The Spark run pointer is not a spark-run-pointer-v1 document with status COMPLETE or ALREADY_COMPLETE. The loaders were not started."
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

  # Tag-on-create: RunJobFlow carries the cluster tags and the scaling and auto-termination
  # policies, so the cluster does not carry its Environment tag yet when these are authorised.
  # Same environment condition, on the request tag instead of the resource tag.
  statement {
    sid    = "TagAndPolicyEmrClusterOnCreate"
    effect = "Allow"
    actions = [
      "elasticmapreduce:AddTags",
      "elasticmapreduce:PutManagedScalingPolicy",
      "elasticmapreduce:PutAutoTerminationPolicy",
    ]
    resources = ["arn:${local.partition}:elasticmapreduce:${var.region}:${local.account_id}:cluster/*"]
    condition {
      test     = "StringEquals"
      variable = "aws:RequestTag/Environment"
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

  # ReadRunPointer reads ONE kind of object: the Spark run pointers under
  # graph/env=<env>/<scope>/size=<label>/_pointers/. The objects are SSE-KMS with the environment key.
  statement {
    sid       = "ReadSparkRunPointers"
    effect    = "Allow"
    actions   = ["s3:GetObject"]
    resources = ["${var.curated_bucket_arn}/graph/env=${var.environment}/*/_pointers/*"]
  }

  statement {
    sid       = "DecryptSparkRunPointers"
    effect    = "Allow"
    actions   = ["kms:Decrypt"]
    resources = [var.kms_key_arn]
    # Only through S3 (the GetObject of ReadRunPointer), never a direct Decrypt call.
    condition {
      test     = "StringEquals"
      variable = "kms:ViaService"
      values   = ["s3.${var.region}.amazonaws.com"]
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
