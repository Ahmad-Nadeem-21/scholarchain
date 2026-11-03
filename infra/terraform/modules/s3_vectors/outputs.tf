output "vector_bucket_name" {
  description = "Vector bucket name (tf:vector_bucket_name)."
  value       = local.vector_bucket.vector_bucket_name
}

output "vector_bucket_arn" {
  description = "Vector bucket ARN."
  value       = local.vector_bucket.vector_bucket_arn
}

output "index_names" {
  description = "Index names by index type."
  value       = { for k, i in local.index : k => i.index_name }
}

output "index_arns" {
  description = "Index ARNs by index type (tf:vector_index_arns)."
  value       = { for k, i in local.index : k => i.index_arn }
}

output "protected" {
  description = "True when the vector bucket and indexes are the prevent_destroy variant (derived from the resources that exist)."
  value       = length(aws_s3vectors_vector_bucket.protected) == 1 && length(aws_s3vectors_index.protected) == length(local.index_types)
}
