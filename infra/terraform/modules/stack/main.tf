# One ScholarChain environment stack: composes the modules for one (environment, run scope).
# The environment roots (environments/dev, environments/staging) call this module once.
#
# Dependency order: kms -> access_logs -> (network, data_lake, dynamodb, s3_vectors, messaging,
# ecr, api_auth) -> neptune -> observability -> iam -> alb -> ecs -> (emr -> pipeline) ->
# monitoring, demo_access. Nothing here creates OpenSearch or any public ingress: the only
# ingress component is the INTERNAL load balancer. No EventBridge rule is created by Terraform
# (Step Functions manages its own rules for the .sync integrations at run time).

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

locals {
  account_id  = data.aws_caller_identity.current.account_id
  env_prefix  = "scholarchain-${var.environment}"
  name_prefix = "scholarchain-${var.environment}-${var.run_scope}"

  https             = var.alb_certificate_arn != null
  alb_listener_port = local.https ? 443 : 80

  # Environment entries, named exactly as in integration contract section 5. Values come from
  # Terraform outputs and variables; none is a secret (the auth secret is an ARN).
  common_environment = {
    SCHOLARCHAIN_ENV                       = var.environment
    SCHOLARCHAIN_RUN_SCOPE                 = var.run_scope
    SCHOLARCHAIN_AWS_REGION                = var.region
    SCHOLARCHAIN_AWS_ACCOUNT_ID            = local.account_id
    SCHOLARCHAIN_RAW_BUCKET                = module.data_lake.raw_bucket_name
    SCHOLARCHAIN_CURATED_BUCKET            = module.data_lake.curated_bucket_name
    SCHOLARCHAIN_ARTIFACT_BUCKET           = module.data_lake.artifact_bucket_name
    SCHOLARCHAIN_VECTOR_BUCKET             = module.s3_vectors.vector_bucket_name
    SCHOLARCHAIN_DYNAMODB_TABLE_PREFIX     = module.dynamodb.table_prefix
    SCHOLARCHAIN_EMBEDDING_MODEL_ID        = var.embedding_model_id
    SCHOLARCHAIN_EMBEDDING_MODEL_VERSION   = var.embedding_model_version
    SCHOLARCHAIN_EMBEDDING_DIMENSION       = tostring(var.embedding_dimension)
    SCHOLARCHAIN_EMBEDDING_DISTANCE_METRIC = var.embedding_distance_metric
    SCHOLARCHAIN_EMBEDDING_QUEUE_URL       = module.messaging.queue_url
  }

  # The served graph windows (core key graph.windows, env SCHOLARCHAIN_GRAPH_WINDOWS; the reference value is null).
  # One variable feeds the api, the worker, the embedder and the loaders; the Spark job gets the SAME string from
  # the pipeline input (scripts/run-bounded-pipeline.sh compares them against the output graph_windows).
  # Empty = not set here (extra_environment may still carry it).
  graph_windows_environment = var.graph_windows == "" ? {} : { SCHOLARCHAIN_GRAPH_WINDOWS = var.graph_windows }

  # The embedder gets the worker environment (same queue, same stores). One local, used by the module call and by
  # the evaluation_flag_by_service output, so a future divergence is visible in the output and its tftest.
  embedder_environment = local.worker_environment

  api_environment = merge(
    var.extra_environment,
    local.common_environment,
    local.graph_windows_environment,
    {
      SCHOLARCHAIN_NEPTUNE_ENDPOINT        = "${module.neptune.reader_endpoint}:${module.neptune.port}"
      SCHOLARCHAIN_NEPTUNE_READER_ROLE_ARN = module.iam.api_task_role_arn
      SCHOLARCHAIN_SYNTHESIS_MODEL_ID      = var.synthesis_model_id
      SCHOLARCHAIN_QUERY_MAX_GRAPH_LIMIT   = tostring(var.query_max_graph_limit)
      SCHOLARCHAIN_QUERY_MAX_VECTOR_LIMIT  = tostring(var.query_max_vector_limit)
      SCHOLARCHAIN_QUERY_MAX_PATH_DEPTH    = tostring(var.query_max_path_depth)
      SCHOLARCHAIN_API_AUTH_SECRET_ARN     = module.api_auth.secret_arn
      SCHOLARCHAIN_HTTP_PORT               = tostring(var.http_port)
      # The served snapshot (core key services.snapshot_label; phase-12 D-05 item 1). api only.
      SCHOLARCHAIN_SERVICES_SNAPSHOT_LABEL = var.snapshot_label
      # Retrieval-evaluation route (core key services.evaluation_enabled; Phase 15 D-03). api only, exactly
      # "true" or "false". False in every normal deployment; the human turns it on for the S2 experiment-E plan.
      SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED = tostring(var.services_evaluation_enabled)
    },
  )

  # The worker also gets the dead-letter queue URL (core key stores.embedding_dlq_url; phase-13
  # D-02 item 8). The worker role may read only the queue attributes of that queue.
  worker_environment = merge(
    var.extra_environment,
    local.common_environment,
    local.graph_windows_environment,
    {
      SCHOLARCHAIN_EMBEDDING_DLQ_URL = module.messaging.dlq_url
    },
  )

  # The graph count task (GraphCountMain, storage report 71): exactly six entries, reader endpoint, NO writer role.
  graph_count_environment = {
    SCHOLARCHAIN_ENV                     = var.environment
    SCHOLARCHAIN_RUN_SCOPE               = var.run_scope
    SCHOLARCHAIN_AWS_REGION              = var.region
    SCHOLARCHAIN_AWS_ACCOUNT_ID          = local.account_id
    SCHOLARCHAIN_NEPTUNE_ENDPOINT        = "${module.neptune.reader_endpoint}:${module.neptune.port}"
    SCHOLARCHAIN_NEPTUNE_READER_ROLE_ARN = module.iam.graph_count_role_arn
  }

  # Loaders use the cluster (writer) endpoint and the separate writer credential reference.
  loader_environment = merge(
    var.extra_environment,
    local.common_environment,
    local.graph_windows_environment,
    {
      SCHOLARCHAIN_NEPTUNE_ENDPOINT        = "${module.neptune.cluster_endpoint}:${module.neptune.port}"
      SCHOLARCHAIN_NEPTUNE_WRITER_ROLE_ARN = module.iam.graph_loader_role_arn
      # The cluster-associated bulk-load role passed in the /loader request (integration contract
      # sections 4.2 and 5; core key stores.neptune_bulk_load_role_arn; phase-12 D-03 item 4).
      # Not the loader process role above.
      SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN = module.neptune.bulk_load_role_arn
    },
  )
}

