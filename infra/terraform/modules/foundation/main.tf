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

# One AWS Budget for the whole project. Phase 15 D-01 (M6): USD 23.70 per month on GROSS usage
# (credits excluded from the budget, so credit-covered spend still counts), alerts at 50, 80 and
# 100 percent of ACTUAL spend and at 100 percent of FORECASTED spend. The hard project limit is
# USD 25; 23.70 leaves the 1.30 margin the human chose.
# It is account-level and cost-based. The cost-allocation tag filter is not used because a tag
# must be activated by a human in the billing console before a budget can filter on it.
# Only the dev BOOTSTRAP root creates it (create_budget, phase-12 D-02 item 4), so it is outside
# every stack state and a stack cleanup cannot remove it. The console-created "My Monthly Cost
# Budget" is the human's and is not modelled here.
resource "aws_budgets_budget" "project" {
  count = var.create_budget ? 1 : 0

  name         = "${var.project}-project-budget"
  budget_type  = "COST"
  limit_amount = format("%.2f", var.budget_limit_usd)
  limit_unit   = "USD"
  time_unit    = "MONTHLY"

  # Every cost type is set explicitly (an unset flag could be sent as false and understate the
  # spend). Only credits are excluded: the budget measures usage before credits.
  cost_types {
    include_credit             = false
    include_discount           = true
    include_other_subscription = true
    include_recurring          = true
    include_refund             = true
    include_subscription       = true
    include_support            = true
    include_tax                = true
    include_upfront            = true
    use_amortized              = false
    use_blended                = false
  }

  dynamic "notification" {
    for_each = toset([for t in var.budget_actual_alert_percentages : tostring(t)])
    content {
      comparison_operator        = "GREATER_THAN"
      threshold                  = tonumber(notification.value)
      threshold_type             = "PERCENTAGE"
      notification_type          = "ACTUAL"
      subscriber_email_addresses = var.budget_alert_emails
    }
  }

  dynamic "notification" {
    for_each = toset([for t in var.budget_forecast_alert_percentages : tostring(t)])
    content {
      comparison_operator        = "GREATER_THAN"
      threshold                  = tonumber(notification.value)
      threshold_type             = "PERCENTAGE"
      notification_type          = "FORECASTED"
      subscriber_email_addresses = var.budget_alert_emails
    }
  }

  lifecycle {
    precondition {
      condition     = length(var.budget_alert_emails) > 0
      error_message = "budget_alert_emails must hold at least one address when create_budget is true (supplied through an untracked tfvars file or TF_VAR_budget_alert_emails; never committed)."
    }
  }
}
