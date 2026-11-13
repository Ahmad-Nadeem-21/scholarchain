output "budget_name" {
  description = "Project budget name, or null when this root does not create it."
  value       = try(aws_budgets_budget.project[0].name, null)
}

output "budget_limit_usd" {
  description = "Project budget limit in USD per month, or null when this root does not create it."
  value       = try(tonumber(aws_budgets_budget.project[0].limit_amount), null)
}

output "budget_alert_thresholds" {
  description = "Percent-of-budget thresholds of the ACTUAL-spend alerts, or null when this root does not create it."
  value       = var.create_budget ? var.budget_actual_alert_percentages : null
}

output "budget_forecast_alert_thresholds" {
  description = "Percent-of-budget thresholds of the FORECASTED-spend alerts, or null when this root does not create it."
  value       = var.create_budget ? var.budget_forecast_alert_percentages : null
}
