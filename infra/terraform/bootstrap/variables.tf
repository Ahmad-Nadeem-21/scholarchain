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
  description = "12-digit account ID of the human's IAM Identity Center administrator role. The tf-apply, tf-plan, ops-read and tf-cleanup roles trust only role/aws-reserved/sso.amazonaws.com/<sso_role_name> in this account (phase-13 D-02 items 3 and 4). Supplied by the human at plan time (-var or an untracked tfvars file); never hardcoded."
  type        = string

  validation {
    condition     = can(regex("^[0-9]{12}$", var.sso_account_id))
    error_message = "sso_account_id must be a 12-digit AWS account ID."
  }

  # Review-1 m4: the trust names the account root of THIS account. A different account would trust
  # a foreign principal, so the value must equal allowed_account_id when that is set; the caller
  # account is compared by a postcondition on the aws_caller_identity data source in main.tf.
  validation {
    condition     = var.allowed_account_id == null || var.sso_account_id == var.allowed_account_id
    error_message = "sso_account_id must equal allowed_account_id: the four Terraform identities trust the SSO role of the bootstrap account only."
  }
}

variable "sso_role_name" {
  description = "Exact name of the human's IAM Identity Center administrator role, including the generated suffix: AWSReservedSSO_<permission-set>_<hex suffix>. REQUIRED, no default: the human supplies it in the untracked tfvars file (phase-13 D-02 item 4). The four Terraform identities trust exactly this one role (ArnEquals on aws:PrincipalArn); a wildcard is refused."
  type        = string

  validation {
    condition     = can(regex("^AWSReservedSSO_[A-Za-z0-9+=,.@_-]+$", var.sso_role_name)) && length(var.sso_role_name) <= 64
    error_message = "sso_role_name must be an exact Identity Center role name AWSReservedSSO_<permission-set>_<suffix> (letters, digits and + = , . @ _ - only; no wildcard, no slash; at most 64 characters)."
  }
}

variable "state_bucket_name" {
  description = "Name of the Terraform state bucket CREATED by this bootstrap (phase-13 D-02 item 14), one per environment, e.g. scholarchain-tfstate-<env>-<ACCOUNT_ID>. Supplied by the human (no account ID in source). It must NOT start with scholarchain-dev- or scholarchain-staging- (those prefixes are the environments' cleanup grants), and must be a valid S3 bucket name. The roles reach only <environment>/terraform.tfstate and its .tflock object."
  type        = string

  validation {
    condition     = can(regex("^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$", var.state_bucket_name)) && !can(regex("^scholarchain-(dev|staging)-", var.state_bucket_name))
    error_message = "state_bucket_name must be a valid S3 bucket name (3 to 63 lower-case letters, digits, '.' and '-') and must not start with scholarchain-dev- or scholarchain-staging- (every environment's cleanup grants cover that prefix)."
  }
}

variable "create_budget" {
  description = "Create the account-level project budget (USD 23.70 per month on gross usage; ACTUAL alerts at 50, 80, 100 percent and a FORECASTED alert at 100 percent, Phase 15 D-01 M6) in THIS bootstrap state (phase-12 D-02 item 4). Null means true for dev and false for staging, so the account has exactly one. The budget is outside every stack state, so a stack cleanup never removes it."
  type        = bool
  default     = null
}

variable "budget_alert_emails" {
  description = "Budget alert recipients. Supplied by the human outside source control: an untracked tfvars file (for example bootstrap/local.auto.tfvars, git-ignored by the human) or the environment variable TF_VAR_budget_alert_emails='[\"you@example.com\"]'. NEVER committed. At least one address is required when the budget is created."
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
