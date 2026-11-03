variable "table_prefix" {
  description = "SCHOLARCHAIN_DYNAMODB_TABLE_PREFIX (stores.dynamodb_table_prefix; 1 to 64 chars of A-Za-z0-9_.-)."
  type        = string
  default     = "scholarchain"

  validation {
    condition     = can(regex("^[A-Za-z0-9_.-]{1,64}$", var.table_prefix))
    error_message = "table_prefix must be 1 to 64 characters of A-Za-z0-9_.-"
  }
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
  description = "Environment KMS key ARN for table encryption."
  type        = string
}

variable "deletion_protection" {
  description = "DynamoDB deletion protection. True for persistent environments (staging); dev may set false for cleanup."
  type        = bool
}

variable "protect_stateful" {
  description = "True selects the resource variants with lifecycle prevent_destroy (staging); false selects the variants without it (dev)."
  type        = bool
}
