# Phase 15 change sets 1 and 2 (FIXTURE: mock providers, no credentials, no AWS call).
#   - two release-label variables: cluster H (emr-7.x, Hadoop + ER) and cluster S (emr-spark-8.x, Spark);
#   - the EMR8-SPECIFIC pieces (security configuration without the EMRFS block, multipart grants,
#     Applications=[Spark]) exist for cluster S only;
#   - the pipeline state machine runs two clusters one after the other: Hadoop -> ER per size on H,
#     terminate H, Spark per size on S, terminate S, then the loaders (phase routing: emr | loaders | all);
#   - Neptune capacity alarm: Average, 900 s, 4 of 4 periods, 0.9 x max;
#   - dev defaults: emr-7.14.0 + emr-spark-8.0.0, 2 core nodes each, Neptune max 2.5.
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

run "dev_defaults_are_two_clusters_two_core_nodes_each_and_neptune_2_5" {
  command = plan

  assert {
    condition     = var.emr_hadoop_release_label == "emr-7.14.0" && var.emr_spark_release_label == "emr-spark-8.0.0" && var.emr_hadoop_core_instance_count == 2 && var.emr_spark_core_instance_count == 2 && var.neptune_max_ncu == 2.5
    error_message = "dev defaults: H emr-7.14.0, S emr-spark-8.0.0, 2 core nodes each, Neptune max 2.5 NCU."
  }

  assert {
    condition     = output.contract_outputs.emr_max_total_instances == 5 && output.contract_outputs.emr_max_total_vcpus == 20
    error_message = "The EMR ceiling stays 5 instances / 20 vCPUs (per cluster; the clusters never run together)."
  }
}

run "an_emr8_label_without_the_spark_prefix_is_refused_for_cluster_s" {
  command = plan

  variables {
    emr_spark_release_label = "emr-8.0.0"
  }

  expect_failures = [var.emr_spark_release_label]
}

run "an_emr7_label_is_refused_for_cluster_s" {
  command = plan

  variables {
    emr_spark_release_label = "emr-7.14.0"
  }

  expect_failures = [var.emr_spark_release_label]
}

run "an_emr_spark_8_label_is_refused_for_cluster_h" {
  command = plan

  variables {
    emr_hadoop_release_label = "emr-spark-8.0.0"
  }

  expect_failures = [var.emr_hadoop_release_label]
}

run "three_core_nodes_are_refused_for_either_cluster" {
  command = plan

  variables {
    emr_hadoop_core_instance_count = 3
    emr_spark_core_instance_count  = 3
  }

  expect_failures = [var.emr_hadoop_core_instance_count, var.emr_spark_core_instance_count]
}

# ---- modules/emr ---------------------------------------------------------------------------

