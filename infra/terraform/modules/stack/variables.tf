variable "environment" {
  description = "Approved environment (dev or staging)."
  type        = string

  validation {
    condition     = contains(["dev", "staging"], var.environment)
    error_message = "environment must be dev or staging."
  }
}

variable "permissions_boundary_arn" {
  description = "ARN of the environment's stack permissions-boundary policy (bootstrap output permissions_boundary_arn). Set as permissions_boundary on EVERY IAM role of the stack; the apply role can create or change a role only if it carries this boundary (phase-11 D-04, review M1)."
  type        = string

  validation {
    condition     = can(regex("^arn:aws[a-z-]*:iam::[0-9]{12}:policy/scholarchain-${var.environment}-stack-boundary$", var.permissions_boundary_arn))
    error_message = "permissions_boundary_arn must be the ARN of policy scholarchain-<environment>-stack-boundary created by infra/terraform/bootstrap for this environment."
  }
}

variable "run_scope" {
  description = "Run scope: bounded or full. Only bounded is provisioned by default (contract C-2); full needs a human cost approval."
  type        = string
  default     = "bounded"

  validation {
    condition     = contains(["bounded", "full"], var.run_scope)
    error_message = "run_scope must be bounded or full."
  }
}

variable "region" {
  description = "AWS Region. us-east-1 per integration contract section 9."
  type        = string
}

variable "vpc_cidr" {
  description = "VPC /16 CIDR."
  type        = string
}

variable "deletion_protection" {
  description = "Deletion protection for DynamoDB and Neptune. True for persistent environments."
  type        = bool
}

variable "image_tag" {
  description = "Git SHA image tag (no default; passed by the deploy script)."
  type        = string
}

variable "snapshot_label" {
  description = "Snapshot label the api serves (core services.snapshot_label, env SCHOLARCHAIN_SERVICES_SNAPSHOT_LABEL; phase-12 D-05 item 1). No default: the human supplies it at plan time (-var or an untracked tfvars file). Format = core SnapshotLabel: a plain label [A-Za-z0-9][A-Za-z0-9._-]{0,63}, or a snapshot-set of 1 to 8 such labels joined with + (member order is checked by the service, not here)."
  type        = string

  validation {
    condition     = can(regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}(\\+[A-Za-z0-9][A-Za-z0-9._-]{0,63}){0,7}$", var.snapshot_label))
    error_message = "snapshot_label must be a core SnapshotLabel: ASCII letters, digits, '.', '_' or '-', starting with a letter or digit, 1 to 64 characters; a snapshot-set joins up to 8 such labels with '+'."
  }
}

variable "protect_stateful" {
  description = "True selects the stateful-resource variants with lifecycle prevent_destroy (staging); false selects the variants without it (dev). Fixed per environment: flipping it moves resources to other addresses."
  type        = bool
}

variable "endpoint_az_count" {
  description = "Availability Zones that get interface-endpoint network interfaces: 1 in dev (phase-11 D-02 item 1), 2 in staging."
  type        = number
}

variable "enable_demo_access" {
  description = "Create the SSM port-forwarding host and the three SSM interface endpoints it needs (extra hourly cost)."
  type        = bool
  default     = false
}

variable "enable_smoke_token_secret" {
  description = "Create the smoke-test token secret CONTAINER scholarchain/<env>/smoke-token (no value; phase-13 D-03 item 3). dev only: the module refuses any other environment."
  type        = bool
  default     = false
}

variable "alb_certificate_arn" {
  description = "ACM certificate ARN for an HTTPS internal listener. Null serves HTTP on 80 inside the private network."
  type        = string
  default     = null
}

variable "required_tags" {
  description = "Required tag set, passed to the EMR cluster definition (provider default_tags do not reach RunJobFlow)."
  type        = map(string)
}

variable "loader_commands" {
  description = "Default container command per loader (graph, run, vector). App-track dependency; normally supplied in the pipeline execution input."
  type        = map(list(string))
  default     = {}
}

variable "emr_hadoop_release_label" {
  description = "Release label of cluster H (Hadoop MapReduce stages and the ER wrapper step): emr-7.x.y only. emr-7.14.0 ships Hadoop 3.4.2 and Spark 3.5.8."
  type        = string
  default     = "emr-7.14.0"

  validation {
    condition     = can(regex("^emr-7[.][0-9]+[.][0-9]+$", var.emr_hadoop_release_label))
    error_message = "emr_hadoop_release_label must be emr-7.x.y (cluster H runs the Hadoop stages; emr-spark-8.x has no Hadoop application)."
  }
}

