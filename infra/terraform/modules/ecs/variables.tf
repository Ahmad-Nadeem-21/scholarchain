variable "cluster_name" {
  description = "scholarchain-<env>-<scope>; services are <cluster_name>-api, <cluster_name>-embedding-worker and <cluster_name>-embedder."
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

variable "embedder_security_group_id" {
  description = "Security group of the embedder tasks. The stack reuses the worker group: the same egress (interface endpoints for SQS, Bedrock Runtime, S3 Vectors, KMS and logs, and the S3 gateway endpoint) and no ingress."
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

variable "embedder_task_role_arn" {
  description = "embedder task role ARN."
  type        = string
}

variable "log_group_names" {
  description = "CloudWatch log group names by service (api, embedding-worker, embedder, loader)."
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

variable "embedder_environment" {
  description = "Environment entries for the embedder container (names and non-secret values only). The stack passes the worker entries: the common entries plus the dead-letter queue URL."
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
  description = "Enable ECS Container Insights (extra CloudWatch cost: custom metrics and performance log events; roughly USD 0.05 or less for a 4 to 5 hour session of three small services, UNVERIFIED). Default off. It is the only source of the desired and running task counts on the dashboard (namespace ECS/ContainerInsights). The raw-evidence path that needs no extra cost is `aws ecs describe-services` polling (ops-read holds ecs:DescribeServices). When true the stack also owns the performance log group, so that it gets a retention and the cleanup deletes it."
  type        = bool
  default     = false
}

variable "container_insights_log_retention_days" {
  description = "Retention of the Container Insights performance log group (only when container_insights is true)."
  type        = number
  default     = 7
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

variable "embedder_command" {
  description = "Extra container arguments appended after the queue-contract flags that this module always passes (--visibility-timeout-seconds, --max-receive-count, --concurrency, --receive-batch, --wait-seconds). Null appends none."
  type        = list(string)
  default     = null
}

variable "embedder_visibility_timeout_seconds" {
  description = "Visibility timeout of the work queue, passed as --visibility-timeout-seconds. The embedder refuses to start if it differs from the queue. The stack passes the messaging module output (one source)."
  type        = number
}

variable "embedder_max_receive_count" {
  description = "Redrive maxReceiveCount of the work queue, passed as --max-receive-count. The embedder refuses to start if it differs from the redrive policy. The stack passes the messaging module output (one source)."
  type        = number
}

variable "embedder_concurrency" {
  description = "Embedder --concurrency (1..8)."
  type        = number
  default     = 2

  validation {
    condition     = var.embedder_concurrency >= 1 && var.embedder_concurrency <= 8
    error_message = "embedder_concurrency must be between 1 and 8."
  }
}

variable "embedder_max_requests_per_minute" {
  description = "Embedder --max-requests-per-minute: the per-task, per-process Bedrock request budget (storage S7, Phase 15 D-07 item 14). 13 per task x embedder_max_tasks 4 = 52 of the 60 RPM Titan V2 quota, which is fixed (Adjustable=False, D-06); other Titan callers must stay within the remaining 8. Whole number 1..6000 (the embedder exits 3 outside it). Raising it or the embedder maximum is a human gate (escalation rule 6)."
  type        = number
  default     = 13

  validation {
    condition     = var.embedder_max_requests_per_minute >= 1 && var.embedder_max_requests_per_minute <= 6000 && var.embedder_max_requests_per_minute == floor(var.embedder_max_requests_per_minute)
    error_message = "embedder_max_requests_per_minute must be a whole number between 1 and 6000."
  }
}

variable "embedder_receive_batch" {
  description = "Embedder --receive-batch (1..10; also vectors per PutVectors)."
  type        = number
  default     = 5

  validation {
    condition     = var.embedder_receive_batch >= 1 && var.embedder_receive_batch <= 10
    error_message = "embedder_receive_batch must be between 1 and 10."
  }
}

variable "embedder_wait_seconds" {
  description = "Embedder --wait-seconds (SQS long poll, 0..20). SCHOLARCHAIN_RUNTIME_STAGE_TIMEOUT_MS is set above wait x 1000 + 1000."
  type        = number
  default     = 10

  validation {
    condition     = var.embedder_wait_seconds >= 0 && var.embedder_wait_seconds <= 20
    error_message = "embedder_wait_seconds must be between 0 and 20."
  }
}

variable "embedder_stop_timeout_seconds" {
  description = "ECS stopTimeout of the embedder container (Fargate maximum 120): time to finish the batch after SIGTERM (storage report 37 recommends 60)."
  type        = number
  default     = 60

  validation {
    condition     = var.embedder_stop_timeout_seconds >= 30 && var.embedder_stop_timeout_seconds <= 120
    error_message = "embedder_stop_timeout_seconds must be between 30 and 120."
  }
}

variable "embedder_main_class" {
  description = "Main class of the embedder, run from the existing services image like the loaders (java, the JVM flags, -cp /app/app.jar, this class). Confirmed by storage report 37."
  type        = string
  default     = "scholarchain.storage.cli.EmbedderMain"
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

variable "embedder_cpu" {
  description = "embedder task CPU units. Phase 15 assumption: 256 (0.25 vCPU); the work is Bedrock and S3 Vectors network calls, not compute."
  type        = number
  default     = 256
}

variable "embedder_memory" {
  description = "embedder task memory (MiB). Phase 15 assumption: 1024, not the worker's 512: the services jar carries four AWS SDK clients and the JVM heap is 75 percent of this (768 MiB). 256 CPU units allow 512, 1024 or 2048. Raise only if storage-engineer reports a larger batch."
  type        = number
  default     = 1024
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

variable "embedder_desired_count" {
  description = "Initial embedder desired count (autoscaling owns it afterwards). 0: the backlog alarm starts the first task."
  type        = number
  default     = 0
}

variable "embedder_min_tasks" {
  description = "embedder autoscaling minimum. 0: the service costs nothing while the queue is empty."
  type        = number
  default     = 0

  validation {
    condition     = var.embedder_min_tasks >= 0 && var.embedder_min_tasks <= 1
    error_message = "embedder_min_tasks must be 0 or 1 (the Phase 15 design scales from and to 0)."
  }
}

variable "embedder_max_tasks" {
  description = "embedder autoscaling maximum, a declared scale maximum (Phase 15 D-01 item 10: 4; human gate to raise)."
  type        = number
  default     = 4

  validation {
    condition     = var.embedder_max_tasks >= 1 && var.embedder_max_tasks <= 4
    error_message = "embedder_max_tasks must be between 1 and 4 (a larger value needs a reviewed change to this ceiling)."
  }
}

variable "embedder_scale_out_threshold" {
  description = "Visible messages at or above which the embedder adds one task (Phase 15 D-03: 1)."
  type        = number
  default     = 1

  validation {
    condition     = var.embedder_scale_out_threshold >= 1
    error_message = "embedder_scale_out_threshold must be at least 1."
  }
}

variable "embedder_large_backlog" {
  description = "Visible messages at or above which the embedder adds two tasks instead of one (Phase 15 D-03: 100). Must exceed embedder_scale_out_threshold (checked by a precondition on the scale-out policy)."
  type        = number
  default     = 100
}

variable "embedder_scale_out_cooldown_seconds" {
  description = "Cooldown after a scale-out step (Phase 15 D-03: 60 to 120 seconds)."
  type        = number
  default     = 90

  validation {
    condition     = var.embedder_scale_out_cooldown_seconds >= 60 && var.embedder_scale_out_cooldown_seconds <= 120
    error_message = "embedder_scale_out_cooldown_seconds must be between 60 and 120."
  }
}

variable "embedder_scale_in_cooldown_seconds" {
  description = "Cooldown after the scale-in step (Phase 15 D-03: 300 seconds)."
  type        = number
  default     = 300
}

variable "embedder_idle_minutes" {
  description = "Consecutive minutes with no visible and no in-flight message before the embedder scales in to 0 (Phase 15 D-03: 5)."
  type        = number
  default     = 5

  validation {
    condition     = var.embedder_idle_minutes >= 5 && var.embedder_idle_minutes <= 30
    error_message = "embedder_idle_minutes must be between 5 and 30."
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

variable "graph_count_enabled" {
  description = "Create the one-off GraphCountMain task definition (needs graph_count_task_role_arn). A boolean, because the role ARN is unknown at plan time and cannot drive count."
  type        = bool
  default     = false
}

variable "graph_count_task_role_arn" {
  description = "Task role of the one-off GraphCountMain task (read-only graph counts, PutObject on the restored-counts prefix). Used only with graph_count_enabled."
  type        = string
  default     = null
}

variable "graph_count_environment" {
  description = "Environment of the GraphCountMain container, exactly: SCHOLARCHAIN_ENV, SCHOLARCHAIN_RUN_SCOPE, SCHOLARCHAIN_AWS_REGION, SCHOLARCHAIN_AWS_ACCOUNT_ID, SCHOLARCHAIN_NEPTUNE_ENDPOINT, SCHOLARCHAIN_NEPTUNE_READER_ROLE_ARN. Refused when it names a writer role (the program exits 2 on stores.neptune_writer_role_arn)."
  type        = map(string)
  default     = {}

  validation {
    condition     = !contains(keys(var.graph_count_environment), "SCHOLARCHAIN_NEPTUNE_WRITER_ROLE_ARN") && !contains(keys(var.graph_count_environment), "SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN")
    error_message = "The graph count task is read-only: its environment may not hold SCHOLARCHAIN_NEPTUNE_WRITER_ROLE_ARN or SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN."
  }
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
  description = "JVM flags placed between java and -cp in the loader and embedder entry points. They match the services image ENTRYPOINT (docker/services/Dockerfile): heap as a percentage of the task memory, and exit on out-of-memory."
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

variable "worker_backlog_scaling_enabled" {
  description = "Create the embedding-worker backlog scaling policy. The embedding-worker service has no entry point of its own yet (worker_command is null, so a scaled-out task would start the api entry point), and since Phase 15 the embedder service drains the same queue. dev sets false so the worker never scales; the default true keeps the earlier behaviour for other callers."
  type        = bool
  default     = true
}

variable "worker_backlog_target" {
  description = "Target average visible messages for the worker scaling policy."
  type        = number
  default     = 20
}
