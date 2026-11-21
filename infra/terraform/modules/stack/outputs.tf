# Outputs named as in integration contract section 5 (tf:<output_name>). No secret value is an
# output; the auth secret appears as an ARN only.

output "raw_bucket_name" {
  description = "tf:raw_bucket_name (SCHOLARCHAIN_RAW_BUCKET)."
  value       = module.data_lake.raw_bucket_name
}

output "curated_bucket_name" {
  description = "tf:curated_bucket_name (SCHOLARCHAIN_CURATED_BUCKET)."
  value       = module.data_lake.curated_bucket_name
}

output "artifact_bucket_name" {
  description = "tf:artifact_bucket_name (SCHOLARCHAIN_ARTIFACT_BUCKET)."
  value       = module.data_lake.artifact_bucket_name
}

output "vector_bucket_name" {
  description = "tf:vector_bucket_name (SCHOLARCHAIN_VECTOR_BUCKET)."
  value       = module.s3_vectors.vector_bucket_name
}

output "vector_index_arns" {
  description = "tf:vector_index_arns, by index type."
  value       = module.s3_vectors.index_arns
}

output "dynamodb_table_prefix" {
  description = "SCHOLARCHAIN_DYNAMODB_TABLE_PREFIX."
  value       = module.dynamodb.table_prefix
}

output "dynamodb_table_names" {
  description = "DynamoDB table names by logical name."
  value       = module.dynamodb.table_names
}

output "neptune_cluster_resource_id" {
  description = "tf:neptune_cluster_resource_id."
  value       = module.neptune.cluster_resource_id
}

output "neptune_reader_endpoint" {
  description = "tf:neptune_reader_endpoint (host); SCHOLARCHAIN_NEPTUNE_ENDPOINT is host:port."
  value       = module.neptune.reader_endpoint
}

output "neptune_endpoint_with_port" {
  description = "Value for SCHOLARCHAIN_NEPTUNE_ENDPOINT."
  value       = "${module.neptune.reader_endpoint}:${module.neptune.port}"
}

output "neptune_reader_role_arn" {
  description = "tf:neptune_reader_role_arn (SCHOLARCHAIN_NEPTUNE_READER_ROLE_ARN): the api task role."
  value       = module.iam.api_task_role_arn
}

output "neptune_loader_role_arn" {
  description = "tf:neptune_loader_role_arn (SCHOLARCHAIN_NEPTUNE_WRITER_ROLE_ARN): the graph loader role."
  value       = module.iam.graph_loader_role_arn
}

output "neptune_bulk_load_role_arn" {
  description = "Cluster-associated bulk-load role ARN (the loader request names it)."
  value       = module.neptune.bulk_load_role_arn
}

output "neptune_staging_prefix" {
  description = "Bulk-load staging prefix in the curated bucket."
  value       = module.neptune.staging_prefix
}

output "embedding_queue_url" {
  description = "tf:embedding_queue_url (SCHOLARCHAIN_EMBEDDING_QUEUE_URL)."
  value       = module.messaging.queue_url
}

output "embedding_queue_arn" {
  description = "tf:embedding_queue_arn."
  value       = module.messaging.queue_arn
}

output "embedding_dlq_url" {
  description = "Embedding dead-letter queue URL."
  value       = module.messaging.dlq_url
}

output "api_auth_secret_arn" {
  description = "tf:api_auth_secret_arn (SCHOLARCHAIN_API_AUTH_SECRET_ARN). ARN only; the container has no value until the human sets it."
  value       = module.api_auth.secret_arn
}

output "api_auth_secret_name" {
  description = "API auth secret name (for the human's put-secret-value command)."
  value       = module.api_auth.secret_name
}

output "smoke_token_secret_arn" {
  description = "tf:smoke_token_secret_arn: ARN of the smoke-test token secret container (dev only; null elsewhere). ARN only; no role may read the value, the human uses the SSO profile."
  value       = one(module.smoke_token[*].secret_arn)
}

output "smoke_token_secret_name" {
  description = "Smoke-test token secret name (dev only; null elsewhere)."
  value       = one(module.smoke_token[*].secret_name)
}

output "kms_key_arn" {
  description = "tf:kms_key_arn."
  value       = module.kms.key_arn
}

