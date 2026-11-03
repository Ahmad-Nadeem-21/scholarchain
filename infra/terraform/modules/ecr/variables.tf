variable "name_prefix" {
  description = "scholarchain-<env>; the repository is <name_prefix>-services."
  type        = string
}

variable "kms_key_arn" {
  description = "Environment KMS key ARN for repository encryption."
  type        = string
}

variable "keep_image_count" {
  description = "Number of most recent images kept by the lifecycle policy."
  type        = number
  default     = 30
}

variable "protect_stateful" {
  description = "True selects the resource variants with lifecycle prevent_destroy (staging); false selects the variants without it (dev)."
  type        = bool
}