variable "emr_spark_release_label" {
  description = "EMR8-SPECIFIC. Release label of cluster S (SparkAnalytics): emr-spark-8.x.y only. emr-spark-8.0.0 ships Spark 4.0.2 and no Hadoop application. Every 8.x-only piece (security configuration without the EMRFS block, Applications=[Spark], multipart grants, the EMR service endpoint) applies to cluster S only."
  type        = string
  default     = "emr-spark-8.0.0"

  validation {
    condition     = can(regex("^emr-spark-8[.][0-9]+[.][0-9]+$", var.emr_spark_release_label))
    error_message = "emr_spark_release_label must be emr-spark-8.x.y (cluster S runs the Spark 4 job jar)."
  }
}

variable "emr_hadoop_java_home" {
  description = "Optional JAVA_HOME of cluster H (empty = EMR default, Java 17; the Hadoop and ER jars are Java 17 bytecode)."
  type        = string
  default     = ""
}

variable "emr_instance_type" {
  description = "EMR primary and core instance type."
  type        = string
  default     = "m5.xlarge"
}

variable "emr_hadoop_core_instance_count" {
  description = "Initial core node count of cluster H."
  type        = number
  default     = 2
}

variable "emr_spark_core_instance_count" {
  description = "Initial core node count of cluster S."
  type        = number
  default     = 2
}

variable "emr_max_total_instances" {
  description = "EMR total instance ceiling PER CLUSTER, primary included (the clusters run one after the other; approved ceiling 5; raising it is a human gate). Default 5: 5 x 4 vCPUs = 20 fits the approved 64 vCPU quota (phase-13 D-02 item 15). Fallback for a 16 vCPU quota: 4 with emr_max_vcpus 16."
  type        = number
  default     = 5
}

variable "emr_max_vcpus" {
  description = "Ceiling on the vCPUs of the EMR cluster at its largest (emr_max_total_instances x the vCPUs of emr_instance_type). Default 20 (5 x 4). Fallback for a 16 vCPU quota: 16 with emr_max_total_instances 4."
  type        = number
  default     = 20
}

variable "allow_adjudication_bedrock" {
  description = "Grant the EMR instance profile the entity-resolution adjudication Bedrock statements (only if adjudication runs on EMR). Off by default."
  type        = bool
  default     = false
}

variable "adjudication_inference_profile_id" {
  description = "Adjudication inference profile: Amazon Nova 2 Lite (phase-13 D-02 item 2). Config-only switch-back to Haiku: us.anthropic.claude-haiku-5-5 with adjudication_foundation_model_id anthropic.claude-haiku-5-5."
  type        = string
  default     = "us.amazon.nova-2-lite-v1:0"
}

variable "adjudication_foundation_model_id" {
  description = "Foundation model behind the adjudication profile (Nova 2 Lite: amazon.nova-2-lite-v1:0)."
  type        = string
  default     = "amazon.nova-2-lite-v1:0"
}

variable "adjudication_destination_regions" {
  description = "Destination Regions of the US adjudication profile when called from us-east-1 (Nova 2 Lite model card: us-east-1, us-east-2, us-west-2)."
  type        = list(string)
  default     = ["us-east-1", "us-east-2", "us-west-2"]
}

variable "alarm_emails" {
  description = "E-mail addresses subscribed to the alarm topic (supplied outside source control)."
  type        = list(string)
  default     = []
}

variable "deploy_trusted_principal_arns" {
  description = "Principals allowed to assume the application deployment role (empty: no deploy role)."
  type        = list(string)
  default     = []
}

variable "http_port" {
  description = "Service HTTP port (contract C-3)."
  type        = number
  default     = 8080
}

variable "embedding_model_id" {
  description = "Embedding model (Phase 10 D-02 C-8)."
  type        = string
  default     = "amazon.titan-embed-text-v2:0"
}

variable "embedding_model_version" {
  description = "Embedding model version label recorded in vector metadata and the run pointer."
  type        = string
  default     = "v2"
}

variable "embedding_dimension" {
  description = "Embedding dimension (Phase 10 D-02 C-8: 1024). Immutable per index."
  type        = number
  default     = 1024
}

variable "embedding_distance_metric" {
  description = "Embedding distance metric (Phase 10 D-02 C-8: cosine). Immutable per index."
  type        = string
  default     = "cosine"
}