module "kms" {
  source = "../kms"

  environment      = var.environment
  region           = var.region
  protect_stateful = var.protect_stateful
}

module "access_logs" {
  source = "../access_logs"

  environment   = var.environment
  force_destroy = !var.protect_stateful
}

module "network" {
  source = "../network"

  name_prefix              = local.env_prefix
  environment              = var.environment
  run_scope                = var.run_scope
  permissions_boundary_arn = var.permissions_boundary_arn
  region                   = var.region
  vpc_cidr                 = var.vpc_cidr
  kms_key_arn              = module.kms.key_arn
  api_port                 = var.http_port
  alb_listener_port        = local.alb_listener_port
  endpoint_az_count        = var.endpoint_az_count
  enable_demo_access       = var.enable_demo_access

  emr8_service_endpoint = startswith(var.emr_spark_release_label, "emr-spark-8.") # EMR8-SPECIFIC: cluster S only needs it; VPC-level, shared SGs
}

module "data_lake" {
  source = "../data_lake"

  environment            = var.environment
  run_scope              = var.run_scope
  kms_key_arn            = module.kms.key_arn
  protect_stateful       = var.protect_stateful
  access_log_bucket_name = module.access_logs.bucket_name
}

module "dynamodb" {
  source = "../dynamodb"

  environment         = var.environment
  run_scope           = var.run_scope
  kms_key_arn         = module.kms.key_arn
  deletion_protection = var.deletion_protection
  protect_stateful    = var.protect_stateful
}

