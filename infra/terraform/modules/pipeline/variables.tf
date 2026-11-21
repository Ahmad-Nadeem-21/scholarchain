variable "name_prefix" {
  description = "scholarchain-<env>-<scope>; the state machine is <name_prefix>-pipeline."
  type        = string
}

variable "environment" {
  description = "Approved environment (dev or staging)."
  type        = string
}

variable "permissions_boundary_arn" {
  description = "ARN of the environment's stack permissions-boundary policy (bootstrap output permissions_boundary_arn). Set on every role of this module."
  type        = string
}

variable "region" {
  description = "AWS Region."
  type        = string
}

variable "required_tags" {
  description = "Required tag set (Project, Environment, RunScope, Owner, ManagedBy, Contract). Passed to RunJobFlow because provider default_tags do not reach the EMR cluster."
  type        = map(string)
}

variable "emr" {
  description = "Outputs of modules/emr that both clusters share."
  type = object({
    instance_type        = string
    max_total_instances  = number
    idle_timeout_seconds = number
    service_role_arn     = string
    service_role_name    = string
    bootstrap_script_uri = string
    log_uri              = string
  })
}

variable "emr_hadoop" {
  description = "Cluster H (Hadoop MapReduce stages, then the ER wrapper step): release label (emr-7.x only), initial core nodes, instance profile and security configuration, and the optional JAVA_HOME (empty = EMR default)."
  type = object({
    release_label               = string
    core_instance_count         = number
    ec2_role_arn                = string
    instance_profile_name       = string
    security_configuration_name = string
    java_home                   = string
  })

  validation {
    condition     = can(regex("^emr-7\\.[0-9]+\\.[0-9]+$", var.emr_hadoop.release_label))
    error_message = "emr_hadoop.release_label must be emr-7.x.y: cluster H runs the Hadoop stages and emr-spark-8.x has no Hadoop application."
  }

  validation {
    condition     = var.emr_hadoop.core_instance_count >= 1 && var.emr_hadoop.core_instance_count + 1 <= var.emr.max_total_instances
    error_message = "emr_hadoop.core_instance_count must be at least 1 and (with the primary) within emr.max_total_instances."
  }
}

variable "emr_spark" {
  description = "EMR8-SPECIFIC. Cluster S (SparkAnalytics only): release label (emr-spark-8.x only), initial core nodes, instance profile and security configuration."
  type = object({
    release_label               = string
    core_instance_count         = number
    ec2_role_arn                = string
    instance_profile_name       = string
    security_configuration_name = string
  })

  validation {
    condition     = can(regex("^emr-spark-8\\.[0-9]+\\.[0-9]+$", var.emr_spark.release_label))
    error_message = "emr_spark.release_label must be emr-spark-8.x.y: cluster S runs the Spark 4 job jar."
  }

  validation {
    condition     = var.emr_spark.core_instance_count >= 1 && var.emr_spark.core_instance_count + 1 <= var.emr.max_total_instances
    error_message = "emr_spark.core_instance_count must be at least 1 and (with the primary) within emr.max_total_instances."
  }
}

variable "curated_bucket_arn" {
  description = "Curated bucket ARN: the ReadRunPointer state reads the Spark run pointer of the loader size under graph/env=<env>/<scope>/_pointers/ (s3:GetObject, prefix-scoped to this bucket)."
  type        = string
}

variable "kms_key_arn" {
  description = "Environment KMS key ARN: the ReadRunPointer state decrypts the SSE-KMS run pointer object (kms:Decrypt)."
  type        = string
}

variable "emr_subnet_id" {
  description = "Private application subnet for the EMR cluster (the first one, the endpoint Availability Zone)."
  type        = string
}

variable "emr_master_security_group_id" {
  description = "EMR primary node security group."
  type        = string
}

variable "emr_core_security_group_id" {
  description = "EMR core and task node security group."
  type        = string
}

variable "emr_service_security_group_id" {
  description = "EMR service access security group."
  type        = string
}

variable "subnet_ids" {
  description = "Private application subnets for the loader tasks."
  type        = list(string)
}

variable "loader_security_group_id" {
  description = "Loader task security group."
  type        = string
}

variable "ecs_cluster_arn" {
  description = "ECS cluster ARN."
  type        = string
}

variable "ecs_cluster_name" {
  description = "ECS cluster name."
  type        = string
}

variable "execution_role_arn" {
  description = "ECS task execution role ARN (passed to the loader tasks)."
  type        = string
}

variable "loader_role_arns" {
  description = "Loader task role ARNs by loader (graph, run, vector)."
  type        = map(string)
}

variable "loader_task_definition_arns" {
  description = "Loader task definition ARNs by loader (graph, run, vector)."
  type        = map(string)
}

variable "loader_task_definition_families" {
  description = "Loader task definition families by loader."
  type        = map(string)
}

