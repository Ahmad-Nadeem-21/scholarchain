variable "environment" {
  description = "Approved environment (dev or staging). One bootstrap state per environment."
  type        = string

  validation {
    condition     = contains(["dev", "staging"], var.environment)
    error_message = "environment must be dev or staging."
  }
}

variable "region" {
  description = "AWS Region. us-east-1 (integration contract section 9)."
  type        = string
  default     = "us-east-1"

  validation {
    condition     = var.region == "us-east-1"
    error_message = "Only us-east-1 is approved."
  }
}

variable "owner" {
  description = "Owner tag value."
  type        = string
  default     = "scholarchain-course"
}

variable "allowed_account_id" {
  description = "Optional 12-digit account ID the provider is restricted to. Supplied by the human at plan time."
  type        = string
  default     = null
}

variable "apply_trusted_principal_arns" {
  description = "Principals (the human operator or the approved deployment path) allowed to assume the Terraform apply role. At least one."
  type        = list(string)

  validation {
    condition     = length(var.apply_trusted_principal_arns) > 0 && alltrue([for a in var.apply_trusted_principal_arns : can(regex("^arn:aws[a-z-]*:iam::[0-9]{12}:(role|user)/.+$", a))])
    error_message = "apply_trusted_principal_arns needs at least one IAM role or user ARN."
  }
}

variable "cleanup_trusted_principal_arns" {
  description = "Principals allowed to assume the cleanup role (the only identity with delete actions). Assumption requires MFA. At least one."
  type        = list(string)

  validation {
    condition     = length(var.cleanup_trusted_principal_arns) > 0 && alltrue([for a in var.cleanup_trusted_principal_arns : can(regex("^arn:aws[a-z-]*:iam::[0-9]{12}:(role|user)/.+$", a))])
    error_message = "cleanup_trusted_principal_arns needs at least one IAM role or user ARN."
  }
}

variable "state_bucket_name" {
  description = "Name of the Terraform state bucket (one-time human bootstrap, outside this stack; see environments/dev/backend.tf). The roles may read and write only the objects under <environment>/ (the key <environment>/terraform.tfstate and its lock file)."
  type        = string
}

variable "manages_project_budget" {
  description = "True when this environment's root creates the account-level project budget, so its apply and cleanup roles get budgets:ModifyBudget on it. Null means true for dev and false for staging (the dev root creates the budget)."
  type        = bool
  default     = null
}

variable "session_seconds" {
  description = "Maximum session duration of both roles."
  type        = number
  default     = 3600
}