module "s3_vectors" {
  source = "../s3_vectors"

  environment               = var.environment
  run_scope                 = var.run_scope
  kms_key_arn               = module.kms.key_arn
  embedding_dimension       = var.embedding_dimension
  embedding_distance_metric = var.embedding_distance_metric
  protect_stateful          = var.protect_stateful
}

module "messaging" {
  source = "../messaging"

  name_prefix       = local.name_prefix
  kms_key_arn       = module.kms.key_arn
  max_receive_count = var.embedding_max_receive_count
}

module "ecr" {
  source = "../ecr"

  name_prefix      = local.env_prefix
  kms_key_arn      = module.kms.key_arn
  protect_stateful = var.protect_stateful
}

# The API auth secret CONTAINER. No value is created here: the human sets it outside Terraform.
module "api_auth" {
  source = "../api_auth"

  environment          = var.environment
  kms_key_arn          = module.kms.key_arn
  recovery_window_days = var.protect_stateful ? 30 : 0
}

# The smoke-test token secret CONTAINER (phase-13 D-03 item 3): dev only, no value, no reader role.
module "smoke_token" {
  source = "../smoke_token"
  count  = var.enable_smoke_token_secret ? 1 : 0

  environment = var.environment
  kms_key_arn = module.kms.key_arn
}

module "neptune" {
  source = "../neptune"

  name_prefix         = local.name_prefix
  environment         = var.environment
  run_scope           = var.run_scope
  data_subnet_ids     = module.network.data_subnet_ids
  security_group_id   = module.network.sg_neptune_id
  kms_key_arn         = module.kms.key_arn
  curated_bucket_arn  = module.data_lake.curated_bucket_arn
  max_ncu             = var.neptune_max_ncu
  deletion_protection = var.deletion_protection

  permissions_boundary_arn = var.permissions_boundary_arn
  # dev skips the final snapshot, staging keeps one (phase-11 D-04 m5). Phase 15 D-08 item 1: a dev S1 session
  # deployed with keep_final_snapshot = true keeps one too, for S2 to restore (neptune_snapshot_identifier).
  skip_final_snapshot = !(var.protect_stateful || var.keep_final_snapshot)
  snapshot_identifier = var.neptune_snapshot_identifier
}

module "observability" {
  source = "../observability"

  name_prefix        = local.name_prefix
  environment        = var.environment
  run_scope          = var.run_scope
  kms_key_arn        = module.kms.key_arn
  dlq_name           = module.messaging.dlq_name
  alarm_actions      = var.alarm_actions
  alarm_emails       = var.alarm_emails
  log_retention_days = var.log_retention_days
}

module "iam" {
  source = "../iam"

  name_prefix                   = local.name_prefix
  environment                   = var.environment
  permissions_boundary_arn      = var.permissions_boundary_arn
  run_scope                     = var.run_scope
  region                        = var.region
  kms_key_arn                   = module.kms.key_arn
  curated_bucket_arn            = module.data_lake.curated_bucket_arn
  artifact_bucket_arn           = module.data_lake.artifact_bucket_arn
  table_arns                    = module.dynamodb.table_arns
  queue_arn                     = module.messaging.queue_arn
  dlq_arn                       = module.messaging.dlq_arn
  vector_index_arns             = module.s3_vectors.index_arns
  neptune_cluster_resource_id   = module.neptune.cluster_resource_id
  api_auth_secret_arn           = module.api_auth.secret_arn
  ecr_repository_arn            = module.ecr.repository_arn
  log_group_arns                = module.observability.log_group_arns
  ecs_cluster_name              = local.name_prefix
  embedding_model_id            = var.embedding_model_id
  deploy_trusted_principal_arns = var.deploy_trusted_principal_arns
  pipeline_state_machine_name   = "${local.name_prefix}-pipeline"

  # One source of truth for the synthesis model: the env value and the IAM grant cannot diverge.
  synthesis_inference_profile_id = var.synthesis_model_id
  synthesis_foundation_model_id  = var.synthesis_foundation_model_id
  synthesis_destination_regions  = var.synthesis_destination_regions
}

