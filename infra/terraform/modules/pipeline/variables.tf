variable "name_prefix" {
  description = "scholarchain-<env>-<scope>; the state machine is <name_prefix>-pipeline."
  type        = string
}

variable "environment" {
  description = "Approved environment (dev or staging)."
  type        = string
}

variable "permissions_boundary_arn" {
  description = "ARN of the environment's stack permissions-boundary policy (bootstrap output permissions_boundary_arn). Set on every role of this module."
  type        = string
}

variable "region" {
  description = "AWS Region."
  type        = string
}

variable "required_tags" {
  description = "Required tag set (Project, Environment, RunScope, Owner, ManagedBy, Contract). Passed to RunJobFlow because provider default_tags do not reach the EMR cluster."
  type        = map(string)
}

variable "emr" {
  description = "Outputs of modules/emr that the cluster definition uses."
  type = object({
    release_label               = string
    instance_type               = string
    core_instance_count         = number
    max_total_instances         = number
    idle_timeout_seconds        = number
    service_role_arn            = string
    service_role_name           = string
    ec2_role_arn                = string
    instance_profile_name       = string
    security_configuration_name = string
    bootstrap_script_uri        = string
    log_uri                     = string
  })
}

variable "curated_bucket_arn" {
  description = "Curated bucket ARN: the FindGraphRun state lists the Spark run directory of the loader size under graph/env=<env>/ (s3:ListBucket on this bucket, prefix-conditioned)."
  type        = string
}

variable "kms_key_arn" {
  description = "Environment KMS key ARN: the ReadRunPointer state decrypts the SSE-KMS run pointer object (kms:Decrypt)."
  type        = string
}

variable "emr_subnet_id" {
  description = "Private application subnet for the EMR cluster (the first one, the endpoint Availability Zone)."
  type        = string
}

variable "emr_master_security_group_id" {
  description = "EMR primary node security group."
  type        = string
}

variable "emr_core_security_group_id" {
  description = "EMR core and task node security group."
  type        = string
}

variable "emr_service_security_group_id" {
  description = "EMR service access security group."
  type        = string
}

variable "subnet_ids" {
  description = "Private application subnets for the loader tasks."
  type        = list(string)
}

variable "loader_security_group_id" {
  description = "Loader task security group."
  type        = string
}

variable "ecs_cluster_arn" {
  description = "ECS cluster ARN."
  type        = string
}

variable "ecs_cluster_name" {
  description = "ECS cluster name."
  type        = string
}

variable "execution_role_arn" {
  description = "ECS task execution role ARN (passed to the loader tasks)."
  type        = string
}

variable "loader_role_arns" {
  description = "Loader task role ARNs by loader (graph, run, vector)."
  type        = map(string)
}

variable "loader_task_definition_arns" {
  description = "Loader task definition ARNs by loader (graph, run, vector)."
  type        = map(string)
}

variable "loader_task_definition_families" {
  description = "Loader task definition families by loader."
  type        = map(string)
}

variable "loader_container_names" {
  description = "Loader container names by loader."
  type        = map(string)
}

variable "log_group_arn" {
  description = "CloudWatch log group ARN for state machine execution logs."
  type        = string
}

variable "cluster_start_timeout_seconds" {
  description = "Timeout for EMR cluster creation."
  type        = number
  default     = 1800
}

variable "step_timeout_seconds" {
  description = "Timeout for each EMR step (Hadoop, Spark). A bounded run; raising it is a cost decision."
  type        = number
  default     = 7200
}

variable "sizes_timeout_seconds" {
  description = "Timeout of the whole RunSizes Map state (every size, Hadoop + ER + Spark each). Default 18000 (5 h) inside the 6 h S1 wall-clock limit (Phase 15 D-01); raising it is a cost decision."
  type        = number
  default     = 18000
}

variable "terminate_timeout_seconds" {
  description = "Timeout for EMR cluster termination."
  type        = number
  default     = 900
}

variable "loader_timeout_seconds" {
  description = "Timeout for each loader task."
  type        = number
  default     = 3600
}