run "emr_cluster_s_pieces_are_8x_only_and_cluster_h_keeps_emr7_settings" {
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
    hadoop_release_label     = "emr-7.14.0"
    spark_release_label      = "emr-spark-8.0.0"
  }

  # Cluster S: no EMRFS block; local disk and EBS encryption stay on.
  assert {
    condition     = !strcontains(aws_emr_security_configuration.spark.configuration, "S3EncryptionConfiguration") && strcontains(aws_emr_security_configuration.spark.configuration, "LocalDiskEncryptionConfiguration") && strcontains(aws_emr_security_configuration.spark.configuration, "\"EnableEbsEncryption\":true") && aws_emr_security_configuration.spark.name == "scholarchain-dev-bounded-emr-security-s"
    error_message = "cluster S (emr-spark-8.x): no EMRFS S3EncryptionConfiguration; local disk and EBS encryption stay on."
  }

  # Cluster H: the EMRFS SSE-KMS block.
  assert {
    condition     = strcontains(aws_emr_security_configuration.this.configuration, "S3EncryptionConfiguration") && strcontains(aws_emr_security_configuration.this.configuration, "SSE-KMS") && strcontains(aws_emr_security_configuration.this.configuration, "LocalDiskEncryptionConfiguration") && aws_emr_security_configuration.this.name == "scholarchain-dev-bounded-emr-security"
    error_message = "cluster H (emr-7.x) keeps the EMRFS SSE-KMS block."
  }

  # Multipart grants: cluster S's role only.
  assert {
    condition = anytrue([for s in data.aws_iam_policy_document.ec2_spark_extra.statement : s.sid == "AbortMultipartUploadsOnJobOutputPrefixes" && s.actions == toset(["s3:AbortMultipartUpload"])]) && anytrue([
      for s in data.aws_iam_policy_document.ec2_spark_extra.statement : s.sid == "ListMultipartUploadsCuratedAndArtifact" && s.actions == toset(["s3:ListBucketMultipartUploads"]) && length(s.resources) == 2
    ])
    error_message = "cluster S: AbortMultipartUpload on the output prefixes and ListBucketMultipartUploads on the curated and artifact buckets only."
  }

  assert {
    condition     = !anytrue([for s in data.aws_iam_policy_document.ec2.statement : contains(["AbortMultipartUploadsOnJobOutputPrefixes", "ListMultipartUploadsCuratedAndArtifact"], s.sid)])
    error_message = "cluster H (emr-7.x) has no 8.x multipart statements."
  }

  # Two instance profiles, both under the stack boundary; the service role may pass both.
  assert {
    condition     = aws_iam_instance_profile.ec2.name == "scholarchain-dev-bounded-emr-ec2" && aws_iam_instance_profile.ec2_spark.name == "scholarchain-dev-bounded-emr-ec2-spark" && aws_iam_role.ec2_spark.permissions_boundary == "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
    error_message = "cluster S has its own instance profile and role (…-emr-ec2-spark) with the stack permissions boundary."
  }

  assert {
    condition     = anytrue([for s in data.aws_iam_policy_document.service_passrole.statement : s.sid == "PassInstanceProfileRoleToEc2" && s.actions == toset(["iam:PassRole"])])
    error_message = "The EMR service role keeps its PassRole-to-EC2 statement (it names both instance-profile roles; their ARNs are known only after apply)."
  }

  assert {
    condition     = endswith(aws_s3_object.er_step.key, "/step/er-step.sh") && output.er_step_script_uri == "s3://scholarchain-dev-artifacts/${aws_s3_object.er_step.key}"
    error_message = "The ER wrapper script is uploaded under emr-code/.../step/er-step.sh."
  }
}

run "emr_each_cluster_must_fit_the_vcpu_ceiling" {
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
    max_total_instances        = 2
    max_vcpus                  = 8
    hadoop_core_instance_count = 2
    spark_core_instance_count  = 1
  }

  # 1 primary + 2 core = 3 instances > max_total_instances 2: cluster H does not fit.
  expect_failures = [terraform_data.capacity_ceiling]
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
    error_message = "cluster S (emr-spark-8.x): an interface endpoint aws.api.<region>.emr-service-cell01 with private DNS."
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

run "network_without_the_emr8_flag_has_no_emr_service_endpoint" {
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
    error_message = "Without the flag (no 8.x cluster): no service endpoint, no 443 rules, no instance-data bucket."
  }
}

# ---- modules/pipeline ----------------------------------------------------------------------

