# Phase 15 change set 1 (FIXTURE: mock providers, no credentials, no AWS call).
#   - one release-label variable; the EMR8-SPECIFIC pieces switch with it (emr-spark-8.x on, emr-7.x off);
#   - the pipeline state machine runs Hadoop -> ER -> Spark per size on one cluster (Map, concurrency 1);
#   - Neptune capacity alarm: Average, 900 s, 4 of 4 periods, 0.9 x max;
#   - dev defaults: emr-spark-8.0.0, 2 core nodes, Neptune max 2.5.
#
#   terraform -chdir=infra/terraform/environments/dev init -backend=false && terraform -chdir=infra/terraform/environments/dev test

mock_provider "aws" {
  mock_data "aws_availability_zones" {
    defaults = {
      names = ["us-east-1a", "us-east-1b"]
    }
  }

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
      json = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"sts:AssumeRole\",\"Principal\":{\"Service\":\"ec2.amazonaws.com\"}}]}"
    }
  }
}

variables {
  permissions_boundary_arn      = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
  image_tag                     = "abcdef1"
  snapshot_label                = "2026-09-01"
  deploy_trusted_principal_arns = ["arn:aws:iam::123456789012:role/deployer"]
}

run "dev_defaults_are_spark8_two_core_nodes_and_neptune_2_5" {
  command = plan

  assert {
    condition     = var.emr_release_label == "emr-spark-8.0.0" && var.emr_core_instance_count == 2 && var.neptune_max_ncu == 2.5
    error_message = "dev defaults: emr-spark-8.0.0, 2 core nodes, Neptune max 2.5 NCU."
  }

  assert {
    condition     = output.contract_outputs.emr_max_total_instances == 5 && output.contract_outputs.emr_max_total_vcpus == 20
    error_message = "The EMR ceiling stays 5 instances / 20 vCPUs."
  }
}

run "an_emr8_label_without_the_spark_prefix_is_refused" {
  command = plan

  variables {
    emr_release_label = "emr-8.0.0"
  }

  expect_failures = [var.emr_release_label]
}

# ---- modules/emr ---------------------------------------------------------------------------

run "emr8_security_configuration_has_no_emrfs_block_and_multipart_grants" {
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
    release_label            = "emr-spark-8.0.0"
    core_instance_count      = 2
  }

  assert {
    condition     = !strcontains(aws_emr_security_configuration.this.configuration, "S3EncryptionConfiguration") && strcontains(aws_emr_security_configuration.this.configuration, "LocalDiskEncryptionConfiguration") && strcontains(aws_emr_security_configuration.this.configuration, "\"EnableEbsEncryption\":true")
    error_message = "emr-spark-8.x: no EMRFS S3EncryptionConfiguration; local disk and EBS encryption stay on."
  }

  assert {
    condition = anytrue([for s in data.aws_iam_policy_document.ec2.statement : s.sid == "AbortMultipartUploadsOnJobOutputPrefixes" && s.actions == toset(["s3:AbortMultipartUpload"])]) && anytrue([
      for s in data.aws_iam_policy_document.ec2.statement : s.sid == "ListMultipartUploadsCuratedAndArtifact" && s.actions == toset(["s3:ListBucketMultipartUploads"]) && length(s.resources) == 2
    ])
    error_message = "emr-spark-8.x: AbortMultipartUpload on the output prefixes and ListBucketMultipartUploads on the curated and artifact buckets only."
  }

  assert {
    condition     = endswith(aws_s3_object.er_step.key, "/step/er-step.sh") && output.er_step_script_uri == "s3://scholarchain-dev-artifacts/${aws_s3_object.er_step.key}"
    error_message = "The ER wrapper script is uploaded under emr-code/.../step/er-step.sh."
  }
}

