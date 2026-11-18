variable "name_prefix" {
  description = "scholarchain-<env>-<scope>."
  type        = string
}

variable "region" {
  description = "AWS Region (dashboard widgets)."
  type        = string
}

variable "alarm_actions" {
  description = "Alarm action ARNs (the SNS topic from modules/observability)."
  type        = list(string)
}

variable "cluster_name" {
  description = "ECS cluster name."
  type        = string
}

variable "api_service_name" {
  description = "api ECS service name."
  type        = string
}

variable "worker_service_name" {
  description = "embedding-worker ECS service name."
  type        = string
}

variable "embedder_service_name" {
  description = "embedder ECS service name (dashboard dimension). The stack always passes the real name; the default only keeps module tests that predate the embedder valid."
  type        = string
  default     = "embedder"
}

variable "alb_arn_suffix" {
  description = "Internal ALB ARN suffix."
  type        = string
}

variable "target_group_arn_suffix" {
  description = "api target group ARN suffix."
  type        = string
}

variable "queue_name" {
  description = "Embedding work queue name."
  type        = string
}

variable "dlq_name" {
  description = "Embedding dead-letter queue name."
  type        = string
}

variable "neptune_cluster_identifier" {
  description = "Neptune cluster identifier."
  type        = string
}

variable "neptune_max_ncu" {
  description = "Declared Neptune maximum NCU (capacity alarm at 90 percent)."
  type        = number
}

variable "table_names" {
  description = "DynamoDB table names by logical name (a throttle alarm each)."
  type        = map(string)
}

variable "state_machine_arn" {
  description = "Bounded pipeline state machine ARN."
  type        = string
}

variable "embedding_model_id" {
  description = "Embedding model ID (Bedrock ModelId dimension)."
  type        = string
}

variable "synthesis_model_id" {
  description = "Synthesis inference profile ID (Bedrock ModelId dimension)."
  type        = string
}

variable "api_5xx_threshold" {
  description = "api 5xx responses per 5 minutes that raise the alarm."
  type        = number
  default     = 5
}

variable "api_latency_p95_seconds" {
  description = "api p95 target response time bound in seconds (alarm on the ALB TargetResponseTime p95, 2 x 5 minutes). PROPOSED from the per-route timeouts; the human may tighten it."
  type        = number
  default     = 10

  validation {
    condition     = var.api_latency_p95_seconds > 0 && var.api_latency_p95_seconds <= 60
    error_message = "api_latency_p95_seconds must be greater than 0 and at most 60 (a bounded latency threshold)."
  }
}

variable "queue_age_seconds" {
  description = "Oldest embedding message age (seconds) that raises the alarm."
  type        = number
  default     = 900
}

variable "pipeline_max_seconds" {
  description = "Longest acceptable pipeline execution in seconds (also the cost bound on the EMR cluster)."
  type        = number
  default     = 10800
}