output "ecr_repository_url" {
  description = "ECR repository URL (image = url:<git sha>)."
  value       = module.ecr.repository_url
}

output "ecs_cluster_name" {
  description = "ECS cluster name."
  value       = module.ecs.cluster_name
}

output "api_service_name" {
  description = "api service name."
  value       = module.ecs.api_service_name
}

output "worker_service_name" {
  description = "embedding-worker service name."
  value       = module.ecs.worker_service_name
}

output "evaluation_flag_by_service" {
  description = "SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED as set in each task environment (null = not set). Only the api carries it; pinned by the terraform tests."
  value = {
    api      = lookup(local.api_environment, "SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED", null)
    worker   = lookup(local.worker_environment, "SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED", null)
    embedder = lookup(local.embedder_environment, "SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED", null)
    loader   = lookup(local.loader_environment, "SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED", null)
  }
}

output "embedder_service_name" {
  description = "embedder service name (Phase 15: the third runtime service, step scaling 0 to 4 on the embedding queue backlog)."
  value       = module.ecs.embedder_service_name
}

output "embedder_scaling" {
  description = "Embedder scaling bounds, alarm names and cooldowns."
  value       = module.ecs.embedder_scaling
}

output "api_internal_dns_name" {
  description = "Internal DNS name of the api service (Cloud Map, in-VPC only)."
  value       = module.ecs.service_discovery_name
}

output "alb_dns_name" {
  description = "Internal ALB DNS name (resolves to private addresses; reach it through SSM port forwarding or from in-VPC clients)."
  value       = module.alb.dns_name
}

output "alb_listener_port" {
  description = "Internal ALB listener port (80 without a certificate, 443 with one)."
  value       = module.alb.listener_port
}

output "alb_routing_policy" {
  description = "The built load balancer routing policy (internal flag, default 404, forwarded paths)."
  value       = module.alb.routing_policy
}

output "demo_access_instance_id" {
  description = "SSM port-forwarding target instance ID (null when demo access is off)."
  value       = one(module.demo_access[*].instance_id)
}

output "pipeline_state_machine_arn" {
  description = "Bounded pipeline state machine ARN (scripts/run-bounded-pipeline.sh starts it)."
  value       = module.pipeline.state_machine_arn
}

output "emr_log_uri" {
  description = "EMR LogUri."
  value       = module.emr.log_uri
}

output "graph_windows" {
  description = "The served graph windows the api, worker, embedder and loaders get (empty if not set). scripts/run-bounded-pipeline.sh prepare requires the Spark GRAPH_WINDOWS parameter to equal it."
  value       = var.graph_windows
}

output "emr_max_total_instances" {
  description = "Deployed EMR instance ceiling, primary included. scripts/run-bounded-pipeline.sh compares --approved-instances with it."
  value       = module.emr.max_total_instances
}

output "emr_adjudication_config" {
  description = "The EMR adjudication Bedrock grant settings in effect (gate, inference profile, foundation model, destination Regions)."
  value       = module.emr.adjudication_config
}

output "emr_max_total_vcpus" {
  description = "vCPUs of the EMR cluster at its largest (emr_max_total_instances x the vCPUs of the instance type)."
  value       = module.emr.max_total_vcpus
}

output "emr_code_prefix_uri" {
  description = "s3:// prefix for the Hadoop and Spark job jars."
  value       = module.emr.code_prefix_uri
}

output "enqueue_task_definition_family" {
  description = "Family of the one-off EnqueueMain task (vector loader task role); run with aws ecs run-task and a command override."
  value       = module.ecs.enqueue_task_definition_family
}

output "graph_count_task_definition_family" {
  description = "Family of the one-off GraphCountMain task (read-only graph counts)."
  value       = module.ecs.graph_count_task_definition_family
}

output "graph_count_container_name" {
  description = "Container name of the GraphCountMain task."
  value       = module.ecs.graph_count_container_name
}

output "graph_count_environment" {
  description = "Environment entries of the GraphCountMain container."
  value       = module.ecs.graph_count_environment
}

output "graph_count_role_arn" {
  description = "Task role of the GraphCountMain task."
  value       = module.iam.graph_count_role_arn
}

output "enqueue_container_name" {
  description = "Container name of the EnqueueMain task."
  value       = module.ecs.enqueue_container_name
}

