variable "region" {
  description = "AWS Region. us-east-1 (integration contract section 9)."
  type        = string
  default     = "us-east-1"

  validation {
    condition     = var.region == "us-east-1"
    error_message = "Only us-east-1 is approved; another Region needs a human decision and a contract change."
  }
}

variable "run_scope" {
  description = "Run scope. bounded only in 12a (contract C-2)."
  type        = string
  default     = "bounded"
}

variable "owner" {
  description = "Owner tag value (a team or course label)."
  type        = string
  default     = "scholarchain-course"
}

variable "allowed_account_id" {
  description = "Optional 12-digit account ID the provider is restricted to. Supplied by the human at plan time."
  type        = string
  default     = null
}

variable "permissions_boundary_arn" {
  description = "ARN of policy scholarchain-staging-stack-boundary (output permissions_boundary_arn of infra/terraform/bootstrap for staging). Set as permissions_boundary on every IAM role of the stack. No default: supplied at plan time by scripts/plan.sh."
  type        = string

  validation {
    condition     = can(regex("^arn:aws[a-z-]*:iam::[0-9]{12}:policy/scholarchain-staging-stack-boundary$", var.permissions_boundary_arn))
    error_message = "permissions_boundary_arn must be the ARN of policy scholarchain-staging-stack-boundary."
  }
}

variable "image_tag" {
  description = "Git SHA image tag. No default; scripts/plan.sh and scripts/deploy.sh pass the commit."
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

variable "deploy_trusted_principal_arns" {
  description = "Principals allowed to assume the application deployment role."
  type        = list(string)
  default     = []
}

variable "extra_environment" {
  description = "Additional SCHOLARCHAIN_* entries (human-approved graph windows, policy versions, thresholds)."
  type        = map(string)
  default     = {}
}

variable "neptune_max_ncu" {
  description = "Neptune maximum NCU (declared scale maximum)."
  type        = number
  default     = 4
}

variable "api_min_tasks" {
  description = "api autoscaling minimum (0 until the first image is pushed)."
  type        = number
  default     = 0
}

variable "api_max_tasks" {
  description = "api autoscaling maximum (declared scale maximum)."
  type        = number
  default     = 2
}

variable "worker_min_tasks" {
  description = "embedding-worker autoscaling minimum."
  type        = number
  default     = 0
}

variable "worker_max_tasks" {
  description = "embedding-worker autoscaling maximum (declared scale maximum)."
  type        = number
  default     = 2
}

variable "api_command" {
  description = "Command override for the api role (null keeps the image entrypoint)."
  type        = list(string)
  default     = null
}

variable "worker_command" {
  description = "Command override for the embedding-worker role."
  type        = list(string)
  default     = null
}

variable "alarm_actions" {
  description = "Alarm action ARNs (empty until the human decides)."
  type        = list(string)
  default     = []
}

variable "alb_certificate_arn" {
  description = "ACM certificate ARN for an HTTPS internal listener. Null serves HTTP on 80 inside the private network (reached through SSM port forwarding)."
  type        = string
  default     = null
}

variable "loader_commands" {
  description = "Default container command per loader (graph, run, vector). App-track dependency; normally supplied in the pipeline execution input."
  type        = map(list(string))
  default     = {}
}

variable "alarm_emails" {
  description = "E-mail addresses subscribed to the alarm topic. Supplied outside source control at plan time."
  type        = list(string)
  default     = []
}

variable "emr_max_total_instances" {
  description = "EMR total instance ceiling, primary included. 5 is the approved placeholder (docs/agents.md escalation rule 6); raising it is a human gate. Default 4: 1 primary + 3 core of 4 vCPUs = 16 vCPUs (phase-12 D-03 item 10)."
  type        = number
  default     = 4

  validation {
    condition     = var.emr_max_total_instances >= 2 && var.emr_max_total_instances <= 5
    error_message = "emr_max_total_instances must be between 2 and 5."
  }
}

variable "emr_max_vcpus" {
  description = "Ceiling on the vCPUs of the EMR cluster at its largest (emr_max_total_instances x vCPUs of the instance type). 16 is the account's On-Demand Standard vCPU quota (phase-12 D-03 item 10); a higher value needs the quota increase and the human's decision. The plan is refused when the cluster would exceed it."
  type        = number
  default     = 16

  validation {
    condition     = var.emr_max_vcpus >= 4 && var.emr_max_vcpus <= 64
    error_message = "emr_max_vcpus must be between 4 and 64."
  }
}
