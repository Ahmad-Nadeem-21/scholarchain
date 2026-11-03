variable "name_prefix" {
  description = "scholarchain-<env>-<scope>; the cluster identifier is <name_prefix>-graph."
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

variable "permissions_boundary_arn" {
  description = "ARN of the environment's stack permissions-boundary policy (bootstrap output permissions_boundary_arn). Set on every role of this module."
  type        = string
}

variable "skip_final_snapshot" {
  description = "Skip the final Neptune snapshot on deletion. True in dev (session teardown leaves no snapshot behind; phase-11 D-04 m5), false in staging (a unique final snapshot is kept)."
  type        = bool
}

variable "data_subnet_ids" {
  description = "Private data subnet IDs (at least two Availability Zones)."
  type        = list(string)
}

variable "security_group_id" {
  description = "Neptune security group ID (admits only the api and loader groups)."
  type        = string
}

variable "kms_key_arn" {
  description = "Environment KMS key ARN."
  type        = string
}

variable "curated_bucket_arn" {
  description = "Curated bucket ARN (bulk-load staging prefix lives there)."
  type        = string
}

variable "engine_version" {
  description = "Neptune engine version. UNVERIFIED for creation in us-east-1 (a release page exists for 1.4.5.1); check with describe-db-engine-versions before the first plan."
  type        = string
  default     = "1.4.5.1"
}

variable "parameter_group_family" {
  description = "Cluster parameter group family for the engine version (neptune1.3 for engine 1.4.x)."
  type        = string
  default     = "neptune1.3"
}

variable "min_ncu" {
  description = "Minimum Neptune Capacity Units (service minimum 1.0)."
  type        = number
  default     = 1
}

variable "max_ncu" {
  description = "Maximum NCU, a declared scale maximum: raising it is a human gate (docs/agents.md escalation rule 6). Service range 2.5 to 128."
  type        = number
  default     = 4

  validation {
    condition     = var.max_ncu >= 2.5 && var.max_ncu <= 16
    error_message = "max_ncu must be between 2.5 and 16 (a larger value needs a reviewed change to this ceiling)."
  }
}

variable "query_timeout_ms" {
  description = "neptune_query_timeout in milliseconds."
  type        = number
  default     = 120000
}

variable "backup_retention_days" {
  description = "Automated backup retention in days (backup storage up to the cluster size is free)."
  type        = number
  default     = 7
}

variable "deletion_protection" {
  description = "Neptune deletion protection. True for persistent environments (staging); dev sets false so session teardown can remove the cluster (see skip_final_snapshot for the final snapshot)."
  type        = bool
}

variable "port" {
  description = "Neptune port (GraphCredentials default 8182). Must equal the network module neptune_port."
  type        = number
  default     = 8182
}
