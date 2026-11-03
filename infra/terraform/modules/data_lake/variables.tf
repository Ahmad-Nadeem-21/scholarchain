variable "project" {
  description = "Project name root used in bucket names."
  type        = string
  default     = "scholarchain"
}

variable "environment" {
  description = "Approved environment (dev or staging)."
  type        = string
}

variable "run_scope" {
  description = "Run scope for the curated and artifact buckets (bounded or full)."
  type        = string
}

variable "kms_key_arn" {
  description = "Environment KMS key ARN for SSE-KMS."
  type        = string
}

variable "multipart_abort_days" {
  description = "Days after which incomplete multipart uploads are aborted."
  type        = number
  default     = 7
}

variable "noncurrent_version_days" {
  description = "Days after which noncurrent object versions expire (curated and artifact)."
  type        = number
  default     = 30
}

variable "staging_expiry_days" {
  description = "Days after which Neptune bulk-load staging files expire."
  type        = number
  default     = 14
}

variable "log_expiry_days" {
  description = "Days after which operational logs under logs/ in the artifact bucket expire."
  type        = number
  default     = 90
}

variable "protect_stateful" {
  description = "True selects the bucket variant with lifecycle prevent_destroy (staging); false selects the variant without it (dev)."
  type        = bool
}

variable "access_log_bucket_name" {
  description = "Name of the environment access-log bucket (modules/access_logs) that receives S3 server access logs."
  type        = string
}