run "emr7_keeps_the_emrfs_block_and_has_no_multipart_grants" {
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
    release_label            = "emr-7.10.0"
  }

  assert {
    condition     = strcontains(aws_emr_security_configuration.this.configuration, "S3EncryptionConfiguration") && strcontains(aws_emr_security_configuration.this.configuration, "SSE-KMS")
    error_message = "emr-7.x keeps the EMRFS SSE-KMS block."
  }

  assert {
    condition     = !anytrue([for s in data.aws_iam_policy_document.ec2.statement : contains(["AbortMultipartUploadsOnJobOutputPrefixes", "ListMultipartUploadsCuratedAndArtifact"], s.sid)])
    error_message = "emr-7.x has no 8.x multipart statements."
  }
}

# ---- modules/network -----------------------------------------------------------------------

run "emr8_service_endpoint_rules_and_bucket_policy" {
  command = plan

  module {
    source = "../../modules/network"
  }

  variables {
    name_prefix              = "scholarchain-dev"
    environment              = "dev"
    run_scope                = "bounded"
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
    region                   = "us-east-1"
    vpc_cidr                 = "10.20.0.0/16"
    kms_key_arn              = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    endpoint_az_count        = 1
    emr8_service_endpoint    = true
  }

  assert {
    condition     = length(aws_vpc_endpoint.emr_service) == 1 && aws_vpc_endpoint.emr_service[0].service_name == "aws.api.us-east-1.emr-service-cell01" && aws_vpc_endpoint.emr_service[0].vpc_endpoint_type == "Interface" && aws_vpc_endpoint.emr_service[0].private_dns_enabled == true
    error_message = "emr-spark-8.x: an interface endpoint aws.api.<region>.emr-service-cell01 with private DNS."
  }

  assert {
    condition     = length(aws_vpc_security_group_ingress_rule.emr_service_https_from_nodes) == 2 && alltrue([for r in aws_vpc_security_group_ingress_rule.emr_service_https_from_nodes : r.from_port == 443 && r.cidr_ipv4 == null]) && length(aws_vpc_security_group_egress_rule.emr_nodes_to_service_https) == 2
    error_message = "443 inbound from the primary and core SGs only (no CIDR) on the service SG; 443 outbound from the primary and core SGs to it."
  }

  assert {
    condition     = aws_security_group.emr_service.revoke_rules_on_delete == true && aws_security_group.emr_master.revoke_rules_on_delete == true && aws_security_group.emr_core.revoke_rules_on_delete == true
    error_message = "revoke_rules_on_delete must be true on the three EMR security groups."
  }

  assert {
    condition     = anytrue([for s in data.aws_iam_policy_document.s3_endpoint.statement : s.sid == "AwsOwnedReadOnlyBuckets" && contains(s.resources, "arn:aws:s3:::repo.us-east-1.emr.amazonaws.com/*") && contains(s.resources, "arn:aws:s3:::aws157-instance-data-0-prod-us-east-1/*") && contains(s.resources, "arn:aws:s3:::aws157-instance-data-1-prod-us-east-1/*")]) && anytrue([for s in data.aws_iam_policy_document.s3_endpoint.statement : s.sid == "AwsOwnedEmrSystemLogsPut" && s.actions == toset(["s3:PutObject"]) && contains(s.resources, "arn:aws:s3:::aws157-logs-prod/*")])
    error_message = "S3 gateway endpoint policy: repo.us-east-1.emr.amazonaws.com and the 8.x instance-data buckets readable, aws157-logs-prod put-only."
  }
}

run "emr7_network_has_no_emr_service_endpoint" {
  command = plan

  module {
    source = "../../modules/network"
  }

  variables {
    name_prefix              = "scholarchain-dev"
    environment              = "dev"
    run_scope                = "bounded"
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
    region                   = "us-east-1"
    vpc_cidr                 = "10.20.0.0/16"
    kms_key_arn              = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    endpoint_az_count        = 1
  }

  assert {
    condition     = length(aws_vpc_endpoint.emr_service) == 0 && length(aws_vpc_security_group_ingress_rule.emr_service_https_from_nodes) == 0 && !anytrue([for s in data.aws_iam_policy_document.s3_endpoint.statement : anytrue([for r in s.resources : strcontains(r, "aws157-instance-data")])])
    error_message = "emr-7.x: no service endpoint, no 443 rules, no instance-data bucket."
  }
}

