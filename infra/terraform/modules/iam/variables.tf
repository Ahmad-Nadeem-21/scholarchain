variable "name_prefix" {
  description = "scholarchain-<env>-<scope>; role names are <name_prefix>-<role>."
  type        = string
}

variable "permissions_boundary_arn" {
  description = "ARN of the environment's stack permissions-boundary policy (bootstrap output permissions_boundary_arn). Set on every role of this module."
  type        = string
}

variable "environment" {
  description = "Approved environment (dev or staging)."
  type        = string
}

variable "run_scope" {
  description = "Run scope (bounded or full)."
  type        = string
}

variable "region" {
  description = "AWS Region (ARN construction)."
  type        = string
}

variable "kms_key_arn" {
  description = "Environment KMS key ARN."
  type        = string
}

variable "curated_bucket_arn" {
  description = "Curated bucket ARN."
  type        = string
}

variable "artifact_bucket_arn" {
  description = "Artifact bucket ARN."
  type        = string
}

variable "table_arns" {
  description = "DynamoDB table ARNs by logical name (run-ledger, entity-link-cache, artifact-registry, query-session, evidence-bundle)."
  type        = map(string)
}

variable "queue_arn" {
  description = "Embedding work queue ARN."
  type        = string
}

variable "vector_index_arns" {
  description = "S3 Vectors index ARNs by index type (the five indexes of this scope)."
  type        = map(string)
}

variable "neptune_cluster_resource_id" {
  description = "Neptune cluster resource ID for the neptune-db IAM resource ARN."
  type        = string
}

variable "api_auth_secret_arn" {
  description = "ARN of the API auth secret container (value is set outside Terraform)."
  type        = string
}

variable "ecr_repository_arn" {
  description = "Services repository ARN."
  type        = string
}

variable "log_group_arns" {
  description = "CloudWatch log group ARNs by service."
  type        = map(string)
}

variable "ecs_cluster_name" {
  description = "ECS cluster name (deploy role resource scope)."
  type        = string
}

variable "synthesis_inference_profile_id" {
  description = "Geographic inference profile for synthesis and entity-resolution adjudication (Phase 10 D-02 C-8)."
  type        = string
  default     = "us.anthropic.claude-haiku-5-5"
}

variable "synthesis_foundation_model_id" {
  description = "Foundation model behind the profile."
  type        = string
  default     = "anthropic.claude-haiku-5-5"
}

variable "synthesis_destination_regions" {
  description = "Destination Regions of the US profile when called from us-east-1 (model card: us-east-1, us-east-2, us-west-2)."
  type        = list(string)
  default     = ["us-east-1", "us-east-2", "us-west-2"]
}

variable "embedding_model_id" {
  description = "Embedding model (Phase 10 D-02 C-8)."
  type        = string
  default     = "amazon.titan-embed-text-v2:0"
}

variable "pipeline_state_machine_name" {
  description = "Name of the bounded-pipeline state machine (the deploy role may start it). Null grants no Step Functions action."
  type        = string
  default     = null
}

variable "deploy_trusted_principal_arns" {
  description = "IAM principals allowed to assume the application deployment role. Empty creates no deploy role."
  type        = list(string)
  default     = []
}
