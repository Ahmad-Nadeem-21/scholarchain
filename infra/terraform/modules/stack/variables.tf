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

variable "emr_release_label" {
  description = "Pinned EMR 7.x release label."
  type        = string
  default     = "emr-7.10.0"
}

variable "emr_instance_type" {
  description = "EMR primary and core instance type."
  type        = string
  default     = "m5.xlarge"
}

variable "emr_core_instance_count" {
  description = "Initial EMR core node count."
  type        = number
  default     = 1
}

variable "emr_max_total_instances" {
  description = "EMR total instance ceiling, primary included (approved placeholder 5; raising it is a human gate). Default 4: 4 x 4 vCPUs fits the 16 vCPU quota (phase-12 D-03 item 10)."
  type        = number
  default     = 4
}

variable "emr_max_vcpus" {
  description = "Ceiling on the vCPUs of the EMR cluster at its largest (emr_max_total_instances x the vCPUs of emr_instance_type). Default 16, the On-Demand Standard vCPU quota (phase-12 D-03 item 10)."
  type        = number
  default     = 16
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
  description = "SCHOLARCHAIN_SYNTHESIS_MODEL_ID: the Haiku inference profile (Phase 10 D-02 C-8). The iam module grants the same profile."
  type        = string
  default     = "us.anthropic.claude-haiku-5-5"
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
