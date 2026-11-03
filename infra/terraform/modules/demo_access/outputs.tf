output "instance_id" {
  description = "SSM port-forwarding target instance ID."
  value       = aws_instance.this.id
}

output "role_arn" {
  description = "Demo-access host role ARN."
  value       = aws_iam_role.this.arn
}

output "role_permissions_boundaries" {
  description = "permissions_boundary attribute of every IAM role of this module."
  value       = { demo_access = aws_iam_role.this.permissions_boundary }
}
