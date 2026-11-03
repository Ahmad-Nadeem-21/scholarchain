variable "project" {
  description = "Project name root used in the alias."
  type        = string
  default     = "scholarchain"
}

variable "environment" {
  description = "Approved environment (dev or staging)."
  type        = string

  validation {
    condition     = contains(["dev", "staging"], var.environment)
    error_message = "environment must be dev or staging."
  }
}

variable "region" {
  description = "AWS Region of the key (service principals and encryption-context conditions)."
  type        = string
}

variable "protect_stateful" {
  description = "True selects the resource variant with lifecycle prevent_destroy (staging); false selects the variant without it (dev, whose cleanup destroys everything after confirmation)."
  type        = bool
}

variable "deletion_window_days" {
  description = "KMS deletion waiting period in days (7 to 30)."
  type        = number
  default     = 30

  validation {
    condition     = var.deletion_window_days >= 7 && var.deletion_window_days <= 30
    error_message = "deletion_window_days must be between 7 and 30."
  }
}
