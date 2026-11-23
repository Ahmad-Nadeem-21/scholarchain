# Bounded pipeline state machine (Step Functions, STANDARD), TWO EMR clusters in one execution
# (Phase 15 D-03 item 11):
#
#   CreateClusterH  (emr-7.x: Hadoop)
#     -> RunHadoopSizes (Map over $.sizes, one at a time, SAME cluster: HadoopStep -> ErStep)
#     -> TerminateClusterH
#     -> CreateClusterS  (emr-spark-8.x: Spark 4)
#     -> RunSparkSizes (Map over $.sizes, one at a time, SAME cluster: SparkStep)
#     -> TerminateClusterS -> ReadRunPointer -> GraphLoad -> RunLoad -> VectorLoadChoice
#        -> VectorLoad (or VectorLoadPriority, with an allowlist of keys) -> Succeeded
#   The loaders run once, for the one size the approved input names (cost bound, Phase 15 D-01 M1).
#   "phase" in the input splits this in two human-started executions: "emr" ends after TerminateClusterS
#   (EmrPhaseDone), "loaders" starts at ReadRunPointer, "all" runs both. Any other or absent phase goes to
#   FailBadPhase and nothing starts (see RoutePhase).
#
# Every size goes through cluster H first, then every size through cluster S, so each cluster starts
# once. Cluster H is gone before Spark starts: every Hadoop and ER output is an s3:// URI, never HDFS.
# The two clusters never run together, so the 5-instance / 20-vCPU ceiling holds at any moment.
#
# What is guaranteed. A failure or timeout inside a size loop (after the cluster exists and its
# ClusterId is in the state) goes through TerminateClusterHAfterFailure or TerminateClusterSAfterFailure
# (that cluster only; the other one is already terminated or not yet created), each terminate task with
# a bounded Retry, and then Fails. NOT covered by the state machine: a createCluster.sync timeout or
# failure gives no ClusterId in the state, so nothing is terminated from here; and a terminate task that
# still fails after its retries ends in FailPipeline with the cluster possibly running. For those two
# cases the safety nets are the idle-timeout auto-termination policy of each cluster (var.emr.
# idle_timeout_seconds) and the cleanup running-work gate (scripts/cleanup.sh), which lists any
# scholarchain-<env>-* cluster still active. Every task has a timeout. Loaders are one-off Fargate
# tasks of the three loader task definitions (contract C-7).
#
# The state machine holds NO secret and NO job-specific value. The execution input (built by the
# approved scripts/run-bounded-pipeline.sh, 12c) supplies:
#   {
#     "runId": "...",
#     "sizes": [ { "label": "10k",
#                  "hadoop": { "jar": "s3://.../job.jar", "args": [ ... ] },   (no mainClass: the jar manifest names it)   (cluster H)
#                  "er":     { "args": [ "bash", "-c", "...", "_", ... ] },                         (cluster H)
#                  "spark":  { "args": [ "spark-submit", "--deploy-mode", "cluster", ... ] } }, ... ],  (cluster S)
#     "graphRun": { "bucket": "<curated bucket>", "pointerKey": "graph/env=<env>/scope=<scope>/size=<loader size>/_pointers/scope=<scope>/snapshot=<snapshot>/attempt=<n>.json" },
#     "loaders": { "graph": { "environment": [ {"Name": "SCHOLARCHAIN_STORAGE_GRAPH_LOAD_...", "Value": "..."} ] },
#                  "vector": { "onlyKeysUri": "s3://<curated>/graph/env=<env>/scope=<scope>/.../keys.txt" } }   (vector is optional)
#   The loader commands are built by the state machine from the outputDir in the Spark run pointer.
#   }
# Each cluster is created, scaled (managed scaling, at most var.emr.max_total_instances in total),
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

  # Cluster names, the handle scripts/cleanup.sh and the running-work check use to find them (the
  # cluster Environment tag is the other one): <name_prefix>-pipeline-h and <name_prefix>-pipeline-s.
  cluster_name_h = "${var.name_prefix}-pipeline-h"
  cluster_name_s = "${var.name_prefix}-pipeline-s"

  # Core and task nodes together are capped at (total ceiling - 1 primary).
  max_scalable_units = var.emr.max_total_instances - 1

  # Cluster H: Applications=[Hadoop] (no Spark is needed for MapReduce and the ER step). An optional
  # JAVA_HOME for the MapReduce JVMs (empty = the EMR 7.14 default, Java 17; build-engineer confirmed
  # the Hadoop and ER jars are Java 17 bytecode, so it stays empty).
  hadoop_configurations = var.emr_hadoop.java_home == "" ? {} : {
    Configurations = [{
      Classification = "hadoop-env"
      Configurations = [{
        Classification = "export"
        Properties     = { JAVA_HOME = var.emr_hadoop.java_home }
      }]
    }]
  }

  # EMR8-SPECIFIC: emr-spark-8.x takes Applications=[Spark] only (no Hadoop application exists on it;
  # the Spark job reads and writes s3:// and checkpoints to s3://, so no HDFS is needed). UNVERIFIED
  # until the canary: that a Spark-only 8.x cluster runs spark-submit through command-runner.jar.
  cluster_h = {
    Name         = local.cluster_name_h
    ReleaseLabel = var.emr_hadoop.release_label
    Applications = [{ Name = "Hadoop" }]
    JobFlowRole  = var.emr_hadoop.instance_profile_name
    SecurityCfg  = var.emr_hadoop.security_configuration_name
    CoreCount    = var.emr_hadoop.core_instance_count
  }
  cluster_s = {
    Name         = local.cluster_name_s
    ReleaseLabel = var.emr_spark.release_label
    Applications = [{ Name = "Spark" }]
    JobFlowRole  = var.emr_spark.instance_profile_name
    SecurityCfg  = var.emr_spark.security_configuration_name
    CoreCount    = var.emr_spark.core_instance_count
  }

  # One RunJobFlow parameter block per cluster; only the pieces above differ.
  create_cluster = { for k, c in { h = local.cluster_h, s = local.cluster_s } : k => merge(
    {
      Name         = c.Name
      ReleaseLabel = c.ReleaseLabel
      Applications = c.Applications
      ServiceRole  = var.emr.service_role_name
      JobFlowRole  = c.JobFlowRole
      LogUri       = var.emr.log_uri
      Tags         = local.cluster_tags

      SecurityConfiguration = c.SecurityCfg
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
            InstanceCount = c.CoreCount
          },
        ]
      }

      ManagedScalingPolicy = {
        ComputeLimits = {
          UnitType                     = "Instances"
          MinimumCapacityUnits         = c.CoreCount
          MaximumCapacityUnits         = local.max_scalable_units
          MaximumOnDemandCapacityUnits = local.max_scalable_units
          MaximumCoreCapacityUnits     = local.max_scalable_units
        }
      }

      # Idle auto-termination on BOTH clusters.
      AutoTerminationPolicy = { IdleTimeout = var.emr.idle_timeout_seconds }
    },
    k == "h" ? local.hadoop_configurations : {}
  ) }

  loader_names = ["graph", "run", "vector"]

  # Intrinsic that builds each loader's container command from the discovered run directory.
  # The vector loader (Phase 15 D-07 items 4 and 15, storage report 66) is rate limited and holds out about
  # 1/vector_holdout_modulus of the summaries for experiment C. The numbers are Terraform variables (string
  # literals in the intrinsic: ECS command items are strings). With an allowlist the human uploaded
  # (execution input loaders.vector.onlyKeysUri) the VectorLoadPriority state adds --only-keys-file.
  vector_base_args = "'--output-root', $.graphRunRoot.root, '--max-requests-per-minute', '${var.vector_max_requests_per_minute}', '--holdout-modulus', '${var.vector_holdout_modulus}'"
  loader_commands = {
    graph  = "States.Array('--output-root', $.graphRunRoot.root)"
    run    = "States.Array('--output-root', $.graphRunRoot.root, '--with-summary-texts')"
    vector = "States.Array(${local.vector_base_args})"
  }
  vector_priority_command = "States.Array(${local.vector_base_args}, '--only-keys-file', $.loaders.vector.onlyKeysUri)"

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

  # A Map state runs inline steps once per item of $.sizes, strictly in order, on one cluster. Any
  # failure inside leaves the Map and is caught by the caller, which terminates that cluster.
  # Cluster H: Hadoop (custom JAR, native on emr-7.x) then entity resolution on the primary node
  # (command-runner.jar with the fixed wrapper script modules/emr/files/er-step.sh; it reads the
  # Hadoop outputs from s3:// and writes decisions.jsonl to s3://).
  size_map_hadoop = {
    Type           = "Map"
    MaxConcurrency = 1
    # Canary rule: the first failed size fails the Map at once (no later size is started), and the
    # Catch of the caller terminates that cluster. That is the INLINE Map default ("the failure of any iteration causes
    # the Map state to fail", Step Functions guide, Inline Map state). ToleratedFailureCount is a DISTRIBUTED-mode
    # field and is not allowed here (infra-a12 review 08).
    ItemsPath = "$.sizes"
    ItemSelector = {
      "ClusterId.$" = "$.clusterH.ClusterId"
      "size.$"      = "$$.Map.Item.Value"
    }
    ResultPath = "$.hadoopSizeResults"
    ItemProcessor = {
      ProcessorConfig = { Mode = "INLINE" }
      StartAt         = "HadoopStep"
      States = {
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
                # NO MainClass (S2 incident 2026-11-21): the Hadoop job jar declares Main-Class in its manifest
                # (sbt-assembly writes it, the module has exactly one main). `hadoop jar` then runs the manifest
                # class and passes EVERY remaining argument, a MainClass here included, to it as argv[0]: HadoopPipeline
                # read "scholarchain.hadoop.HadoopPipeline" and the -D options as stage names.
                "Jar.$"  = "$.size.hadoop.jar"
                "Args.$" = "$.size.hadoop.args"
              }
            }
          }
          ResultPath = "$.hadoopResult"
          Next       = "ErStep"
        }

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
          End        = true
        }
      }
    }
  }

  # Cluster S (EMR8-SPECIFIC release): spark-submit through command-runner.jar.
  size_map_spark = {
    Type           = "Map"
    MaxConcurrency = 1
    # Canary rule: the first failed size fails the Map at once (no later size is started), and the
    # Catch of the caller terminates that cluster. That is the INLINE Map default ("the failure of any iteration causes
    # the Map state to fail", Step Functions guide, Inline Map state). ToleratedFailureCount is a DISTRIBUTED-mode
    # field and is not allowed here (infra-a12 review 08).
    ItemsPath = "$.sizes"
    ItemSelector = {
      "ClusterId.$" = "$.clusterS.ClusterId"
      "size.$"      = "$$.Map.Item.Value"
    }
    ResultPath = "$.sparkSizeResults"
    ItemProcessor = {
      ProcessorConfig = { Mode = "INLINE" }
      StartAt         = "SparkStep"
      States = {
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
  }

  # Whole-execution bound (infra-a12, S1 incident: ASL does not allow TimeoutSeconds on a Map state, so the former
  # per-Map bound sizes_timeout_seconds was refused by CreateStateMachine). The bound that IS supported is the top-level
  # TimeoutSeconds of the definition: the worst case of the single "all" execution, i.e. both clusters created,
  # both size loops at sizes_timeout_seconds, both terminated, and the three loaders at loader_timeout_seconds. The
  # tighter, per-step bounds stay on the Task states (step_timeout_seconds on every EMR step, loader_timeout_seconds
  # on every loader, cluster_start/terminate on the cluster tasks) and, unlike this one, they run the Catch that
  # terminates the cluster. WHEN THIS FIRES the execution is TIMED_OUT at once and no Catch runs: any cluster still
  # up is ended by its idle auto-termination and the cleanup running-work gate, so keep it a backstop above the
  # sum of the step bounds, never the primary limit.
  execution_timeout_worst_case_seconds = 2 * var.cluster_start_timeout_seconds + 2 * var.sizes_timeout_seconds + 2 * var.terminate_timeout_seconds + 3 * var.loader_timeout_seconds
  # Never longer than the session wall-clock limit (Phase 15 D-01: S1 6 h, A-3 session plans): a runaway execution is
  # stopped at the limit instead of running into the next hours of cluster billing.
  execution_timeout_seconds = min(local.execution_timeout_worst_case_seconds, var.session_wall_clock_seconds)

  definition = {
    Comment        = "ScholarChain bounded pipeline (${var.name_prefix}): transient EMR cluster H (Hadoop + ER), then cluster S (Spark), then the three loaders"
    StartAt        = "RoutePhase"
    TimeoutSeconds = local.execution_timeout_seconds
    States = merge(
      {
        # Phase routing (Phase 15 D-03, stop-rule mechanism). The execution input carries "phase":
        #   "emr"     clusters H and S only; the execution ends at EmrPhaseDone (no loaders);
        #   "loaders" the loaders only: ReadRunPointer first, which refuses (NoRunPointer or
        #             RunNotComplete) when the EMR phase did not leave a COMPLETE run pointer;
        #   "all"     the single-execution path, EMR phase then loaders.
        #   other or absent: FailBadPhase, nothing starts.
        # The human starts the "loaders" execution after reading the EMR-phase cost, and chooses the
        # graph load scope (full or reduced) in that second input (scripts/run-bounded-pipeline.sh).
        RoutePhase = {
          Type = "Choice"
          Choices = [
            {
              And = [
                { Variable = "$.phase", IsPresent = true },
                { Variable = "$.phase", StringEquals = "loaders" },
              ]
              Next = "ReadRunPointer"
            },
            {
              And = [
                { Variable = "$.phase", IsPresent = true },
                { Variable = "$.phase", StringEquals = "emr" },
              ]
              Next = "SizesPresent"
            },
            {
              And = [
                { Variable = "$.phase", IsPresent = true },
                { Variable = "$.phase", StringEquals = "all" },
              ]
              Next = "SizesPresent"
            },
          ]
          Default = "FailBadPhase"
        }

        # Size guard (infra-a12 review 08): ASL has no TimeoutSeconds on a Map, and nothing else capped the number of sizes
        # the loops walk. At most var.max_sizes sizes are accepted before any cluster is created
        # (var.max_sizes x 2 steps x step_timeout_seconds is the worst case of one size loop; the top-level
        # TimeoutSeconds stays the backstop). States.ArrayLength fails with States.Runtime on a non-array: the approved
        # script always sends an array, and a missing "sizes" is refused here first.
        SizesPresent = {
          Type    = "Choice"
          Choices = [{ Variable = "$.sizes", IsPresent = true, Next = "CountSizes" }]
          Default = "FailBadSizes"
        }

        CountSizes = {
          Type       = "Pass"
          Parameters = { "count.$" = "States.ArrayLength($.sizes)" }
          ResultPath = "$.sizeCheck"
          Next       = "CheckSizeCount"
        }

        CheckSizeCount = {
          Type = "Choice"
          Choices = [
            { Variable = "$.sizeCheck.count", NumericLessThan = 1, Next = "FailBadSizes" },
            { Variable = "$.sizeCheck.count", NumericGreaterThan = var.max_sizes, Next = "FailTooManySizes" },
          ]
          Default = "CreateClusterH"
        }

        FailBadSizes = {
          Type  = "Fail"
          Error = "BadSizes"
          Cause = "The execution input has no sizes array. Nothing was started."
        }

        FailTooManySizes = {
          Type  = "Fail"
          Error = "TooManySizes"
          Cause = "The execution input names more sizes than the approved maximum (var.max_sizes of the pipeline module). Nothing was started."
        }

        FailBadPhase = {
          Type  = "Fail"
          Error = "BadPhase"
          Cause = "The execution input has no phase, or a phase other than emr, loaders or all. Nothing was started."
        }

        CreateClusterH = {
          Type           = "Task"
          Resource       = "arn:${local.partition}:states:::elasticmapreduce:createCluster.sync"
          TimeoutSeconds = var.cluster_start_timeout_seconds
          Parameters     = local.create_cluster["h"]
          ResultPath     = "$.clusterH"
          Catch          = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.error", Next = "FailPipeline" }]
          Next           = "RunHadoopSizes"
        }

        # Hadoop -> ER for every size, in order, on cluster H. Each item of $.sizes is
        #   { "label": "10k", "hadoop": {jar, args}, "er": {args}, "spark": {args} };
        # cluster H reads "hadoop" and "er" only.
        RunHadoopSizes = merge(local.size_map_hadoop, {
          Catch = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.error", Next = "TerminateClusterHAfterFailure" }]
          Next  = "TerminateClusterH"
        })

        TerminateClusterH = {
          Type           = "Task"
          Resource       = "arn:${local.partition}:states:::elasticmapreduce:terminateCluster.sync"
          TimeoutSeconds = var.terminate_timeout_seconds
          Parameters     = { "ClusterId.$" = "$.clusterH.ClusterId" }
          ResultPath     = "$.terminateHResult"
          Retry          = [{ ErrorEquals = ["States.ALL"], IntervalSeconds = 30, MaxAttempts = 2, BackoffRate = 2 }]
          Catch          = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.error", Next = "FailPipeline" }]
          Next           = "CreateClusterS"
        }

        # EMR8-SPECIFIC cluster. Cluster H is already terminated here, so at most one cluster exists.
        CreateClusterS = {
          Type           = "Task"
          Resource       = "arn:${local.partition}:states:::elasticmapreduce:createCluster.sync"
          TimeoutSeconds = var.cluster_start_timeout_seconds
          Parameters     = local.create_cluster["s"]
          ResultPath     = "$.clusterS"
          Catch          = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.error", Next = "FailPipeline" }]
          Next           = "RunSparkSizes"
        }

        # Spark for every size, in order, on cluster S; it reads "spark" of each item.
        RunSparkSizes = merge(local.size_map_spark, {
          Catch = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.error", Next = "TerminateClusterSAfterFailure" }]
          Next  = "TerminateClusterS"
        })

        TerminateClusterS = {
          Type           = "Task"
          Resource       = "arn:${local.partition}:states:::elasticmapreduce:terminateCluster.sync"
          TimeoutSeconds = var.terminate_timeout_seconds
          Parameters     = { "ClusterId.$" = "$.clusterS.ClusterId" }
          ResultPath     = "$.terminateSResult"
          Retry          = [{ ErrorEquals = ["States.ALL"], IntervalSeconds = 30, MaxAttempts = 2, BackoffRate = 2 }]
          Catch          = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.error", Next = "FailPipeline" }]
          Next           = "AfterEmrPhase"
        }

        AfterEmrPhase = {
          Type = "Choice"
          Choices = [
            {
              And = [
                { Variable = "$.phase", IsPresent = true },
                { Variable = "$.phase", StringEquals = "emr" },
              ]
              Next = "EmrPhaseDone"
            },
            {
              And = [
                { Variable = "$.phase", IsPresent = true },
                { Variable = "$.phase", StringEquals = "all" },
              ]
              Next = "ReadRunPointer"
            },
          ]
          Default = "FailBadPhase"
        }

        # The EMR phase ended: both clusters are terminated and every size ran. The loaders have NOT
        # run; the human starts them with a "loaders" execution.
        EmrPhaseDone = { Type = "Succeed" }

        # Read the run pointer that the Spark job of the loader size wrote (writeRunPointer, spark-run-pointer-v1)
        # at a path fixed by the rendered settings: <outputRoot>/_pointers/scope=<scope>/snapshot=<snapshot>/
        # attempt=<attempt>.json. The Spark run id is a hash of the input contents, so the run directory is
        # only known from this pointer. One S3 GetObject (Step Functions AWS SDK integration; the body comes
        # back as a string), then a JSON parse; no compute. A missing pointer fails the pipeline after both
        # clusters were terminated. A rerun with the same snapshot and scope needs a new attempt.
        ReadRunPointer = {
          Type     = "Task"
          Resource = "arn:${local.partition}:states:::aws-sdk:s3:getObject"
          # A single small S3 GetObject: bounded so that no Task of the machine runs unbounded (infra-a12).
          TimeoutSeconds = var.read_pointer_timeout_seconds
          Parameters = {
            "Bucket.$" = "$.graphRun.bucket"
            "Key.$"    = "$.graphRun.pointerKey"
          }
          ResultPath = "$.graphRunPointerRaw"
          Catch      = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.error", Next = "FailNoRunPointer" }]
          Next       = "RunPointerBodyPresent"
        }

        # Review minor 1: a pointer response without a string Body must reach FailRunNotComplete with a
        # clear cause, not a States.Runtime error from the JSON path below (which cannot be caught).
        RunPointerBodyPresent = {
          Type = "Choice"
          Choices = [{
            And = [
              { Variable = "$.graphRunPointerRaw.Body", IsPresent = true },
              { Variable = "$.graphRunPointerRaw.Body", IsString = true },
            ]
            Next = "ParseRunPointer"
          }]
          Default = "FailRunNotComplete"
        }

        # A Pass state cannot carry a Catch, so the parse runs in a one-branch Parallel state. A body
        # that is not valid JSON fails the branch (States.IntrinsicFailure, UNVERIFIED that the
        # service reports it as a catchable error; States.Runtime would not be) and the Catch routes
        # to FailRunNotComplete.
        ParseRunPointer = {
          Type = "Parallel"
          Branches = [{
            StartAt = "ParseBody"
            States = {
              ParseBody = {
                Type       = "Pass"
                Parameters = { "pointer.$" = "States.StringToJson($.graphRunPointerRaw.Body)" }
                End        = true
              }
            }
          }]
          ResultSelector = { "pointer.$" = "$[0].pointer" }
          ResultPath     = "$.graphRunPointer"
          Catch          = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.error", Next = "FailRunNotComplete" }]
          Next           = "RunPointerComplete"
        }

        # IsPresent / IsString guards (review minor 1): an object without these fields, or with a
        # non-string value, takes the Default branch instead of failing the Choice evaluation.
        RunPointerComplete = {
          Type = "Choice"
          Choices = [{
            And = [
              { Variable = "$.graphRunPointer.pointer", IsPresent = true },
              { Variable = "$.graphRunPointer.pointer.pointerVersion", IsPresent = true },
              { Variable = "$.graphRunPointer.pointer.pointerVersion", IsString = true },
              { Variable = "$.graphRunPointer.pointer.pointerVersion", StringEquals = "spark-run-pointer-v1" },
              { Variable = "$.graphRunPointer.pointer.status", IsPresent = true },
              { Variable = "$.graphRunPointer.pointer.status", IsString = true },
              {
                Or = [
                  { Variable = "$.graphRunPointer.pointer.status", StringEquals = "COMPLETE" },
                  { Variable = "$.graphRunPointer.pointer.status", StringEquals = "ALREADY_COMPLETE" },
                ]
              },
              { Variable = "$.graphRunPointer.pointer.outputDir", IsPresent = true },
              { Variable = "$.graphRunPointer.pointer.outputDir", IsString = true },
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
          Cause = "The Spark run pointer of the loader size could not be read (missing object, or no read access). Both EMR clusters were already terminated. See the Spark step log; a rerun of the same snapshot and scope needs a new attempt."
        }

        FailRunNotComplete = {
          Type  = "Fail"
          Error = "RunNotComplete"
          Cause = "The Spark run pointer could not be parsed, or is not a spark-run-pointer-v1 document with status COMPLETE or ALREADY_COMPLETE and a string outputDir. The loaders were not started."
        }

        # Failure inside a Map terminates THAT cluster; the other one is already gone (H) or not yet created (S).
        TerminateClusterHAfterFailure = {
          Type           = "Task"
          Resource       = "arn:${local.partition}:states:::elasticmapreduce:terminateCluster.sync"
          TimeoutSeconds = var.terminate_timeout_seconds
          Parameters     = { "ClusterId.$" = "$.clusterH.ClusterId" }
          ResultPath     = "$.terminateAfterFailureResult"
          Retry          = [{ ErrorEquals = ["States.ALL"], IntervalSeconds = 30, MaxAttempts = 2, BackoffRate = 2 }]
          Catch          = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.terminateError", Next = "FailPipeline" }]
          Next           = "FailPipeline"
        }

        TerminateClusterSAfterFailure = {
          Type           = "Task"
          Resource       = "arn:${local.partition}:states:::elasticmapreduce:terminateCluster.sync"
          TimeoutSeconds = var.terminate_timeout_seconds
          Parameters     = { "ClusterId.$" = "$.clusterS.ClusterId" }
          ResultPath     = "$.terminateAfterFailureResult"
          Retry          = [{ ErrorEquals = ["States.ALL"], IntervalSeconds = 30, MaxAttempts = 2, BackoffRate = 2 }]
          Catch          = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.terminateError", Next = "FailPipeline" }]
          Next           = "FailPipeline"
        }

        GraphLoad = merge(local.loader_state["graph"], { Next = "RunLoad" })
        RunLoad   = merge(local.loader_state["run"], { Next = "VectorLoadChoice" })

        # Optional allowlist of vector keys (the S1 priority list, uploaded by the human to the curated
        # graph prefix): when the input carries loaders.vector.onlyKeysUri the loader gets --only-keys-file.
        # IsPresent keeps an input without the field from raising an uncatchable States.Runtime error.
        VectorLoadChoice = {
          Type = "Choice"
          Choices = [{
            And = [
              { Variable = "$.loaders.vector.onlyKeysUri", IsPresent = true },
              { Variable = "$.loaders.vector.onlyKeysUri", IsString = true },
            ]
            Next = "VectorLoadPriority"
          }]
          Default = "VectorLoad"
        }

        VectorLoad = merge(local.loader_state["vector"], { Next = "Succeeded" })

        VectorLoadPriority = merge(local.loader_state["vector"], {
          Parameters = merge(local.loader_state["vector"].Parameters, {
            Overrides = {
              ContainerOverrides = [{
                Name        = var.loader_container_names["vector"]
                "Command.$" = local.vector_priority_command
              }]
            }
          })
          Next = "Succeeded"
        })

        Succeeded = { Type = "Succeed" }

        FailPipeline = {
          Type  = "Fail"
          Error = "ScholarChainPipelineFailed"
          Cause = "A pipeline stage failed; see the execution history. Any EMR cluster (H or S) was terminated."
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
    resources = [var.emr.service_role_arn, var.emr_hadoop.ec2_role_arn, var.emr_spark.ec2_role_arn]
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

# The three resources became count-indexed (render_only, infra-a12): keep an existing state address.
moved {
  from = aws_iam_role.this
  to   = aws_iam_role.this[0]
}

moved {
  from = aws_iam_role_policy.this
  to   = aws_iam_role_policy.this[0]
}

moved {
  from = aws_sfn_state_machine.this
  to   = aws_sfn_state_machine.this[0]
}

resource "aws_iam_role" "this" {
  count = var.render_only ? 0 : 1

  name                 = "${var.name_prefix}-pipeline-states"
  description          = "Bounded pipeline state machine: transient EMR cluster and loader tasks"
  assume_role_policy   = data.aws_iam_policy_document.assume.json
  permissions_boundary = var.permissions_boundary_arn
}

resource "aws_iam_role_policy" "this" {
  count = var.render_only ? 0 : 1

  name   = "run-bounded-pipeline"
  role   = aws_iam_role.this[0].id
  policy = data.aws_iam_policy_document.run.json
}

resource "aws_sfn_state_machine" "this" {
  count = var.render_only ? 0 : 1

  #checkov:skip=CKV_AWS_284: X-Ray tracing is not enabled; execution data is not logged and the definition holds no secret, and X-Ray adds cost
  #checkov:skip=CKV_AWS_285: logging is enabled at ERROR level only (execution data excluded); ALL would copy run inputs into logs
  name     = local.sm_name
  role_arn = aws_iam_role.this[0].arn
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
