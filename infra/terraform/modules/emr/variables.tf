variable "name_prefix" {
  description = "scholarchain-<env>-<scope>."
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
  description = "AWS Region."
  type        = string
}

variable "kms_key_arn" {
  description = "Environment KMS key ARN."
  type        = string
}

variable "raw_bucket_arn" {
  description = "Raw bucket ARN."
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

variable "artifact_bucket_name" {
  description = "Artifact bucket name (bootstrap script, job code, EMR logs)."
  type        = string
}

variable "permissions_boundary_arn" {
  description = "ARN of the environment's stack permissions-boundary policy (bootstrap output permissions_boundary_arn). Set on every role of this module."
  type        = string
}

variable "release_label" {
  description = "EMR release label, pinned. 7.x only: EMR 8.x needs an extra EMR service endpoint in a private VPC."
  type        = string
  default     = "emr-7.10.0"

  validation {
    condition     = can(regex("^emr-7\\.[0-9]+\\.[0-9]+$", var.release_label))
    error_message = "release_label must be a 7.x EMR release such as emr-7.10.0."
  }
}

variable "instance_type" {
  description = "Instance type of the primary and core nodes."
  type        = string
  default     = "m5.xlarge"
}

variable "core_instance_count" {
  description = "Initial core node count."
  type        = number
  default     = 1

  validation {
    condition     = var.core_instance_count >= 1 && var.core_instance_count <= 2
    error_message = "core_instance_count must be 1 or 2."
  }
}

variable "max_total_instances" {
  description = "Hard ceiling on all EMR instances (primary + core). 5 is the approved placeholder (docs/agents.md escalation rule 6); raising it is a human gate. The default is 4 so that 4 x 4 vCPUs fits the 16 vCPU On-Demand Standard quota (phase-12 D-03 item 10)."
  type        = number
  default     = 4

  validation {
    condition     = var.max_total_instances >= 2 && var.max_total_instances <= 5
    error_message = "max_total_instances must be between 2 and 5 (a larger value needs a reviewed change to this ceiling and human approval)."
  }
}

variable "max_vcpus" {
  description = "Ceiling on the vCPUs of the whole cluster at its largest: max_total_instances x the vCPUs of instance_type. 16 is the On-Demand Standard vCPU quota of the account (phase-12 D-03 item 10: a 1 primary + 3 core cluster of 4-vCPU instances). Raising it needs the quota increase and a human decision."
  type        = number
  default     = 16

  validation {
    condition     = var.max_vcpus >= 4 && var.max_vcpus <= 64
    error_message = "max_vcpus must be between 4 and 64 (the quota increase the human requested is 64)."
  }
}

variable "idle_timeout_seconds" {
  description = "Auto-termination idle timeout of the cluster (safety net if the state machine fails before it terminates the cluster)."
  type        = number
  default     = 1800

  validation {
    condition     = var.idle_timeout_seconds >= 60 && var.idle_timeout_seconds <= 7200
    error_message = "idle_timeout_seconds must be between 60 and 7200."
  }
}

variable "allow_adjudication_bedrock" {
  description = "Grant the EMR instance profile the Haiku adjudication Bedrock statements (contract 7.4, only if entity-resolution adjudication runs on EMR). Off by default."
  type        = bool
  default     = false
}

variable "adjudication_inference_profile_id" {
  description = "Haiku inference profile (same as synthesis; Phase 10 D-02 C-8)."
  type        = string
  default     = "us.anthropic.claude-haiku-5-5"
}

variable "adjudication_foundation_model_id" {
  description = "Foundation model behind the profile."
  type        = string
  default     = "anthropic.claude-haiku-5-5"
}

variable "adjudication_destination_regions" {
  description = "Destination Regions of the US profile when called from us-east-1."
  type        = list(string)
  default     = ["us-east-1", "us-east-2", "us-west-2"]
}