# Internal ALB only (phase-11 D-03 item 1): no public subnet, no internet gateway.
module "alb" {
  source = "../alb"

  name_prefix            = local.name_prefix
  vpc_id                 = module.network.vpc_id
  subnet_ids             = module.network.app_subnet_ids
  security_group_id      = module.network.sg_alb_id
  api_port               = var.http_port
  certificate_arn        = var.alb_certificate_arn
  access_log_bucket_name = module.access_logs.bucket_name
  deletion_protection    = var.deletion_protection
}

module "ecs" {
  source = "../ecs"

  cluster_name             = local.name_prefix
  region                   = var.region
  vpc_id                   = module.network.vpc_id
  app_subnet_ids           = module.network.app_subnet_ids
  api_security_group_id    = module.network.sg_api_id
  worker_security_group_id = module.network.sg_worker_id
  # The embedder reuses the worker security group (same endpoint and S3 egress, no ingress).
  embedder_security_group_id = module.network.sg_worker_id
  repository_url             = module.ecr.repository_url
  image_tag                  = var.image_tag
  execution_role_arn         = module.iam.execution_role_arn
  api_task_role_arn          = module.iam.api_task_role_arn
  worker_task_role_arn       = module.iam.worker_task_role_arn
  # Phase 15 D-03 change set 2: the embedder service (third runtime service), max 4, step scaling.
  embedder_task_role_arn = module.iam.embedder_task_role_arn
  embedder_environment   = local.embedder_environment
  # The queue contract the embedder checks at startup, from the messaging module (one source).
  embedder_visibility_timeout_seconds = module.messaging.visibility_timeout_seconds
  embedder_max_receive_count          = module.messaging.max_receive_count
  embedder_max_tasks                  = var.embedder_max_tasks
  embedder_max_requests_per_minute    = var.embedder_max_requests_per_minute
  container_insights                  = var.container_insights
  worker_backlog_scaling_enabled      = var.worker_backlog_scaling_enabled
  log_group_names                     = module.observability.log_group_names
  queue_name                          = module.messaging.queue_name
  api_environment                     = local.api_environment
  worker_environment                  = local.worker_environment
  http_port                           = var.http_port
  api_min_tasks                       = var.api_min_tasks
  api_max_tasks                       = var.api_max_tasks
  worker_min_tasks                    = var.worker_min_tasks
  worker_max_tasks                    = var.worker_max_tasks
  api_command                         = var.api_command
  worker_command                      = var.worker_command
  api_target_group_arn                = module.alb.target_group_arn

  loader_task_role_arns = {
    graph  = module.iam.graph_loader_role_arn
    run    = module.iam.run_loader_role_arn
    vector = module.iam.vector_loader_role_arn
  }
  loader_environment = local.loader_environment
  loader_commands    = var.loader_commands

  # Phase 15 infra-a7: the one-off read-only graph count task (reader endpoint, its own read role, no writer role).
  graph_count_enabled       = true
  graph_count_task_role_arn = module.iam.graph_count_role_arn
  graph_count_environment   = local.graph_count_environment
}

module "emr" {
  source = "../emr"

  name_prefix                = local.name_prefix
  environment                = var.environment
  permissions_boundary_arn   = var.permissions_boundary_arn
  run_scope                  = var.run_scope
  region                     = var.region
  kms_key_arn                = module.kms.key_arn
  raw_bucket_arn             = module.data_lake.raw_bucket_arn
  curated_bucket_arn         = module.data_lake.curated_bucket_arn
  artifact_bucket_arn        = module.data_lake.artifact_bucket_arn
  artifact_bucket_name       = module.data_lake.artifact_bucket_name
  hadoop_release_label       = var.emr_hadoop_release_label
  spark_release_label        = var.emr_spark_release_label
  hadoop_java_home           = var.emr_hadoop_java_home
  hadoop_core_instance_count = var.emr_hadoop_core_instance_count
  spark_core_instance_count  = var.emr_spark_core_instance_count
  instance_type              = var.emr_instance_type
  max_total_instances        = var.emr_max_total_instances
  max_vcpus                  = var.emr_max_vcpus

