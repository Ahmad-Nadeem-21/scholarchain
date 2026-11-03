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
  description = "ARN of policy scholarchain-dev-stack-boundary (output permissions_boundary_arn of infra/terraform/bootstrap for dev). Set as permissions_boundary on every IAM role of the stack. No default: supplied at plan time by scripts/plan.sh."
  type        = string

  validation {
    condition     = can(regex("^arn:aws[a-z-]*:iam::[0-9]{12}:policy/scholarchain-dev-stack-boundary$", var.permissions_boundary_arn))
    error_message = "permissions_boundary_arn must be the ARN of policy scholarchain-dev-stack-boundary."
  }
}

variable "create_budget" {
  description = "Create the project AWS Budget (USD 50; alerts at 15, 30, 45). True in dev only, so there is exactly one."
  type        = bool
  default     = true
}

variable "budget_alert_emails" {
  description = "Budget alert recipients. Supplied outside source control at plan time (-var or an untracked tfvars file)."
  type        = list(string)
  default     = []
}

variable "image_tag" {
  description = "Git SHA image tag. No default; scripts/plan.sh and scripts/deploy.sh pass the commit."
  type        = string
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
  description = "EMR total instance ceiling, primary included. 5 is the approved placeholder (docs/agents.md escalation rule 6); raising it is a human gate."
  type        = number
  default     = 5

  validation {
    condition     = var.emr_max_total_instances >= 2 && var.emr_max_total_instances <= 5
    error_message = "emr_max_total_instances must be between 2 and 5."
  }
}
