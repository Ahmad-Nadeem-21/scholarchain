output "state_machine_arn" {
  description = "Bounded pipeline state machine ARN."
  value       = aws_sfn_state_machine.this.arn
}

output "state_machine_name" {
  description = "Bounded pipeline state machine name (the deploy role's start permission is built from this name)."
  value       = aws_sfn_state_machine.this.name
}

output "role_arn" {
  description = "State machine execution role ARN."
  value       = aws_iam_role.this.arn
}

output "role_permissions_boundaries" {
  description = "permissions_boundary attribute of every IAM role of this module."
  value       = { pipeline_states = aws_iam_role.this.permissions_boundary }
}