variable "loader_container_names" {
  description = "Loader container names by loader."
  type        = map(string)
}

variable "log_group_arn" {
  description = "CloudWatch log group ARN for state machine execution logs."
  type        = string
}

variable "cluster_start_timeout_seconds" {
  description = "Timeout for EMR cluster creation."
  type        = number
  default     = 1800
}

variable "step_timeout_seconds" {
  description = "Timeout for each EMR step (Hadoop, ER, Spark). A bounded run; raising it is a cost decision."
  type        = number
  default     = 7200
}

variable "sizes_timeout_seconds" {
  description = "Planned allowance of EACH sizes loop (RunHadoopSizes: Hadoop + ER per size; RunSparkSizes: Spark per size). Default 9000 (2.5 h each, 5 h together) inside the 6 h S1 wall-clock limit (Phase 15 D-01, D-03); raising it is a cost decision. It does NOT bound a Map state: ASL has no TimeoutSeconds on a Map (S1 incident, CreateStateMachine SCHEMA_VALIDATION_FAILED). What bounds a loop is (1) step_timeout_seconds on every EMR step Task, whose Catch terminates the cluster (worst case max_sizes x 2 x step_timeout_seconds for the Hadoop loop, which is far above this planned allowance with the defaults, by design: the step bound is a ceiling per step, not a budget), (2) the CheckSizeCount guard (at most max_sizes sizes), and (3) the top-level TimeoutSeconds of the whole execution, which has no Catch: min(2 x cluster_start + 2 x sizes_timeout_seconds + 2 x terminate + 3 x loader, session_wall_clock_seconds). This value therefore only moves that top-level backstop."
  type        = number
  default     = 9000
}

variable "read_pointer_timeout_seconds" {
  description = "Timeout of the ReadRunPointer task (one S3 GetObject of the Spark run pointer). Every Task state of the machine has a bound (infra-a12)."
  type        = number
  default     = 60
}

variable "terminate_timeout_seconds" {
  description = "Timeout for EMR cluster termination."
  type        = number
  default     = 900
}

variable "loader_timeout_seconds" {
  description = "Timeout for each loader task."
  type        = number
  default     = 3600
}

variable "vector_max_requests_per_minute" {
  description = "VectorLoaderMain --max-requests-per-minute of the in-pipeline vector loader task (Phase 15 D-07 item 4: 55, under the fixed 60 RPM Titan V2 quota; storage report 66). Whole number 1..6000. The embedder service holds its own 4 x 13 = 52 budget, and the two never run together in S1 (the embedder has no work then)."
  type        = number
  default     = 55

  validation {
    condition     = var.vector_max_requests_per_minute >= 1 && var.vector_max_requests_per_minute <= 6000 && var.vector_max_requests_per_minute == floor(var.vector_max_requests_per_minute)
    error_message = "vector_max_requests_per_minute must be a whole number between 1 and 6000."
  }
}

variable "vector_holdout_modulus" {
  description = "VectorLoaderMain --holdout-modulus of the in-pipeline vector loader task (Phase 15 D-07 item 4 and D-08 item 6: 11, so about 1/11 of the summaries, about 1,000, are reserved for experiment C and never embedded here; storage report 66). The SAME value must be passed to EnqueueMain (scripts/run-bounded-pipeline.sh enqueue --holdout-modulus). Whole number 2..1000."
  type        = number
  default     = 11

  validation {
    condition     = var.vector_holdout_modulus >= 2 && var.vector_holdout_modulus <= 1000 && var.vector_holdout_modulus == floor(var.vector_holdout_modulus)
    error_message = "vector_holdout_modulus must be a whole number between 2 and 1000."
  }
}

variable "render_only" {
  description = "Create nothing: only expose definition_json. Used by the stack for a second instance with well-formed placeholder inputs, so that the definition can be validated by the Step Functions API at plan time (infra-a12 review 08)."
  type        = bool
  default     = false
}

variable "max_sizes" {
  description = "Most sizes one execution may name (checked by the CheckSizeCount Choice before any cluster is created). The approved script accepts 1 to 5."
  type        = number
  default     = 5

  validation {
    condition     = var.max_sizes >= 1 && var.max_sizes <= 5 && var.max_sizes == floor(var.max_sizes)
    error_message = "max_sizes must be a whole number between 1 and 5."
  }
}

variable "session_wall_clock_seconds" {
  description = "Wall-clock limit of an AWS session (Phase 15 D-01: 6 h for S1). The top-level TimeoutSeconds of the state machine is the smaller of this and the worst case of the single all-phase execution."
  type        = number
  default     = 21600

  validation {
    condition     = var.session_wall_clock_seconds >= 3600 && var.session_wall_clock_seconds <= 86400
    error_message = "session_wall_clock_seconds must be between 3600 and 86400."
  }
}