# ---- modules/pipeline ----------------------------------------------------------------------

run "pipeline_runs_hadoop_er_spark_per_size_on_one_cluster" {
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
      release_label               = "emr-spark-8.0.0"
      instance_type               = "m5.xlarge"
      core_instance_count         = 2
      max_total_instances         = 5
      idle_timeout_seconds        = 1800
      service_role_arn            = "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-emr-service"
      service_role_name           = "scholarchain-dev-bounded-emr-service"
      ec2_role_arn                = "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-emr-ec2"
      instance_profile_name       = "scholarchain-dev-bounded-emr-ec2"
      security_configuration_name = "scholarchain-dev-bounded-emr-security"
      bootstrap_script_uri        = "s3://scholarchain-dev-artifacts/emr-code/bootstrap.sh"
      log_uri                     = "s3://scholarchain-dev-artifacts/logs/"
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
    condition     = jsondecode(aws_sfn_state_machine.this.definition).States.CreateCluster.Parameters.Applications == [{ Name = "Spark" }] && jsondecode(aws_sfn_state_machine.this.definition).States.CreateCluster.Parameters.ReleaseLabel == "emr-spark-8.0.0"
    error_message = "emr-spark-8.x: Applications=[Spark] only."
  }

  assert {
    condition = (
      jsondecode(aws_sfn_state_machine.this.definition).States.CreateCluster.Next == "RunSizes" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.RunSizes.Type == "Map" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.RunSizes.MaxConcurrency == 1 &&
      jsondecode(aws_sfn_state_machine.this.definition).States.RunSizes.ItemsPath == "$.sizes" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.RunSizes.ItemProcessor.StartAt == "HadoopStep" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.RunSizes.ItemProcessor.States.HadoopStep.Next == "ErStep" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.RunSizes.ItemProcessor.States.ErStep.Next == "SparkStep" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.RunSizes.Next == "TerminateCluster" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.RunSizes.Catch[0].Next == "TerminateClusterAfterFailure"
    )
    error_message = "Hadoop -> ER -> Spark per size, sizes strictly in order on the SAME cluster, any failure terminates the cluster."
  }

  assert {
    condition = (
      jsondecode(aws_sfn_state_machine.this.definition).States.RunSizes.ItemProcessor.States.HadoopStep.Parameters.Step.HadoopJarStep["Jar.$"] == "$.size.hadoop.jar" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.RunSizes.ItemProcessor.States.HadoopStep.Parameters.Step.HadoopJarStep["MainClass.$"] == "$.size.hadoop.mainClass" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.RunSizes.ItemProcessor.States.ErStep.Parameters.Step.HadoopJarStep.Jar == "command-runner.jar" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.RunSizes.ItemProcessor.States.SparkStep.Parameters.Step.HadoopJarStep["Args.$"] == "$.size.spark.args"
    )
    error_message = "Hadoop is a custom-JAR step, ER and Spark are command-runner.jar steps."
  }

  assert {
    condition     = jsondecode(aws_sfn_state_machine.this.definition).States.RunSizes.TimeoutSeconds == 18000 && jsondecode(aws_sfn_state_machine.this.definition).States.GraphLoad.Next == "RunLoad" && jsondecode(aws_sfn_state_machine.this.definition).States.TerminateCluster.Next == "ReadRunPointer"
    error_message = "The size loop is bounded to 5 h; the loaders still run once, after the cluster is terminated."
  }

  # GRAPH_OUTPUT_ROOT resolution: the run directory of the loader size is read from the Spark run pointer, not supplied.
  assert {
    condition = (
      jsondecode(aws_sfn_state_machine.this.definition).States.TerminateCluster.Next == "ReadRunPointer" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.ReadRunPointer.Resource == "arn:aws:states:::aws-sdk:s3:getObject" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.ReadRunPointer.Parameters["Key.$"] == "$.graphRun.pointerKey" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.ReadRunPointer.Catch[0].Next == "FailNoRunPointer" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.ParseRunPointer.Parameters["pointer.$"] == "States.StringToJson($.graphRunPointerRaw.Body)" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.RunPointerComplete.Default == "FailRunNotComplete" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.BuildGraphRunRoot.Parameters["root.$"] == "$.graphRunPointer.pointer.outputDir" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.BuildGraphRunRoot.Next == "GraphLoad" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.FailNoRunPointer.Type == "Fail" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.FailRunNotComplete.Type == "Fail"
    )
    error_message = "ReadRunPointer reads the Spark pointer; a missing or not-COMPLETE pointer fails the pipeline before any loader starts."
  }

  assert {
    condition = (
      length(jsondecode(aws_sfn_state_machine.this.definition).States.RunPointerComplete.Choices[0].And) == 2 &&
      jsondecode(aws_sfn_state_machine.this.definition).States.RunPointerComplete.Choices[0].And[0].StringEquals == "spark-run-pointer-v1" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.RunPointerComplete.Choices[0].And[1].Or[0].StringEquals == "COMPLETE" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.RunPointerComplete.Choices[0].And[1].Or[1].StringEquals == "ALREADY_COMPLETE"
    )
    error_message = "The pointer must be spark-run-pointer-v1 with status COMPLETE or ALREADY_COMPLETE."
  }

  assert {
    condition = (
      jsondecode(aws_sfn_state_machine.this.definition).States.GraphLoad.Parameters.Overrides.ContainerOverrides[0]["Command.$"] == "States.Array('--output-root', $.graphRunRoot.root)" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.GraphLoad.Parameters.Overrides.ContainerOverrides[0]["Environment.$"] == "$.loaders.graph.environment" &&
      jsondecode(aws_sfn_state_machine.this.definition).States.RunLoad.Parameters.Overrides.ContainerOverrides[0]["Command.$"] == "States.Array('--output-root', $.graphRunRoot.root, '--with-summary-texts')" &&
      !contains(keys(jsondecode(aws_sfn_state_machine.this.definition).States.VectorLoad.Parameters.Overrides.ContainerOverrides[0]), "Environment.$")
    )
    error_message = "The graph loader gets --output-root from the discovered run and its tuning as environment; the run loader adds --with-summary-texts; the vector loader gets the root only."
  }

  assert {
    condition     = anytrue([for s in data.aws_iam_policy_document.run.statement : s.sid == "ReadSparkRunPointers" && contains(s.actions, "s3:GetObject") && length(s.actions) == 1 && contains(s.resources, "arn:aws:s3:::scholarchain-dev-curated/graph/env=dev/*/_pointers/*")]) && anytrue([for s in data.aws_iam_policy_document.run.statement : s.sid == "DecryptSparkRunPointers" && contains(s.actions, "kms:Decrypt") && length(s.actions) == 1 && length(s.condition) == 1 && one(s.condition).variable == "kms:ViaService" && contains(one(s.condition).values, "s3.us-east-1.amazonaws.com")])
    error_message = "The state machine role may read only the Spark run pointers (GetObject under graph/env=dev/*/_pointers/*) and decrypt them."
  }
}