  allow_adjudication_bedrock        = var.allow_adjudication_bedrock
  adjudication_inference_profile_id = var.adjudication_inference_profile_id
  adjudication_foundation_model_id  = var.adjudication_foundation_model_id
  adjudication_destination_regions  = var.adjudication_destination_regions
}

module "pipeline" {
  source = "../pipeline"

  name_prefix              = local.name_prefix
  environment              = var.environment
  permissions_boundary_arn = var.permissions_boundary_arn
  region                   = var.region
  required_tags            = var.required_tags

  emr = {
    instance_type        = module.emr.instance_type
    max_total_instances  = module.emr.max_total_instances
    idle_timeout_seconds = module.emr.idle_timeout_seconds
    service_role_arn     = module.emr.service_role_arn
    service_role_name    = module.emr.service_role_name
    bootstrap_script_uri = module.emr.bootstrap_script_uri
    log_uri              = module.emr.log_uri
  }
  emr_hadoop = {
    release_label               = module.emr.hadoop_release_label
    core_instance_count         = module.emr.hadoop_core_instance_count
    ec2_role_arn                = module.emr.ec2_role_arn
    instance_profile_name       = module.emr.instance_profile_name
    security_configuration_name = module.emr.security_configuration_name
    java_home                   = module.emr.hadoop_java_home
  }
  emr_spark = {
    release_label               = module.emr.spark_release_label
    core_instance_count         = module.emr.spark_core_instance_count
    ec2_role_arn                = module.emr.spark_ec2_role_arn
    instance_profile_name       = module.emr.spark_instance_profile_name
    security_configuration_name = module.emr.spark_security_configuration_name
  }
  curated_bucket_arn            = module.data_lake.curated_bucket_arn
  kms_key_arn                   = module.kms.key_arn
  emr_subnet_id                 = module.network.app_subnet_ids[0]
  emr_master_security_group_id  = module.network.sg_emr_master_id
  emr_core_security_group_id    = module.network.sg_emr_core_id
  emr_service_security_group_id = module.network.sg_emr_service_id

  subnet_ids                      = module.network.app_subnet_ids
  loader_security_group_id        = module.network.sg_loader_id
  ecs_cluster_arn                 = module.ecs.cluster_arn
  ecs_cluster_name                = module.ecs.cluster_name
  execution_role_arn              = module.iam.execution_role_arn
  loader_role_arns                = { graph = module.iam.graph_loader_role_arn, run = module.iam.run_loader_role_arn, vector = module.iam.vector_loader_role_arn }
  loader_task_definition_arns     = module.ecs.loader_task_definition_arns
  loader_task_definition_families = module.ecs.loader_task_definition_families
  loader_container_names          = module.ecs.loader_container_names
  log_group_arn                   = module.observability.pipeline_log_group_arn

  vector_max_requests_per_minute = var.vector_max_requests_per_minute
  vector_holdout_modulus         = var.vector_holdout_modulus
}

# A second, render-only instance of the pipeline module with WELL-FORMED PLACEHOLDER inputs in place of every value that
# is created in the same apply (cluster, role and task-definition ARNs, log group, subnets, security groups). It creates
# nothing; its definition_json is known at plan time, so scripts/plan.sh can send it to the Step Functions API
# (validate-state-machine-definition) even when the real definition is unknown until apply (it always is on a session
# create plan). The definition code is the SAME module code: only values differ, never fields (infra-a12 review 08).
module "pipeline_render" {
  source = "../pipeline"

  render_only              = true
  name_prefix              = local.name_prefix
  environment              = var.environment
  permissions_boundary_arn = var.permissions_boundary_arn
  region                   = var.region
  required_tags            = var.required_tags

