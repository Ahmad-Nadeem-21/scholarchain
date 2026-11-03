variable "project" {
  description = "Project name root used in the secret name."
  type        = string
  default     = "scholarchain"
}

variable "environment" {
  description = "Approved environment (dev or staging)."
  type        = string
}

variable "kms_key_arn" {
  description = "Environment KMS key ARN that encrypts the secret."
  type        = string
}

variable "recovery_window_days" {
  description = "Secrets Manager recovery window: 0 (delete immediately; dev) or 7 to 30 (staging)."
  type        = number

  validation {
    condition     = var.recovery_window_days == 0 || (var.recovery_window_days >= 7 && var.recovery_window_days <= 30)
    error_message = "recovery_window_days must be 0 or between 7 and 30."
  }
}
