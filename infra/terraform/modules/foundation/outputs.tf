output "budget_name" {
  description = "Project budget name, or null when this root does not create it."
  value       = try(aws_budgets_budget.project[0].name, null)
}
