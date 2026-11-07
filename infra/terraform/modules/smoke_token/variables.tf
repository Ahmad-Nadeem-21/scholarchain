variable "project" {
  description = "Project name root used in the secret name."
  type        = string
  default     = "scholarchain"
}

variable "environment" {
  description = "Environment. The smoke token container exists in dev only (phase-13 D-03 item 3)."
  type        = string

  validation {
    condition     = var.environment == "dev"
    error_message = "The smoke token secret container exists in dev only."
  }
}

variable "kms_key_arn" {
  description = "Environment KMS key ARN that encrypts the secret."
  type        = string
}