variable "synthesis_model_id" {
  description = "SCHOLARCHAIN_SYNTHESIS_MODEL_ID: the Nova 2 Lite inference profile (phase-13 D-02 item 1; Haiku was the Phase 10 D-02 C-8 choice). It is also the profile the iam module grants (synthesis_inference_profile_id). Config-only switch-back to Haiku: set this to us.anthropic.claude-haiku-5-5 and synthesis_foundation_model_id to anthropic.claude-haiku-5-5."
  type        = string
  default     = "us.amazon.nova-2-lite-v1:0"
}

variable "synthesis_foundation_model_id" {
  description = "Foundation model behind synthesis_model_id (Nova 2 Lite: amazon.nova-2-lite-v1:0). Granted by the iam module, reachable only through the profile."
  type        = string
  default     = "amazon.nova-2-lite-v1:0"
}

variable "synthesis_destination_regions" {
  description = "Destination Regions of the US geographic profile when called from us-east-1 (Nova 2 Lite model card: us-east-1, us-east-2, us-west-2)."
  type        = list(string)
  default     = ["us-east-1", "us-east-2", "us-west-2"]
}

variable "query_max_graph_limit" {
  description = "SCHOLARCHAIN_QUERY_MAX_GRAPH_LIMIT. PROPOSED bound: equals the storage GraphQuery MaxResults (100)."
  type        = number
  default     = 100
}

variable "query_max_vector_limit" {
  description = "SCHOLARCHAIN_QUERY_MAX_VECTOR_LIMIT. PROPOSED bound: equals the runtime vector_top_k ceiling (100)."
  type        = number
  default     = 100
}

variable "query_max_path_depth" {
  description = "SCHOLARCHAIN_QUERY_MAX_PATH_DEPTH. PROPOSED bound: the runtime path_search_max_depth default (4)."
  type        = number
  default     = 4
}

variable "services_evaluation_enabled" {
  description = "Enables the retrieval-evaluation route of the api (core key services.evaluation_enabled, env SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED). false in every normal deployment; true only for the S2 experiment-E session (scripts/plan.sh --set-var services_evaluation_enabled=true). Set on the api task only."
  type        = bool
  default     = false
}

variable "graph_windows" {
  description = "Served graph windows, comma-separated YYYY-YYYY (core key graph.windows, env SCHOLARCHAIN_GRAPH_WINDOWS; at most 64, no duplicate, start year not after end year; overlapping windows are allowed). Set it in the api, worker, embedder and loader environments; the Spark job of the pipeline must be given the same string (--param GRAPH_WINDOWS). Empty = not set here."
  type        = string
  default     = ""

  validation {
    condition = var.graph_windows == "" ? true : (
      can(regex("^[0-9]{4}-[0-9]{4}(,[0-9]{4}-[0-9]{4}){0,63}$", var.graph_windows)) &&
      length(distinct(split(",", var.graph_windows))) == length(split(",", var.graph_windows)) &&
      alltrue([for w in split(",", var.graph_windows) : tonumber(split("-", w)[0]) <= tonumber(split("-", w)[1])])
    )
    error_message = "graph_windows must be 1 to 64 distinct YYYY-YYYY windows, comma-separated, each with the start year not after the end year."
  }
}

variable "extra_environment" {
  description = "Additional SCHOLARCHAIN_* entries for both services (for example the human-approved graph windows and policy versions). Names and non-secret values only."
  type        = map(string)
  default     = {}

  validation {
    condition     = alltrue([for k in keys(var.extra_environment) : startswith(k, "SCHOLARCHAIN_")])
    error_message = "Every extra_environment key must start with SCHOLARCHAIN_."
  }
}

variable "neptune_max_ncu" {
  description = "Neptune maximum NCU (declared scale maximum; human gate to raise)."
  type        = number
  default     = 4
}

variable "api_min_tasks" {
  description = "api autoscaling minimum."
  type        = number
  default     = 0
}

variable "api_max_tasks" {
  description = "api autoscaling maximum (declared scale maximum; human gate to raise)."
  type        = number
  default     = 2
}

variable "worker_min_tasks" {
  description = "embedding-worker autoscaling minimum."
  type        = number
  default     = 0
}

variable "worker_max_tasks" {
  description = "embedding-worker autoscaling maximum (declared scale maximum; human gate to raise)."
  type        = number
  default     = 2
}

