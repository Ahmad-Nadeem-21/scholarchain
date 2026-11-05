# Foundation: the project AWS Budget. The required tag set (Project, Environment, RunScope,
# Owner, ManagedBy, Contract) is defined once in each environment root (locals.required_tags)
# and applied through the provider default_tags block, because a provider block cannot read
# module outputs. Provider versions are pinned in each environment root (versions.tf) and
# recorded in the committed .terraform.lock.hcl; modules declare only the provider source.

terraform {
  required_version = ">= 1.10.0, < 2.0.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "6.71.0"
    }
  }
}

# One AWS Budget for the whole project (Phase 10 D-02 C-11: USD 50, alerts at USD 15, 30, 45).
# It is account-level and cost-based. The cost-allocation tag filter is not used because a tag
# must be activated by a human in the billing console before a budget can filter on it.
# Only the dev BOOTSTRAP root creates it (create_budget, phase-12 D-02 item 4), so it is outside
# every stack state and a stack cleanup cannot remove it.
resource "aws_budgets_budget" "project" {
  count = var.create_budget ? 1 : 0

  name         = "${var.project}-project-budget"
  budget_type  = "COST"
  limit_amount = tostring(var.budget_limit_usd)
  limit_unit   = "USD"
  time_unit    = "MONTHLY"

  dynamic "notification" {
    for_each = toset([for t in var.budget_alert_thresholds : tostring(t)])
    content {
      comparison_operator        = "GREATER_THAN"
      threshold                  = tonumber(notification.value)
      threshold_type             = "ABSOLUTE_VALUE"
      notification_type          = "ACTUAL"
      subscriber_email_addresses = var.budget_alert_emails
    }
  }

  lifecycle {
    precondition {
      condition     = length(var.budget_alert_emails) > 0
      error_message = "budget_alert_emails must hold at least one address when create_budget is true."
    }
  }
}
