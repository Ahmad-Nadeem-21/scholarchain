variable "name_prefix" {
  description = "scholarchain-<env>-<scope>; load balancer and target group names are <name_prefix>-alb and <name_prefix>-api (32 characters at most)."
  type        = string
}

variable "vpc_id" {
  description = "VPC ID."
  type        = string
}

variable "subnet_ids" {
  description = "Private application subnet IDs (two Availability Zones; an ALB needs two). Never public subnets."
  type        = list(string)

  validation {
    condition     = length(var.subnet_ids) >= 2
    error_message = "An Application Load Balancer needs subnets in at least two Availability Zones."
  }
}

variable "security_group_id" {
  description = "Load balancer security group (ingress only from the client group)."
  type        = string
}

variable "api_port" {
  description = "api container port (contract C-3)."
  type        = number
  default     = 8080
}

variable "health_check_path" {
  description = "Target group health check path (contract section 6: /readyz for traffic)."
  type        = string
  default     = "/readyz"
}

variable "forwarded_path_patterns" {
  description = "Path patterns the listener forwards to the api target group. Everything else is a fixed 404. Patterns must start with / and may use only letters, digits, / _ - . * ?; a pattern that could match /metrics is refused."
  type        = list(string)
  default     = ["/v1/*", "/healthz", "/readyz"]

  validation {
    condition     = length(var.forwarded_path_patterns) > 0 && length(var.forwarded_path_patterns) <= 5
    error_message = "forwarded_path_patterns needs 1 to 5 patterns."
  }

  validation {
    condition     = alltrue([for p in var.forwarded_path_patterns : can(regex("^/[A-Za-z0-9/_*?.-]*$", p))])
    error_message = "Each forwarded path pattern must start with / and use only letters, digits, / _ - . * ?."
  }

  # Glob -> regex (. escaped, * -> .*, ? -> .), matched case-insensitively against /metrics, the
  # sub-paths /metrics/ and /metrics/x and the case variants /Metrics and /METRICS: a match is
  # refused (12b review m2). The ALB itself matches path patterns case-sensitively.
  validation {
    condition = alltrue([
      for p in var.forwarded_path_patterns :
      !anytrue([
        for probe in ["/metrics", "/metrics/", "/metrics/x", "/Metrics", "/METRICS", "/Metrics/x"] :
        can(regex("(?i)^${replace(replace(replace(p, ".", "\\."), "*", ".*"), "?", ".")}$", probe))
      ])
    ])
    error_message = "A forwarded path pattern could match /metrics, /metrics/, /metrics/x or a case variant. /metrics is never routed by the load balancer (phase-11 D-03 item 1)."
  }
}

variable "blocked_path_patterns" {
  description = "Path patterns answered with a fixed 404 at priority 1: path-normalisation tricks and anything containing metrics. '%' is not a legal path-pattern character (the ALB rejects it) and the ALB normalises the URI before matching, so no percent-encoded pattern is listed. An ALB rule allows at most 5 wildcard characters, so the default (two patterns, two wildcards each) stays within it."
  type        = list(string)
  default     = ["*..*", "*metrics*"]

  validation {
    condition     = length(var.blocked_path_patterns) > 0 && length(var.blocked_path_patterns) <= 5
    error_message = "blocked_path_patterns needs 1 to 5 patterns (an ALB rule holds at most 5 condition values)."
  }

  # The metrics block cannot be overridden away (12b review m2).
  validation {
    condition     = contains(var.blocked_path_patterns, "*metrics*")
    error_message = "blocked_path_patterns must still contain *metrics*."
  }

  # Legal ALB path-pattern characters only (no '%'), and at most 5 wildcards in the rule.
  validation {
    condition     = alltrue([for p in var.blocked_path_patterns : can(regex("^[A-Za-z0-9_.$/~\"'@:+&*?-]+$", p))]) && length(regexall("[*?]", join("", var.blocked_path_patterns))) <= 5
    error_message = "blocked_path_patterns may use only legal ALB path-pattern characters (not %) and at most 5 wildcard characters in total."
  }
}

variable "certificate_arn" {
  description = "ACM certificate ARN. Null serves HTTP on 80 inside the private network; a value serves HTTPS on 443."
  type        = string
  default     = null
}

variable "ssl_policy" {
  description = "TLS policy of the HTTPS listener."
  type        = string
  default     = "ELBSecurityPolicy-TLS13-1-2-2021-06"
}

variable "access_log_bucket_name" {
  description = "Access-log bucket (modules/access_logs); prefix alb/."
  type        = string
}

variable "deletion_protection" {
  description = "Load balancer deletion protection (true in staging)."
  type        = bool
}

variable "idle_timeout_seconds" {
  description = "Connection idle timeout. The api per-route timeouts are shorter."
  type        = number
  default     = 60
}
