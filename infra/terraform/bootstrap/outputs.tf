output "apply_role_arn" {
  description = "Terraform apply role ARN (scripts/deploy.sh assumes it after the approved plan checksum)."
  value       = aws_iam_role.apply.arn
}

output "cleanup_role_arn" {
  description = "Terraform cleanup role ARN (scripts/cleanup.sh assumes it with MFA after the inventory and the human's confirmation)."
  value       = aws_iam_role.cleanup.arn
}

output "permissions_boundary_arn" {
  description = "ARN of the stack permissions-boundary policy. Pass it to the environment root as var.permissions_boundary_arn (scripts/plan.sh); every IAM role of the stack carries it."
  value       = aws_iam_policy.boundary.arn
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
    ) : k => length(replace(v, "/\\s/", ""))
  }
}
