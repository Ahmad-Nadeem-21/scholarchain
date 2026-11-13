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
  description = "EMR release label, pinned: emr-7.x.y, or emr-spark-8.x.y (EMR8-SPECIFIC: the AWS runtime for Apache Spark 8.x, Spark 4 / Scala 2.13, which the Spark 4.0.0 job jar needs; Phase 15 D-01 item 5). The 8.x labels switch on the EMR service endpoint, a security configuration without the EMRFS S3 block, Applications=[Spark] and the extra multipart-upload permissions. If the human's label check fails, set this back to an emr-7.x label (the 8.x pieces switch off with it)."
  type        = string
  default     = "emr-7.10.0"

  validation {
    condition     = can(regex("^(emr-7\\.[0-9]+\\.[0-9]+|emr-spark-8\\.[0-9]+\\.[0-9]+)$", var.release_label))
    error_message = "release_label must be emr-7.x.y (for example emr-7.10.0) or emr-spark-8.x.y (for example emr-spark-8.0.0)."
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
  description = "Hard ceiling on all EMR instances (primary + core). 5 is the approved ceiling (docs/agents.md escalation rule 6); raising it is a human gate. Default 5: with the 64 vCPU On-Demand Standard quota (phase-13 D-02 item 15) 5 x 4 vCPUs = 20 vCPUs fits. Quota fallback (a 16 vCPU quota): max_total_instances = 4 and max_vcpus = 16."
  type        = number
  default     = 5

  validation {
    condition     = var.max_total_instances >= 2 && var.max_total_instances <= 5
    error_message = "max_total_instances must be between 2 and 5 (a larger value needs a reviewed change to this ceiling and human approval)."
  }
}

variable "max_vcpus" {
  description = "Ceiling on the vCPUs of the whole cluster at its largest: max_total_instances x the vCPUs of instance_type. Default 20 (5 x 4-vCPU m5.xlarge) under the approved 64 vCPU On-Demand Standard quota (phase-13 D-02 item 15). Fallback for a 16 vCPU quota: 16 with max_total_instances 4."
  type        = number
  default     = 20

  validation {
    condition     = var.max_vcpus >= 4 && var.max_vcpus <= 64
    error_message = "max_vcpus must be between 4 and 64 (the approved On-Demand Standard vCPU quota is 64)."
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
  description = "Grant the EMR instance profile the adjudication Bedrock statements for the Nova 2 Lite profile (contract 7.4, only if entity-resolution adjudication runs on EMR). Off by default."
  type        = bool
  default     = false
}

variable "adjudication_inference_profile_id" {
  description = "Adjudication inference profile (same as synthesis: Amazon Nova 2 Lite, phase-13 D-02 item 2). Config-only switch-back to Haiku: us.anthropic.claude-haiku-5-5 plus adjudication_foundation_model_id anthropic.claude-haiku-5-5."
  type        = string
  default     = "us.amazon.nova-2-lite-v1:0"
}

variable "adjudication_foundation_model_id" {
  description = "Foundation model behind the profile (Nova 2 Lite: amazon.nova-2-lite-v1:0)."
  type        = string
  default     = "amazon.nova-2-lite-v1:0"
}

variable "adjudication_destination_regions" {
  description = "Destination Regions of the US profile when called from us-east-1 (Nova 2 Lite model card: us-east-1, us-east-2, us-west-2)."
  type        = list(string)
  default     = ["us-east-1", "us-east-2", "us-west-2"]
}
