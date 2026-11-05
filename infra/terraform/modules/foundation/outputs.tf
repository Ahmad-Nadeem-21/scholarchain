output "budget_name" {
  description = "Project budget name, or null when this root does not create it."
  value       = try(aws_budgets_budget.project[0].name, null)
}

output "budget_limit_usd" {
  description = "Project budget limit in USD, or null when this root does not create it."
  value       = try(tonumber(aws_budgets_budget.project[0].limit_amount), null)
}

output "budget_alert_thresholds" {
  description = "Absolute USD alert thresholds of the budget, or null when this root does not create it."
  value       = var.create_budget ? var.budget_alert_thresholds : null
}
