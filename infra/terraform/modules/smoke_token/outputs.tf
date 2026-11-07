output "secret_arn" {
  description = "Smoke token secret ARN (tf:smoke_token_secret_arn). ARN only; the value is never an output and no role may read it."
  value       = aws_secretsmanager_secret.this.arn
}

output "secret_name" {
  description = "Secret name (for the human's put-secret-value and get-secret-value commands under the SSO profile)."
  value       = aws_secretsmanager_secret.this.name
}
