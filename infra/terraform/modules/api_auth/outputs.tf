output "secret_arn" {
  description = "tf:api_auth_secret_arn (SCHOLARCHAIN_API_AUTH_SECRET_ARN). ARN only; the value is never an output."
  value       = aws_secretsmanager_secret.this.arn
}

output "secret_name" {
  description = "Secret name (for the human's put-secret-value command)."
  value       = aws_secretsmanager_secret.this.name
}
