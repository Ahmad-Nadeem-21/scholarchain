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

variable "sso_account_id" {
  description = "12-digit account ID of the human's IAM Identity Center administrator role. The tf-apply, tf-plan and ops-read roles trust only role/aws-reserved/sso.amazonaws.com/AWSReservedSSO_<sso_permission_set_name>_* in this account (phase-12 D-03 item 3). Supplied by the human at plan time (-var or an untracked tfvars file); never hardcoded."
  type        = string

  validation {
    condition     = can(regex("^[0-9]{12}$", var.sso_account_id))
    error_message = "sso_account_id must be a 12-digit AWS account ID."
  }
}

variable "sso_permission_set_name" {
  description = "Name of the Identity Center permission set of the human's administrator role (the AWSReservedSSO_<name>_<suffix> role). A fixed name, never a pattern."
  type        = string
  default     = "AdministratorAccess"

  validation {
    condition     = can(regex("^[A-Za-z0-9+=,.@_-]{1,32}$", var.sso_permission_set_name))
    error_message = "sso_permission_set_name must be 1 to 32 permission-set name characters (letters, digits and + = , . @ _ -), with no wildcard and no slash."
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

variable "create_budget" {
  description = "Create the account-level project budget (USD 50; alerts at 15, 30, 45) in THIS bootstrap state (phase-12 D-02 item 4). Null means true for dev and false for staging, so the account has exactly one. The budget is outside every stack state, so a stack cleanup never removes it."
  type        = bool
  default     = null
}

variable "budget_alert_emails" {
  description = "Budget alert recipients. Supplied by the human outside source control (-var or an untracked tfvars file). At least one address is required when the budget is created."
  type        = list(string)
  default     = []

  validation {
    condition     = length(var.budget_alert_emails) > 0 || !(var.create_budget == null ? var.environment == "dev" : var.create_budget)
    error_message = "budget_alert_emails needs at least one address when this bootstrap creates the project budget (the dev bootstrap by default)."
  }
}

variable "session_seconds" {
  description = "Maximum session duration of both roles."
  type        = number
  default     = 3600
}