variable "embedder_max_tasks" {
  description = "embedder autoscaling maximum (Phase 15 D-01 item 10: 4, a declared scale maximum; the ecs module refuses more than 4). The minimum is fixed at 0: the service scales from and to zero."
  type        = number
  default     = 4
}

variable "embedding_max_receive_count" {
  description = "Redrive maxReceiveCount of the embedding work queue (messaging default 3). A throttle storm can dead-letter healthy messages, because each transient back-off consumes a receive; raise it (for example 5) for a load experiment through a reviewed plan. The embedder is started with the same value."
  type        = number
  default     = 3

  validation {
    condition     = var.embedding_max_receive_count >= 1 && var.embedding_max_receive_count <= 10
    error_message = "embedding_max_receive_count must be between 1 and 10."
  }
}

variable "embedder_max_requests_per_minute" {
  description = "Per-task Bedrock request budget of the embedder (--max-requests-per-minute; Phase 15 D-07 item 14): 13 per task x embedder_max_tasks 4 = 52 of the fixed 60 RPM Titan V2 quota. Whole number 1..6000."
  type        = number
  default     = 13

  validation {
    condition     = var.embedder_max_requests_per_minute >= 1 && var.embedder_max_requests_per_minute <= 6000 && var.embedder_max_requests_per_minute == floor(var.embedder_max_requests_per_minute)
    error_message = "embedder_max_requests_per_minute must be a whole number between 1 and 6000."
  }
}

variable "vector_max_requests_per_minute" {
  description = "VectorLoaderMain --max-requests-per-minute of the in-pipeline vector loader (Phase 15 D-07 item 4: 55 of the fixed 60 RPM Titan V2 quota). Whole number 1..6000."
  type        = number
  default     = 55
}

variable "vector_holdout_modulus" {
  description = "VectorLoaderMain --holdout-modulus of the in-pipeline vector loader (Phase 15 D-07 item 4, D-08 item 6: 11, about 1,000 summaries held out for experiment C). The same value goes to scripts/run-bounded-pipeline.sh enqueue --holdout-modulus. Whole number 2..1000."
  type        = number
  default     = 11
}

variable "keep_final_snapshot" {
  description = "Keep a final Neptune snapshot when the cluster is destroyed, independently of protect_stateful (Phase 15 D-08 item 1). false (default): dev takes none. true: the S1 session deploy, so that its SESSION teardown leaves scholarchain-<env>-<scope>-graph-final-<UTC time> for S2 to restore. The provider reads skip_final_snapshot from STATE when it destroys, so set it in the plan that CREATES the cluster (a later change of the variable does not retro-fit a cluster already created without it). The snapshot bills storage after teardown (about USD 0.1 per month for 4 GB, UNVERIFIED price); scripts/cleanup.sh keeps it in session mode and lists it for deletion in full mode."
  type        = bool
  default     = false
}

variable "neptune_snapshot_identifier" {
  description = "Restore the Neptune cluster from this cluster snapshot (Phase 15 D-08 item 1: the S2 session passes the name of the snapshot S1's teardown kept, from a read-only `aws rds describe-db-cluster-snapshots`). null (default) creates an empty cluster. If the restored graph does not match S1's load metrics, `scripts/run-bounded-pipeline.sh verify-restored-graph` fails and the session falls back to reloading with start-loaders."
  type        = string
  default     = null
}

variable "container_insights" {
  description = "Enable ECS Container Insights on the cluster (default off; extra CloudWatch cost, see modules/ecs). Turn it on for an experiment session so the dashboard shows desired and running task counts per service; otherwise poll `aws ecs describe-services` as the raw evidence."
  type        = bool
  default     = false
}

variable "worker_backlog_scaling_enabled" {
  description = "Create the embedding-worker backlog scaling policy. false in dev: the worker has no entry point of its own and the embedder service drains the queue."
  type        = bool
  default     = true
}

variable "api_command" {
  description = "Command override for the api role (app-track dependency; null keeps the image entrypoint)."
  type        = list(string)
  default     = null
}

variable "worker_command" {
  description = "Command override for the embedding-worker role (app-track dependency)."
  type        = list(string)
  default     = null
}

variable "log_retention_days" {
  description = "CloudWatch log retention in days."
  type        = number
  default     = 30
}

variable "alarm_actions" {
  description = "Alarm action ARNs (empty until the human decides on notification)."
  type        = list(string)
  default     = []
}