  emr = {
    instance_type        = "m5.xlarge"
    max_total_instances  = var.emr_max_total_instances
    idle_timeout_seconds = 1800
    service_role_arn     = "arn:aws:iam::000000000000:role/placeholder-emr-service"
    service_role_name    = "placeholder-emr-service"
    bootstrap_script_uri = "s3://placeholder-bucket/emr-code/bootstrap.sh"
    log_uri              = "s3://placeholder-bucket/logs/"
  }
  emr_hadoop = {
    release_label               = var.emr_hadoop_release_label
    core_instance_count         = var.emr_hadoop_core_instance_count
    ec2_role_arn                = "arn:aws:iam::000000000000:role/placeholder-emr-ec2"
    instance_profile_name       = "placeholder-emr-ec2"
    security_configuration_name = "placeholder-emr-security"
    java_home                   = var.emr_hadoop_java_home
  }
  emr_spark = {
    release_label               = var.emr_spark_release_label
    core_instance_count         = var.emr_spark_core_instance_count
    ec2_role_arn                = "arn:aws:iam::000000000000:role/placeholder-emr-ec2-spark"
    instance_profile_name       = "placeholder-emr-ec2-spark"
    security_configuration_name = "placeholder-emr-security-s"
  }
  curated_bucket_arn            = "arn:aws:s3:::placeholder-curated"
  kms_key_arn                   = "arn:aws:kms:us-east-1:000000000000:key/00000000-0000-0000-0000-000000000000"
  emr_subnet_id                 = "subnet-00000000"
  emr_master_security_group_id  = "sg-00000000"
  emr_core_security_group_id    = "sg-00000001"
  emr_service_security_group_id = "sg-00000002"

  subnet_ids                      = ["subnet-00000000"]
  loader_security_group_id        = "sg-00000003"
  ecs_cluster_arn                 = "arn:aws:ecs:us-east-1:000000000000:cluster/placeholder"
  ecs_cluster_name                = "placeholder"
  execution_role_arn              = "arn:aws:iam::000000000000:role/placeholder-exec"
  loader_role_arns                = { graph = "arn:aws:iam::000000000000:role/placeholder-g", run = "arn:aws:iam::000000000000:role/placeholder-r", vector = "arn:aws:iam::000000000000:role/placeholder-v" }
  loader_task_definition_arns     = { graph = "arn:aws:ecs:us-east-1:000000000000:task-definition/placeholder-g:1", run = "arn:aws:ecs:us-east-1:000000000000:task-definition/placeholder-r:1", vector = "arn:aws:ecs:us-east-1:000000000000:task-definition/placeholder-v:1" }
  loader_task_definition_families = { graph = "placeholder-g", run = "placeholder-r", vector = "placeholder-v" }
  loader_container_names          = { graph = "graph-loader", run = "run-loader", vector = "vector-loader" }
  log_group_arn                   = "arn:aws:logs:us-east-1:000000000000:log-group:/placeholder"

  vector_max_requests_per_minute = var.vector_max_requests_per_minute
  vector_holdout_modulus         = var.vector_holdout_modulus
}

module "monitoring" {
  source = "../monitoring"

  name_prefix                = local.name_prefix
  region                     = var.region
  alarm_actions              = module.observability.alarm_actions
  cluster_name               = module.ecs.cluster_name
  api_service_name           = module.ecs.api_service_name
  worker_service_name        = module.ecs.worker_service_name
  embedder_service_name      = module.ecs.embedder_service_name
  alb_arn_suffix             = module.alb.alb_arn_suffix
  target_group_arn_suffix    = module.alb.target_group_arn_suffix
  queue_name                 = module.messaging.queue_name
  dlq_name                   = module.messaging.dlq_name
  neptune_cluster_identifier = module.neptune.cluster_id
  neptune_max_ncu            = var.neptune_max_ncu
  table_names                = module.dynamodb.table_names
  state_machine_arn          = module.pipeline.state_machine_arn
  embedding_model_id         = var.embedding_model_id
  synthesis_model_id         = var.synthesis_model_id
}

# SSM port-forwarding target for demo access to the internal ALB (phase-11 D-03 item 1).
module "demo_access" {
  source = "../demo_access"
  count  = var.enable_demo_access ? 1 : 0

  name_prefix              = local.name_prefix
  permissions_boundary_arn = var.permissions_boundary_arn
  subnet_id                = module.network.app_subnet_ids[0]
  security_group_id        = module.network.sg_client_id
  kms_key_arn              = module.kms.key_arn
}
