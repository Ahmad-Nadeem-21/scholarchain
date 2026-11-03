variable "project" {
  description = "Project name root used in the bucket name."
  type        = string
  default     = "scholarchain"
}

variable "environment" {
  description = "Approved environment (dev or staging)."
  type        = string
}

variable "force_destroy" {
  description = "Allow destroying the bucket with objects in it. Access logs are disposable operational data: true in dev, false in staging."
  type        = bool
}

variable "expiry_days" {
  description = "Days after which access logs expire."
  type        = number
  default     = 30
}