run "pipeline_runs_cluster_h_then_cluster_s_one_after_the_other" {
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

  # Cluster H: emr-7.x, Hadoop only, its own security configuration and instance profile, idle auto-termination.
  assert {
    condition = (
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterH.Parameters.ReleaseLabel == "emr-7.14.0" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterH.Parameters.Applications == [{ Name = "Hadoop" }] &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterH.Parameters.SecurityConfiguration == "scholarchain-dev-bounded-emr-security" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterH.Parameters.JobFlowRole == "scholarchain-dev-bounded-emr-ec2" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterH.Parameters.Name == "scholarchain-dev-bounded-pipeline-h" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterH.Parameters.AutoTerminationPolicy.IdleTimeout == 1800 &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterH.Parameters.Instances.InstanceGroups[1].InstanceCount == 2 &&
      !contains(keys(jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterH.Parameters), "Configurations")
    )
    error_message = "Cluster H: emr-7.14.0, Applications=[Hadoop], the EMRFS security configuration, its own instance profile, 2 core nodes, idle auto-termination, no JAVA_HOME configuration by default."
  }

  # Cluster S: emr-spark-8.x, Spark only, no EMRFS security configuration, its own instance profile, idle auto-termination.
  assert {
    condition = (
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterS.Parameters.ReleaseLabel == "emr-spark-8.0.0" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterS.Parameters.Applications == [{ Name = "Spark" }] &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterS.Parameters.SecurityConfiguration == "scholarchain-dev-bounded-emr-security-s" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterS.Parameters.JobFlowRole == "scholarchain-dev-bounded-emr-ec2-spark" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterS.Parameters.Name == "scholarchain-dev-bounded-pipeline-s" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterS.Parameters.AutoTerminationPolicy.IdleTimeout == 1800 &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterS.Parameters.ManagedScalingPolicy.ComputeLimits.MaximumCapacityUnits == 4
    )
    error_message = "Cluster S: emr-spark-8.0.0, Applications=[Spark], the security configuration without the EMRFS block, its own instance profile, idle auto-termination, at most 4 scalable nodes."
  }

  # Order: H -> Hadoop+ER per size -> terminate H -> S -> Spark per size -> terminate S -> (phase) -> run pointer.
  assert {
    condition = (
      jsondecode(aws_sfn_state_machine.this[0].definition).StartAt == "RoutePhase" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RoutePhase.Default == "FailBadPhase" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RoutePhase.Choices[1].Next == "SizesPresent" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RoutePhase.Choices[2].Next == "SizesPresent" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.FailBadPhase.Type == "Fail" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RoutePhase.Choices[0].Next == "ReadRunPointer" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterH.Next == "RunHadoopSizes" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunHadoopSizes.Next == "TerminateClusterH" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.TerminateClusterH.Next == "CreateClusterS" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterS.Next == "RunSparkSizes" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunSparkSizes.Next == "TerminateClusterS" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.TerminateClusterS.Next == "AfterEmrPhase" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.AfterEmrPhase.Choices[0].Next == "EmrPhaseDone" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.AfterEmrPhase.Default == "FailBadPhase" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.AfterEmrPhase.Choices[1].Next == "ReadRunPointer" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.EmrPhaseDone.Type == "Succeed"
    )
    error_message = "Two clusters in sequence, each created once; phase routing: loaders-only starts at ReadRunPointer, emr-only ends at EmrPhaseDone, all/absent continues to the run pointer."
  }

  # Each Map: one size at a time, the first failure stops the loop (canary), the right steps on the right cluster.
  assert {
    condition = (
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunHadoopSizes.Type == "Map" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunHadoopSizes.MaxConcurrency == 1 &&
      !contains(keys(jsondecode(aws_sfn_state_machine.this[0].definition).States.RunHadoopSizes), "ToleratedFailureCount") &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunHadoopSizes.ItemsPath == "$.sizes" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunHadoopSizes.ItemSelector["ClusterId.$"] == "$.clusterH.ClusterId" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunHadoopSizes.ItemProcessor.StartAt == "HadoopStep" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunHadoopSizes.ItemProcessor.States.HadoopStep.Next == "ErStep" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunHadoopSizes.ItemProcessor.States.ErStep.End == true &&
      !contains(keys(jsondecode(aws_sfn_state_machine.this[0].definition).States.RunHadoopSizes.ItemProcessor.States), "SparkStep") &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunSparkSizes.Type == "Map" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunSparkSizes.MaxConcurrency == 1 &&
      !contains(keys(jsondecode(aws_sfn_state_machine.this[0].definition).States.RunSparkSizes), "ToleratedFailureCount") &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunSparkSizes.ItemSelector["ClusterId.$"] == "$.clusterS.ClusterId" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunSparkSizes.ItemProcessor.StartAt == "SparkStep" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunSparkSizes.ItemProcessor.States.SparkStep.End == true &&
      length(keys(jsondecode(aws_sfn_state_machine.this[0].definition).States.RunSparkSizes.ItemProcessor.States)) == 1
    )
    error_message = "H runs Hadoop then ER per size; S runs Spark per size only; sizes strictly in order; the first failed size fails the Map (no later size)."
  }

  assert {
    condition = (
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunHadoopSizes.ItemProcessor.States.HadoopStep.Parameters.Step.HadoopJarStep["Jar.$"] == "$.size.hadoop.jar" &&
      !contains(keys(jsondecode(aws_sfn_state_machine.this[0].definition).States.RunHadoopSizes.ItemProcessor.States.HadoopStep.Parameters.Step.HadoopJarStep), "MainClass.$") &&
      !contains(keys(jsondecode(aws_sfn_state_machine.this[0].definition).States.RunHadoopSizes.ItemProcessor.States.HadoopStep.Parameters.Step.HadoopJarStep), "MainClass") &&
      toset(keys(jsondecode(aws_sfn_state_machine.this[0].definition).States.RunHadoopSizes.ItemProcessor.States.HadoopStep.Parameters.Step.HadoopJarStep)) == toset(["Jar.$", "Args.$"]) &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunHadoopSizes.ItemProcessor.States.ErStep.Parameters.Step.HadoopJarStep["Args.$"] == "$.size.er.args" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunHadoopSizes.ItemProcessor.States.ErStep.Parameters.Step.HadoopJarStep.Jar == "command-runner.jar" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunSparkSizes.ItemProcessor.States.SparkStep.Parameters.Step.HadoopJarStep["Args.$"] == "$.size.spark.args"
    )
    error_message = "Hadoop is a custom-JAR step, ER and Spark are command-runner.jar steps."
  }

  # Failure routing: a failure in either Map terminates THAT cluster and then fails; the other is gone or not created.
  assert {
    condition = (
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunHadoopSizes.Catch[0].Next == "TerminateClusterHAfterFailure" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.TerminateClusterHAfterFailure.Parameters["ClusterId.$"] == "$.clusterH.ClusterId" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.TerminateClusterHAfterFailure.Next == "FailPipeline" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.TerminateClusterHAfterFailure.Catch[0].Next == "FailPipeline" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunSparkSizes.Catch[0].Next == "TerminateClusterSAfterFailure" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.TerminateClusterSAfterFailure.Parameters["ClusterId.$"] == "$.clusterS.ClusterId" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.TerminateClusterSAfterFailure.Next == "FailPipeline" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterH.Catch[0].Next == "FailPipeline" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterS.Catch[0].Next == "FailPipeline" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.TerminateClusterH.Catch[0].Next == "FailPipeline" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.TerminateClusterS.Catch[0].Next == "FailPipeline"
    )
    error_message = "A failure in the Hadoop/ER Map terminates cluster H then fails (cluster S is never created); a failure in the Spark Map terminates cluster S then fails (cluster H is already terminated)."
  }

  # Review 03 m4: bounded Retry on every terminate task.
  assert {
    condition = alltrue([
      for n in ["TerminateClusterH", "TerminateClusterS", "TerminateClusterHAfterFailure", "TerminateClusterSAfterFailure"] :
      jsondecode(aws_sfn_state_machine.this[0].definition).States[n].Retry[0].MaxAttempts == 2
    ])
    error_message = "Every terminate task retries at most twice before failing."
  }

  assert {
    condition     = !contains(keys(jsondecode(aws_sfn_state_machine.this[0].definition).States.RunHadoopSizes), "TimeoutSeconds") && !contains(keys(jsondecode(aws_sfn_state_machine.this[0].definition).States.RunSparkSizes), "TimeoutSeconds") && jsondecode(aws_sfn_state_machine.this[0].definition).TimeoutSeconds == 21600 && jsondecode(aws_sfn_state_machine.this[0].definition).States.GraphLoad.Next == "RunLoad"
    error_message = "ASL allows no TimeoutSeconds on a Map: the size loops are bounded by the Task step timeouts and the top-level execution timeout (21600 s, the session wall-clock cap); the loaders still run once, after both clusters are terminated."
  }

  # infra-a12 review 08: more sizes than var.max_sizes (5) are refused before any cluster is created.
  assert {
    condition = (
      jsondecode(aws_sfn_state_machine.this[0].definition).States.SizesPresent.Choices[0].Variable == "$.sizes" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.SizesPresent.Choices[0].Next == "CountSizes" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.SizesPresent.Default == "FailBadSizes" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CountSizes.Parameters["count.$"] == "States.ArrayLength($.sizes)" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CountSizes.Next == "CheckSizeCount" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CheckSizeCount.Choices[1].NumericGreaterThan == 5 && jsondecode(aws_sfn_state_machine.this[0].definition).States.CheckSizeCount.Choices[0].NumericLessThan == 1 && jsondecode(aws_sfn_state_machine.this[0].definition).States.CheckSizeCount.Choices[0].Next == "FailBadSizes" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CheckSizeCount.Choices[1].Next == "FailTooManySizes" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CheckSizeCount.Default == "CreateClusterH" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.FailTooManySizes.Type == "Fail"
    )
    error_message = "RoutePhase (emr, all) goes to SizesPresent, CountSizes, CheckSizeCount, which refuses more than 5 sizes before CreateClusterH."
  }

  # Run pointer: IsPresent/IsString guards and a catchable parse path (review 02 minor 1).
  assert {
    condition = (
      jsondecode(aws_sfn_state_machine.this[0].definition).States.ReadRunPointer.Resource == "arn:aws:states:::aws-sdk:s3:getObject" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.ReadRunPointer.Parameters["Key.$"] == "$.graphRun.pointerKey" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.ReadRunPointer.Catch[0].Next == "FailNoRunPointer" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.ReadRunPointer.Next == "RunPointerBodyPresent" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunPointerBodyPresent.Type == "Choice" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunPointerBodyPresent.Choices[0].And[0].IsPresent == true &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunPointerBodyPresent.Choices[0].And[1].IsString == true &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunPointerBodyPresent.Default == "FailRunNotComplete" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.ParseRunPointer.Type == "Parallel" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.ParseRunPointer.Branches[0].States.ParseBody.Parameters["pointer.$"] == "States.StringToJson($.graphRunPointerRaw.Body)" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.ParseRunPointer.Catch[0].Next == "FailRunNotComplete" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.ParseRunPointer.Next == "RunPointerComplete" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunPointerComplete.Default == "FailRunNotComplete" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.BuildGraphRunRoot.Parameters["root.$"] == "$.graphRunPointer.pointer.outputDir" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.BuildGraphRunRoot.Next == "GraphLoad" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.FailNoRunPointer.Type == "Fail" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.FailRunNotComplete.Type == "Fail"
    )
    error_message = "ReadRunPointer reads the Spark pointer; a missing, unparsable or incomplete pointer reaches NoRunPointer or RunNotComplete before any loader starts."
  }

  assert {
    condition = (
      length(jsondecode(aws_sfn_state_machine.this[0].definition).States.RunPointerComplete.Choices[0].And) == 9 &&
      anytrue([for c in jsondecode(aws_sfn_state_machine.this[0].definition).States.RunPointerComplete.Choices[0].And : try(c.StringEquals, "") == "spark-run-pointer-v1"]) &&
      anytrue([for c in jsondecode(aws_sfn_state_machine.this[0].definition).States.RunPointerComplete.Choices[0].And : try(c.Or[0].StringEquals, "") == "COMPLETE" && try(c.Or[1].StringEquals, "") == "ALREADY_COMPLETE"]) &&
      length([for c in jsondecode(aws_sfn_state_machine.this[0].definition).States.RunPointerComplete.Choices[0].And : c if try(c.IsPresent, false) == true]) == 4 &&
      length([for c in jsondecode(aws_sfn_state_machine.this[0].definition).States.RunPointerComplete.Choices[0].And : c if try(c.IsString, false) == true]) == 3
    )
    error_message = "The pointer must be spark-run-pointer-v1 with status COMPLETE or ALREADY_COMPLETE and a string outputDir, each field guarded by IsPresent and IsString."
  }

  assert {
    condition = (
      jsondecode(aws_sfn_state_machine.this[0].definition).States.GraphLoad.Parameters.Overrides.ContainerOverrides[0]["Command.$"] == "States.Array('--output-root', $.graphRunRoot.root)" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.GraphLoad.Parameters.Overrides.ContainerOverrides[0]["Environment.$"] == "$.loaders.graph.environment" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunLoad.Parameters.Overrides.ContainerOverrides[0]["Command.$"] == "States.Array('--output-root', $.graphRunRoot.root, '--with-summary-texts')" &&
      !contains(keys(jsondecode(aws_sfn_state_machine.this[0].definition).States.VectorLoad.Parameters.Overrides.ContainerOverrides[0]), "Environment.$")
    )
    error_message = "The graph loader gets --output-root from the discovered run and its tuning as environment; the run loader adds --with-summary-texts; the vector loader gets no environment override."
  }

  # Phase 15 D-07 items 4 and 15 (storage report 66): the vector loader is held to 55 requests per minute and
  # holds out 1 in 11 summaries for experiment C. An allowlist (loaders.vector.onlyKeysUri) adds --only-keys-file.
  assert {
    condition = (
      jsondecode(aws_sfn_state_machine.this[0].definition).States.RunLoad.Next == "VectorLoadChoice" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.VectorLoad.Parameters.Overrides.ContainerOverrides[0]["Command.$"] == "States.Array('--output-root', $.graphRunRoot.root, '--max-requests-per-minute', '55', '--holdout-modulus', '11')" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.VectorLoad.Next == "Succeeded" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.VectorLoadChoice.Type == "Choice" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.VectorLoadChoice.Default == "VectorLoad" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.VectorLoadChoice.Choices[0].Next == "VectorLoadPriority" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.VectorLoadChoice.Choices[0].And[0].Variable == "$.loaders.vector.onlyKeysUri" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.VectorLoadChoice.Choices[0].And[0].IsPresent == true &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.VectorLoadChoice.Choices[0].And[1].IsString == true &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.VectorLoadPriority.Parameters.Overrides.ContainerOverrides[0]["Command.$"] == "States.Array('--output-root', $.graphRunRoot.root, '--max-requests-per-minute', '55', '--holdout-modulus', '11', '--only-keys-file', $.loaders.vector.onlyKeysUri)" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.VectorLoadPriority.Parameters.Overrides.ContainerOverrides[0].Name == "v" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.VectorLoadPriority.Parameters.TaskDefinition == jsondecode(aws_sfn_state_machine.this[0].definition).States.VectorLoad.Parameters.TaskDefinition &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.VectorLoadPriority.Catch[0].Next == "FailPipeline" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.VectorLoadPriority.Next == "Succeeded"
    )
    error_message = "The vector loader command is --output-root, --max-requests-per-minute 55, --holdout-modulus 11; VectorLoadPriority (chosen only when the input names onlyKeysUri) adds --only-keys-file and otherwise behaves the same."
  }

  assert {
    condition     = anytrue([for s in data.aws_iam_policy_document.run.statement : s.sid == "ReadSparkRunPointers" && contains(s.actions, "s3:GetObject") && length(s.actions) == 1 && contains(s.resources, "arn:aws:s3:::scholarchain-dev-curated/graph/env=dev/*/_pointers/*")]) && anytrue([for s in data.aws_iam_policy_document.run.statement : s.sid == "DecryptSparkRunPointers" && contains(s.actions, "kms:Decrypt") && length(s.actions) == 1 && length(s.condition) == 1 && one(s.condition).variable == "kms:ViaService" && contains(one(s.condition).values, "s3.us-east-1.amazonaws.com")])
    error_message = "The state machine role may read only the Spark run pointers (GetObject under graph/env=dev/*/_pointers/*) and decrypt them."
  }

  assert {
    condition     = anytrue([for s in data.aws_iam_policy_document.run.statement : s.sid == "PassEmrRoles" && length(s.resources) == 3 && contains(s.resources, "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-emr-ec2") && contains(s.resources, "arn:aws:iam::123456789012:role/scholarchain-dev-bounded-emr-ec2-spark")])
    error_message = "The state machine may pass the EMR service role and BOTH instance-profile roles, nothing else."
  }
}

