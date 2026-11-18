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
  description = "Skip the final Neptune snapshot on deletion. The stack passes !(protect_stateful || keep_final_snapshot): true in dev by default (session teardown leaves no snapshot behind; phase-11 D-04 m5), false in staging (a unique final snapshot is kept) and false in a dev S1 session deployed with keep_final_snapshot = true (Phase 15 D-08 item 1). The value is read from STATE at destroy time, so it must be right in the plan that creates the cluster."
  type        = bool
}

variable "snapshot_identifier" {
  description = "Restore the cluster from this Neptune cluster snapshot (name or ARN) instead of creating an empty one (Phase 15 D-08 item 1: S2 restores the final snapshot S1's session teardown kept). Null (default) creates an empty cluster. Must be a scholarchain-<env>- snapshot of this environment's cluster, encrypted with kms_key_arn. skip_final_snapshot is decided separately by the stack (keep_final_snapshot)."
  type        = string
  default     = null

  validation {
    condition     = var.snapshot_identifier == null ? true : can(regex("^(arn:aws:rds:[a-z0-9-]+:[0-9]{12}:cluster-snapshot:)?scholarchain-(dev|staging)-[a-z0-9-]{1,200}$", var.snapshot_identifier))
    error_message = "snapshot_identifier must be null or the name (or ARN) of a scholarchain-<env>- Neptune cluster snapshot."
  }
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
  description = "Explicit four-part Neptune engine version (never the engine default). The cluster parameter group family is DERIVED from it (local.parameter_group_family: 1.4.x gives neptune1.4, 1.3.x gives neptune1.3), so the two cannot drift. Only the 1.3 and 1.4 lines are accepted: 1.5.0.0 moves Gremlin to TinkerPop 3.8 with changed step semantics and needs a reviewed change. Verify availability in the Region with `aws neptune describe-db-engine-versions --engine neptune` before the first apply."
  type        = string
  default     = "1.4.8.1"

  validation {
    condition     = can(regex("^1\\.[34]\\.[0-9]+\\.[0-9]+$", var.engine_version))
    error_message = "engine_version must be an explicit four-part version of the 1.3 or 1.4 line (for example 1.4.8.1); the engine default and the 1.5 line are not accepted."
  }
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
