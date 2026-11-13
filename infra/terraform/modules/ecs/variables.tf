variable "cluster_name" {
  description = "scholarchain-<env>-<scope>; services are <cluster_name>-api and <cluster_name>-embedding-worker."
  type        = string
}

variable "region" {
  description = "AWS Region (awslogs driver)."
  type        = string
}

variable "vpc_id" {
  description = "VPC ID (service discovery namespace)."
  type        = string
}

variable "app_subnet_ids" {
  description = "Private application subnet IDs."
  type        = list(string)
}

variable "api_security_group_id" {
  description = "Security group of the api tasks."
  type        = string
}

variable "worker_security_group_id" {
  description = "Security group of the embedding-worker tasks."
  type        = string
}

variable "repository_url" {
  description = "ECR repository URL."
  type        = string
}

variable "image_tag" {
  description = "Image tag: a Git commit SHA (immutable tags). No default; the deploy script passes the commit it built."
  type        = string

  validation {
    condition     = can(regex("^[0-9a-f]{7,40}$", var.image_tag))
    error_message = "image_tag must be a lowercase hexadecimal Git SHA (7 to 40 characters)."
  }
}

variable "execution_role_arn" {
  description = "ECS task execution role ARN."
  type        = string
}

variable "api_task_role_arn" {
  description = "api task role ARN."
  type        = string
}

variable "worker_task_role_arn" {
  description = "embedding-worker task role ARN."
  type        = string
}

variable "log_group_names" {
  description = "CloudWatch log group names by service (api, embedding-worker)."
  type        = map(string)
}

variable "queue_name" {
  description = "Embedding work queue name (autoscaling metric dimension)."
  type        = string
}

variable "api_environment" {
  description = "Environment entries for the api container (names and non-secret values only)."
  type        = map(string)
}

variable "worker_environment" {
  description = "Environment entries for the embedding-worker container (names and non-secret values only)."
  type        = map(string)
}

variable "http_port" {
  description = "Container HTTP port (contract C-3: 8080)."
  type        = number
  default     = 8080
}

variable "cpu_architecture" {
  description = "Task CPU architecture. Must match the image built by build-engineer."
  type        = string
  default     = "X86_64"

  validation {
    condition     = contains(["X86_64", "ARM64"], var.cpu_architecture)
    error_message = "cpu_architecture must be X86_64 or ARM64."
  }
}

variable "container_insights" {
  description = "Enable ECS Container Insights (extra CloudWatch cost)."
  type        = bool
  default     = false
}

variable "api_command" {
  description = "Container command override for the api role. The single image has no role selector yet (contract C-4); null keeps the image entrypoint. App-track dependency."
  type        = list(string)
  default     = null
}

variable "worker_command" {
  description = "Container command override for the embedding-worker role. App-track dependency (see api_command)."
  type        = list(string)
  default     = null
}

variable "api_cpu" {
  description = "api task CPU units."
  type        = number
  default     = 512
}

variable "api_memory" {
  description = "api task memory (MiB). The JVM heap is 50 to 75 percent of this."
  type        = number
  default     = 1024
}

variable "worker_cpu" {
  description = "embedding-worker task CPU units."
  type        = number
  default     = 256
}

variable "worker_memory" {
  description = "embedding-worker task memory (MiB)."
  type        = number
  default     = 512
}

variable "api_desired_count" {
  description = "Initial api desired count (autoscaling owns it afterwards). 0 until the first image is pushed."
  type        = number
  default     = 0
}

variable "api_min_tasks" {
  description = "api autoscaling minimum."
  type        = number
  default     = 0
}

variable "api_max_tasks" {
  description = "api autoscaling maximum, a declared scale maximum (human gate to raise)."
  type        = number
  default     = 2

  validation {
    condition     = var.api_max_tasks >= 1 && var.api_max_tasks <= 4
    error_message = "api_max_tasks must be between 1 and 4 (a larger value needs a reviewed change to this ceiling)."
  }
}

variable "worker_desired_count" {
  description = "Initial embedding-worker desired count. 0 until the first image is pushed."
  type        = number
  default     = 0
}

variable "worker_min_tasks" {
  description = "embedding-worker autoscaling minimum."
  type        = number
  default     = 0
}

variable "worker_max_tasks" {
  description = "embedding-worker autoscaling maximum, a declared scale maximum (human gate to raise)."
  type        = number
  default     = 2

  validation {
    condition     = var.worker_max_tasks >= 1 && var.worker_max_tasks <= 4
    error_message = "worker_max_tasks must be between 1 and 4 (a larger value needs a reviewed change to this ceiling)."
  }
}

variable "api_target_group_arn" {
  description = "Internal ALB target group the api service registers with. Null registers no target group."
  type        = string
  default     = null
}

variable "api_health_check_grace_seconds" {
  description = "Seconds the service ignores failing load balancer health checks after a task starts (JVM warm-up)."
  type        = number
  default     = 90
}

variable "loader_task_role_arns" {
  description = "Loader task role ARNs by loader (graph, run, vector); one task definition each."
  type        = map(string)
}

variable "loader_environment" {
  description = "Environment entries for the loader containers (names and non-secret values only)."
  type        = map(string)
}

variable "loader_commands" {
  description = "Default container command per loader (graph, run, vector). Absent keeps the image entrypoint; the pipeline input normally supplies the command. App-track dependency."
  type        = map(list(string))
  default     = {}
}

variable "loader_jvm_flags" {
  description = "JVM flags placed between java and -cp in the loader entry point. They match the services image ENTRYPOINT (docker/services/Dockerfile): heap as a percentage of the task memory, and exit on out-of-memory."
  type        = list(string)
  default     = ["-XX:InitialRAMPercentage=50.0", "-XX:MaxRAMPercentage=75.0", "-XX:+ExitOnOutOfMemoryError"]
}

variable "loader_cpu" {
  description = "Loader task CPU units."
  type        = number
  default     = 512
}

variable "loader_memory" {
  description = "Loader task memory (MiB). Phase 15: 2048 (was 1024) for the streamed graph loader at ~100k works; with 75 percent heap that is 1536 MiB. Fargate allows 2048 MiB with 512 CPU units."
  type        = number
  default     = 2048
}

variable "worker_backlog_target" {
  description = "Target average visible messages for the worker scaling policy."
  type        = number
  default     = 20
}
