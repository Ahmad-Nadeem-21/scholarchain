output "state_machine_arn" {
  description = "Bounded pipeline state machine ARN."
  value       = try(aws_sfn_state_machine.this[0].arn, null)
}

output "state_machine_name" {
  description = "Bounded pipeline state machine name (the deploy role's start permission is built from this name)."
  value       = try(aws_sfn_state_machine.this[0].name, null)
}

output "role_arn" {
  description = "State machine execution role ARN."
  value       = try(aws_iam_role.this[0].arn, null)
}

output "role_permissions_boundaries" {
  description = "permissions_boundary attribute of every IAM role of this module."
  value       = { for r in aws_iam_role.this : "pipeline_states" => r.permissions_boundary }
}

output "definition_json" {
  description = "The state machine definition (jsonencode of local.definition). Known at plan time when the inputs are (render_only instance with placeholder inputs: scripts/plan.sh validates it with the Step Functions API when the real definition is unknown until apply)."
  value       = jsonencode(local.definition)
}
