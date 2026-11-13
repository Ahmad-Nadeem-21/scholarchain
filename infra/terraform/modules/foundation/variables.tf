variable "project" {
  description = "Project name root used in the budget name."
  type        = string
  default     = "scholarchain"
}

variable "create_budget" {
  description = "Create the project AWS Budget in this root. Exactly one root should set it true."
  type        = bool
  default     = false
}

variable "budget_limit_usd" {
  description = "Project budget in USD per month (Phase 15 D-01 M6: 23.70, under the USD 25 hard limit)."
  type        = number
  default     = 23.7
}

variable "budget_actual_alert_percentages" {
  description = "Percent-of-budget thresholds that alert on ACTUAL spend (Phase 15 D-01 M6: 50, 80, 100)."
  type        = list(number)
  default     = [50, 80, 100]
}

variable "budget_forecast_alert_percentages" {
  description = "Percent-of-budget thresholds that alert on FORECASTED spend (Phase 15 D-01 M6: 100)."
  type        = list(number)
  default     = [100]
}

variable "budget_alert_emails" {
  description = "Budget alert recipients. Supplied outside source control; never committed."
  type        = list(string)
  default     = []
}
