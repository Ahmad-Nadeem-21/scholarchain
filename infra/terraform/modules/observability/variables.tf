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

variable "kms_key_arn" {
  description = "Environment KMS key ARN for log-group encryption."
  type        = string
}

variable "log_retention_days" {
  description = "Log retention in days."
  type        = number
  default     = 30
}

variable "dlq_name" {
  description = "Name of the embedding dead-letter queue."
  type        = string
}

variable "alarm_actions" {
  description = "Extra alarm action ARNs, in addition to the alarm SNS topic created here."
  type        = list(string)
  default     = []
}

variable "alarm_emails" {
  description = "E-mail addresses subscribed to the alarm topic. Supplied outside source control at plan time; empty creates no subscription."
  type        = list(string)
  default     = []
}
