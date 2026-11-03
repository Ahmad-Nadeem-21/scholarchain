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
  description = "Project budget in USD (Phase 10 D-02 C-11)."
  type        = number
  default     = 50
}

variable "budget_alert_thresholds" {
  description = "Absolute USD alert thresholds (Phase 10 D-02 C-11: 15, 30, 45)."
  type        = list(number)
  default     = [15, 30, 45]
}

variable "budget_alert_emails" {
  description = "Budget alert recipients. Supplied outside source control; never committed."
  type        = list(string)
  default     = []
}
