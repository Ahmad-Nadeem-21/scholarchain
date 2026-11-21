output "contract_outputs" {
  description = "Outputs named as in integration contract section 5. No secret value."
  value = {
    raw_bucket_name                    = module.stack.raw_bucket_name
    curated_bucket_name                = module.stack.curated_bucket_name
    artifact_bucket_name               = module.stack.artifact_bucket_name
    vector_bucket_name                 = module.stack.vector_bucket_name
    vector_index_arns                  = module.stack.vector_index_arns
    dynamodb_table_prefix              = module.stack.dynamodb_table_prefix
    dynamodb_table_names               = module.stack.dynamodb_table_names
    neptune_cluster_resource_id        = module.stack.neptune_cluster_resource_id
    neptune_reader_endpoint            = module.stack.neptune_reader_endpoint
    neptune_endpoint_with_port         = module.stack.neptune_endpoint_with_port
    neptune_reader_role_arn            = module.stack.neptune_reader_role_arn
    neptune_loader_role_arn            = module.stack.neptune_loader_role_arn
    neptune_bulk_load_role_arn         = module.stack.neptune_bulk_load_role_arn
    neptune_staging_prefix             = module.stack.neptune_staging_prefix
    embedding_queue_url                = module.stack.embedding_queue_url
    embedding_queue_arn                = module.stack.embedding_queue_arn
    embedding_dlq_url                  = module.stack.embedding_dlq_url
    api_auth_secret_arn                = module.stack.api_auth_secret_arn
    kms_key_arn                        = module.stack.kms_key_arn
    ecr_repository_url                 = module.stack.ecr_repository_url
    ecs_cluster_name                   = module.stack.ecs_cluster_name
    api_service_name                   = module.stack.api_service_name
    worker_service_name                = module.stack.worker_service_name
    embedder_service_name              = module.stack.embedder_service_name
    api_internal_dns_name              = module.stack.api_internal_dns_name
    api_auth_secret_name               = module.stack.api_auth_secret_name
    smoke_token_secret_arn             = module.stack.smoke_token_secret_arn
    smoke_token_secret_name            = module.stack.smoke_token_secret_name
    alb_dns_name                       = module.stack.alb_dns_name
    alb_listener_port                  = module.stack.alb_listener_port
    demo_access_instance_id            = module.stack.demo_access_instance_id
    pipeline_state_machine_arn         = module.stack.pipeline_state_machine_arn
    emr_log_uri                        = module.stack.emr_log_uri
    emr_code_prefix_uri                = module.stack.emr_code_prefix_uri
    emr_max_total_instances            = module.stack.emr_max_total_instances
    graph_windows                      = module.stack.graph_windows
    emr_max_total_vcpus                = module.stack.emr_max_total_vcpus
    loader_task_definition_arns        = module.stack.loader_task_definition_arns
    enqueue_task_definition_family     = module.stack.enqueue_task_definition_family
    enqueue_container_name             = module.stack.enqueue_container_name
    graph_count_task_definition_family = module.stack.graph_count_task_definition_family
    graph_count_container_name         = module.stack.graph_count_container_name
    loader_subnet_ids                  = module.stack.loader_subnet_ids
    loader_security_group_id           = module.stack.loader_security_group_id
    access_log_bucket_name             = module.stack.access_log_bucket_name
    alarm_topic_arn                    = module.stack.alarm_topic_arn
    role_arns                          = module.stack.role_arns
  }
}

output "emr_adjudication_config" {
  description = "The EMR adjudication Bedrock grant settings in effect (gate, inference profile, foundation model, destination Regions)."
  value       = module.stack.emr_adjudication_config
}

output "embedder_scaling" {
  description = "Embedder scaling bounds (min 0, max 4), step-scaling alarm names and cooldowns."
  value       = module.stack.embedder_scaling
}

output "loader_entry_points" {
  description = "Container entry point of each loader task definition (graph, run, vector); the command is supplied per run-task override."
  value       = module.stack.loader_entry_points
}

output "environment_variables_api" {
  description = "Environment entries given to the api container."
  value       = module.stack.environment_variables_api
}

output "environment_variables_loader" {
  description = "Environment entries given to the loader task containers."
  value       = module.stack.environment_variables_loader
}

output "environment_variables_worker" {
  description = "Environment entries given to the embedding-worker container."
  value       = module.stack.environment_variables_worker
}

output "stateful_protection" {
  description = "Which stateful resources carry prevent_destroy or deletion protection, and the interface-endpoint AZ count (derived from the resources that exist)."
  value       = module.stack.stateful_protection
}

output "alb_routing_policy" {
  description = "The built internal load balancer routing policy (internal flag, default 404, forwarded paths)."
  value       = module.stack.alb_routing_policy
}

output "role_permissions_boundaries" {
  description = "permissions_boundary attribute of every IAM role of the stack, by role (pinned by tests/permissions_boundary.tftest.hcl)."
  value       = module.stack.role_permissions_boundaries
}

output "s3_endpoint_delete_resources" {
  description = "Object ARNs on which the S3 gateway endpoint policy allows s3:DeleteObject (job output prefixes only)."
  value       = module.stack.s3_endpoint_delete_resources
}

output "evaluation_flag_by_service" {
  description = "SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED per task environment (api only; null = not set)."
  value       = module.stack.evaluation_flag_by_service
}

output "pipeline_definition_render" {
  description = "The pipeline state machine definition with placeholder inputs (known at plan time); scripts/plan.sh validates it with the Step Functions API."
  value       = module.stack.pipeline_definition_render
}

output "graph_count_task" {
  description = "The one-off read-only GraphCountMain task (Phase 15 infra-a7): family, container, task role and the exact container environment (reader endpoint, reader role, no writer role)."
  value = {
    family      = module.stack.graph_count_task_definition_family
    container   = module.stack.graph_count_container_name
    role_arn    = module.stack.graph_count_role_arn
    environment = module.stack.graph_count_environment
  }
}