run "pipeline_cluster_h_java_home_is_an_optional_validated_classification" {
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
      instance_type        = "m5.xlarge"
      max_total_instances  = 5
      idle_timeout_seconds = 1800
      service_role_arn     = "arn:aws:iam::123456789012:role/s"
      service_role_name    = "s"
      bootstrap_script_uri = "s3://b/k"
      log_uri              = "s3://b/l/"
    }
    emr_hadoop = {
      release_label               = "emr-7.14.0"
      core_instance_count         = 1
      ec2_role_arn                = "arn:aws:iam::123456789012:role/e"
      instance_profile_name       = "e"
      security_configuration_name = "c"
      java_home                   = "/usr/lib/jvm/jre-21"
    }
    emr_spark = {
      release_label               = "emr-spark-8.0.0"
      core_instance_count         = 1
      ec2_role_arn                = "arn:aws:iam::123456789012:role/e2"
      instance_profile_name       = "e2"
      security_configuration_name = "c2"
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
    condition = (
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterH.Parameters.Configurations[0].Classification == "hadoop-env" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterH.Parameters.Configurations[0].Configurations[0].Classification == "export" &&
      jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterH.Parameters.Configurations[0].Configurations[0].Properties.JAVA_HOME == "/usr/lib/jvm/jre-21" &&
      !contains(keys(jsondecode(aws_sfn_state_machine.this[0].definition).States.CreateClusterS.Parameters), "Configurations")
    )
    error_message = "An explicit hadoop java_home becomes the hadoop-env/export classification on cluster H only."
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