output "loader_task_definition_arns" {
  description = "Loader task definition ARNs by loader (graph, run, vector)."
  value       = module.ecs.loader_task_definition_arns
}

output "loader_subnet_ids" {
  description = "Private application subnet IDs the loader one-off tasks run in (the same subnets the pipeline state machine uses)."
  value       = module.network.app_subnet_ids
}

output "loader_security_group_id" {
  description = "Security group of the loader one-off tasks (egress only; no ingress)."
  value       = module.network.sg_loader_id
}

output "loader_entry_points" {
  description = "Container entry point of each loader task definition (graph, run, vector)."
  value       = module.ecs.loader_entry_points
}

output "access_log_bucket_name" {
  description = "Access-log bucket (S3 server access logs and ALB logs)."
  value       = module.access_logs.bucket_name
}

output "alarm_topic_arn" {
  description = "Alarm SNS topic ARN."
  value       = module.observability.alarm_topic_arn
}

output "stateful_protection" {
  description = "Which stateful resources are the prevent_destroy variant, derived from the resources that exist (staging: all true; dev: all false)."
  value = {
    kms     = module.kms.protected
    buckets = module.data_lake.protected
    tables  = module.dynamodb.protected
    vectors = module.s3_vectors.protected
    ecr     = module.ecr.protected
    # The ACTUAL resource attributes (12b review m3), not the input variable: Neptune
    # deletion_protection, every DynamoDB table's deletion_protection_enabled (all five must agree,
    # so the value is false if any table differs), the ALB enable_deletion_protection.
    neptune           = module.neptune.deletion_protection
    neptune_skip_snap = module.neptune.skip_final_snapshot
    # Phase 15 D-08 item 1: the snapshot the cluster is restored from (null = empty cluster).
    neptune_restored_from = module.neptune.snapshot_identifier
    dynamodb              = alltrue(values(module.dynamodb.deletion_protection))
    dynamodb_any          = anytrue(values(module.dynamodb.deletion_protection))
    alb                   = module.alb.deletion_protection
    endpoints             = module.network.endpoint_az_count
  }
}

output "role_permissions_boundaries" {
  description = "permissions_boundary attribute of EVERY IAM role of the stack, by role. The terraform tests assert each equals the bootstrap boundary ARN."
  value = merge(concat(
    [
      module.iam.role_permissions_boundaries,
      module.emr.role_permissions_boundaries,
      module.pipeline.role_permissions_boundaries,
      module.network.role_permissions_boundaries,
      module.neptune.role_permissions_boundaries,
    ],
    [for m in module.demo_access : m.role_permissions_boundaries],
  )...)
}

output "s3_endpoint_delete_resources" {
  description = "Object ARNs on which the S3 gateway endpoint policy allows s3:DeleteObject (job output prefixes only)."
  value       = module.network.s3_endpoint_delete_resources
}

output "interface_endpoint_count" {
  description = "Interface VPC endpoints created (billed per endpoint per AZ)."
  value       = module.network.interface_endpoint_count
}

output "role_arns" {
  description = "Runtime, loader and deployment role ARNs."
  value = {
    execution     = module.iam.execution_role_arn
    api           = module.iam.api_task_role_arn
    worker        = module.iam.worker_task_role_arn
    embedder      = module.iam.embedder_task_role_arn
    graph_loader  = module.iam.graph_loader_role_arn
    run_loader    = module.iam.run_loader_role_arn
    vector_loader = module.iam.vector_loader_role_arn
    deploy        = module.iam.deploy_role_arn
  }
}

output "environment_variables_api" {
  description = "Environment entries given to the api container (names and non-secret values)."
  value       = local.api_environment
}

output "environment_variables_loader" {
  description = "Environment entries given to the loader task containers (names and non-secret values): the common entries plus the Neptune endpoint, the loader process role and the bulk-load role ARN."
  value       = local.loader_environment
}

output "environment_variables_worker" {
  description = "Environment entries given to the embedding-worker container (names and non-secret values)."
  value       = local.worker_environment
}

output "pipeline_definition_render" {
  description = "The pipeline state machine definition built with well-formed placeholder inputs (known at plan time). scripts/plan.sh validates it with the Step Functions API when the real definition is unknown until apply; it is the same module code, so it has the same fields."
  value       = module.pipeline_render.definition_json
}