run "emr7_pipeline_keeps_hadoop_and_spark_applications" {
  command = plan

  module {
    source = "../../modules/pipeline"
  }

  variables {
    name_prefix              = "scholarchain-dev-bounded"
    environment              = "dev"
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
    region                   = "us-east-1"
    required_tags            = { Project = "scholarchain", Environment = "dev" }
    emr = {
      release_label               = "emr-7.10.0"
      instance_type               = "m5.xlarge"
      core_instance_count         = 1
      max_total_instances         = 5
      idle_timeout_seconds        = 1800
      service_role_arn            = "arn:aws:iam::123456789012:role/s"
      service_role_name           = "s"
      ec2_role_arn                = "arn:aws:iam::123456789012:role/e"
      instance_profile_name       = "e"
      security_configuration_name = "c"
      bootstrap_script_uri        = "s3://b/k"
      log_uri                     = "s3://b/l/"
    }
    curated_bucket_arn              = "arn:aws:s3:::scholarchain-dev-curated"
    kms_key_arn                     = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    emr_subnet_id                   = "subnet-0123456789abcdef0"
    emr_master_security_group_id    = "sg-0123456789abcdef0"
    emr_core_security_group_id      = "sg-0123456789abcdef1"
    emr_service_security_group_id   = "sg-0123456789abcdef2"
    subnet_ids                      = ["subnet-0123456789abcdef0"]
    loader_security_group_id        = "sg-0123456789abcdef3"
    ecs_cluster_arn                 = "arn:aws:ecs:us-east-1:123456789012:cluster/c"
    ecs_cluster_name                = "c"
    execution_role_arn              = "arn:aws:iam::123456789012:role/x"
    loader_role_arns                = { graph = "arn:aws:iam::123456789012:role/g", run = "arn:aws:iam::123456789012:role/r", vector = "arn:aws:iam::123456789012:role/v" }
    loader_task_definition_arns     = { graph = "arn:aws:ecs:us-east-1:123456789012:task-definition/g:1", run = "arn:aws:ecs:us-east-1:123456789012:task-definition/r:1", vector = "arn:aws:ecs:us-east-1:123456789012:task-definition/v:1" }
    loader_task_definition_families = { graph = "g", run = "r", vector = "v" }
    loader_container_names          = { graph = "g", run = "r", vector = "v" }
    log_group_arn                   = "arn:aws:logs:us-east-1:123456789012:log-group:l"
  }

  assert {
    condition     = jsondecode(aws_sfn_state_machine.this.definition).States.CreateCluster.Parameters.Applications == [{ Name = "Hadoop" }, { Name = "Spark" }]
    error_message = "emr-7.x keeps Applications=[Hadoop, Spark]."
  }
}

