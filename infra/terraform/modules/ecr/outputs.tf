output "repository_url" {
  description = "Repository URL (image = url:<git sha>)."
  value       = local.repository.repository_url
}

output "repository_arn" {
  description = "Repository ARN."
  value       = local.repository.arn
}

output "repository_name" {
  description = "Repository name."
  value       = local.repository.name
}

output "protected" {
  description = "True when the repository is the prevent_destroy variant (derived from the resource that exists)."
  value       = length(aws_ecr_repository.protected) == 1
}
