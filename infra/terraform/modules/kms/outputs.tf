output "key_arn" {
  description = "ARN of the environment key (tf:kms_key_arn)."
  value       = local.key.arn
}

output "key_id" {
  description = "Key ID of the environment key."
  value       = local.key.key_id
}

output "alias_name" {
  description = "Alias of the environment key."
  value       = aws_kms_alias.env.name
}

output "protected" {
  description = "True when the key is the prevent_destroy variant (derived from the resource that exists)."
  value       = length(aws_kms_key.protected) == 1
}
