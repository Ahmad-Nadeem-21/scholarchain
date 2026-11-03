variable "name_prefix" {
  description = "scholarchain-<env>-<scope>; queue names are <name_prefix>-embedding-work[-dlq]."
  type        = string
}

variable "kms_key_arn" {
  description = "Environment KMS key ARN for SSE-KMS."
  type        = string
}

variable "visibility_timeout_seconds" {
  description = "Visibility timeout (contract: 300 s, the 5-minute lease)."
  type        = number
  default     = 300
}

variable "max_receive_count" {
  description = "Receives before a message moves to the DLQ (contract: 3)."
  type        = number
  default     = 3
}

variable "retention_seconds" {
  description = "Work queue message retention (default 4 days)."
  type        = number
  default     = 345600
}

variable "dlq_retention_seconds" {
  description = "Dead-letter queue message retention (default 14 days, the SQS maximum)."
  type        = number
  default     = 1209600
}
