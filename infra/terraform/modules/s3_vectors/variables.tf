variable "project" {
  description = "Project name root used in the vector bucket name."
  type        = string
  default     = "scholarchain"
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
  description = "Environment KMS key ARN (full ARN; S3 Vectors does not accept key IDs or aliases)."
  type        = string
}

variable "embedding_dimension" {
  description = "models.embedding_dimension: 1024 for amazon.titan-embed-text-v2:0 (Phase 10 D-02 C-8). Immutable per index."
  type        = number
  default     = 1024

  validation {
    condition     = var.embedding_dimension >= 1 && var.embedding_dimension <= 4096
    error_message = "embedding_dimension must be between 1 and 4096 (S3 Vectors limit)."
  }
}

variable "embedding_distance_metric" {
  description = "models.embedding_distance_metric: cosine (Phase 10 D-02 C-8) or euclidean. Immutable per index."
  type        = string
  default     = "cosine"

  validation {
    condition     = contains(["cosine", "euclidean"], var.embedding_distance_metric)
    error_message = "embedding_distance_metric must be cosine or euclidean."
  }
}

variable "index_types" {
  description = "The five index types (modules/storage/README.md). Names become <type>-<env>-<scope>."
  type        = list(string)
  default = [
    "researcher-profile-v1",
    "collaboration-community-v1",
    "paper-abstract-v1",
    "collaboration-path-v1",
    "topic-institution-summary-v1",
  ]
}

variable "protect_stateful" {
  description = "True selects the resource variants with lifecycle prevent_destroy (staging); false selects the variants without it (dev)."
  type        = bool
}
