output "apply_role_arn" {
  description = "Apply-role ARN. The human configures an AWS profile that assumes it (role_arn plus source_profile); scripts/plan.sh and the apply step of scripts/deploy.sh run under that profile and check that the caller is this role."
  value       = aws_iam_role.apply.arn
}

output "plan_role_arn" {
  description = "Plan-role ARN (read plus plan permissions only). The human configures an AWS profile that assumes it; scripts/plan.sh and scripts/rollback.sh plan run under it."
  value       = aws_iam_role.plan.arn
}

output "ops_read_role_arn" {
  description = "Read-only operations role ARN. The human configures an AWS profile that assumes it; scripts/deploy.sh verify, scripts/cleanup.sh inventory and report and scripts/rollback.sh list run under it."
  value       = aws_iam_role.ops_read.arn
}

output "cleanup_role_arn" {
  description = "Cleanup-role ARN (assumed with MFA through a human-configured AWS profile, by scripts/cleanup.sh after the inventory and the human's confirmation)."
  value       = aws_iam_role.cleanup.arn
}

output "permissions_boundary_arn" {
  description = "ARN of the stack permissions-boundary policy. Pass it to the environment root as var.permissions_boundary_arn (scripts/plan.sh); every IAM role of the stack carries it."
  value       = aws_iam_policy.boundary.arn
}

output "budget_name" {
  description = "Project budget name (null when this bootstrap does not create it)."
  value       = module.foundation.budget_name
}

output "budget_limit_usd" {
  description = "Project budget limit in USD (null when not created here)."
  value       = module.foundation.budget_limit_usd
}

output "budget_alert_thresholds" {
  description = "Absolute USD alert thresholds of the project budget (null when not created here)."
  value       = module.foundation.budget_alert_thresholds
}

output "permissions_boundary_policy_characters" {
  description = "Size of the boundary policy document without whitespace (IAM limit for a managed policy: 6144)."
  value       = length(replace(local.boundary_policy, "/\\s/", ""))
}

output "managed_policy_characters" {
  description = "Size without whitespace of every managed policy part of the apply and cleanup roles that is built by jsonencode (limit 6144 each)."
  value = {
    for k, v in merge(
      { for k2, v2 in local.apply_policies : "apply-${k2}" => v2 },
      { for k2, v2 in local.cleanup_policies : "cleanup-${k2}" => v2 },
      { for k2, v2 in local.plan_policies : "plan-${k2}" => v2 },
      { for k2, v2 in local.ops_policies : "ops-read-${k2}" => v2 },
    ) : k => length(replace(v, "/\\s/", ""))
  }
}
