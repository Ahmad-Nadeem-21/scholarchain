# Pins the project budget (Phase 15 D-01 M6): FIXTURE (mock provider, no credentials, no AWS call).
#
#   terraform -chdir=infra/terraform/modules/foundation init -backend=false && terraform -chdir=infra/terraform/modules/foundation test

mock_provider "aws" {}

variables {
  create_budget       = true
  budget_alert_emails = ["budget-alerts@example.invalid"]
}

run "budget_is_monthly_usd_23_70_gross_with_four_alerts" {
  command = plan

  assert {
    condition     = aws_budgets_budget.project[0].name == "scholarchain-project-budget" && aws_budgets_budget.project[0].limit_amount == "23.70" && aws_budgets_budget.project[0].limit_unit == "USD" && aws_budgets_budget.project[0].time_unit == "MONTHLY"
    error_message = "The budget is scholarchain-project-budget, MONTHLY, USD 23.70."
  }

  assert {
    condition     = one(aws_budgets_budget.project[0].cost_types).include_credit == false
    error_message = "Credits must be excluded: the budget counts gross usage."
  }

  assert {
    condition = (
      length([for n in aws_budgets_budget.project[0].notification : n if n.notification_type == "ACTUAL" && n.threshold_type == "PERCENTAGE" && contains([50, 80, 100], n.threshold)]) == 3 &&
      length([for n in aws_budgets_budget.project[0].notification : n if n.notification_type == "FORECASTED" && n.threshold_type == "PERCENTAGE" && n.threshold == 100]) == 1 &&
      length(aws_budgets_budget.project[0].notification) == 4
    )
    error_message = "Alerts: ACTUAL at 50, 80, 100 percent and FORECASTED at 100 percent, nothing else."
  }
}

run "no_recipient_is_refused" {
  command = plan

  variables {
    budget_alert_emails = []
  }

  expect_failures = [aws_budgets_budget.project]
}

run "no_budget_when_not_created_here" {
  command = plan

  variables {
    create_budget = false
  }

  assert {
    condition     = output.budget_name == null && output.budget_alert_thresholds == null
    error_message = "A root that does not create the budget reports null."
  }
}