# ---- modules/monitoring --------------------------------------------------------------------

run "neptune_capacity_alarm_is_an_hour_long_average_of_0_9_x_max" {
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
    worker_service_name        = "worker"
    alb_arn_suffix             = "app/x/1"
    target_group_arn_suffix    = "targetgroup/x/1"
    queue_name                 = "q"
    dlq_name                   = "dlq"
    neptune_cluster_identifier = "scholarchain-dev-bounded"
    neptune_max_ncu            = 2.5
    table_names                = { run = "t" }
    state_machine_arn          = "arn:aws:states:us-east-1:123456789012:stateMachine:scholarchain-dev-bounded-pipeline"
    embedding_model_id         = "amazon.titan-embed-text-v2:0"
    synthesis_model_id         = "us.amazon.nova-2-lite-v1:0"
  }

  assert {
    condition = (
      aws_cloudwatch_metric_alarm.neptune_capacity.statistic == "Average" &&
      aws_cloudwatch_metric_alarm.neptune_capacity.period == 900 &&
      aws_cloudwatch_metric_alarm.neptune_capacity.evaluation_periods == 4 &&
      aws_cloudwatch_metric_alarm.neptune_capacity.datapoints_to_alarm == 4 &&
      aws_cloudwatch_metric_alarm.neptune_capacity.threshold == 2.25
    )
    error_message = "neptune-capacity: Average, period 900, 4 of 4 periods, threshold 0.9 x 2.5 = 2.25."
  }
}
