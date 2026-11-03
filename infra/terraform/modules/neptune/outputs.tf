output "cluster_identifier" {
  description = "Neptune cluster identifier."
  value       = aws_neptune_cluster.this.cluster_identifier
}

output "cluster_resource_id" {
  description = "Cluster resource ID (the neptune-db IAM resource ARN uses this, not the identifier)."
  value       = aws_neptune_cluster.this.cluster_resource_id
}

output "cluster_endpoint" {
  description = "Writer (cluster) endpoint host."
  value       = aws_neptune_cluster.this.endpoint
}

output "reader_endpoint" {
  description = "Reader endpoint host (tf:neptune_reader_endpoint)."
  value       = aws_neptune_cluster.this.reader_endpoint
}

output "cluster_id" {
  description = "Cluster identifier used as the CloudWatch DBClusterIdentifier dimension."
  value       = aws_neptune_cluster.this.id
}

output "port" {
  description = "Neptune port."
  value       = var.port
}

output "bulk_load_role_arn" {
  description = "Cluster-associated bulk-loader role ARN."
  value       = aws_iam_role.bulk_load.arn
}

output "deletion_protection" {
  description = "The cluster's actual deletion_protection attribute (not the input variable)."
  value       = aws_neptune_cluster.this.deletion_protection
}

output "skip_final_snapshot" {
  description = "The cluster's actual skip_final_snapshot attribute."
  value       = aws_neptune_cluster.this.skip_final_snapshot
}

output "staging_prefix" {
  description = "Bulk-load staging prefix in the curated bucket (no trailing slash)."
  value       = local.staging_prefix
}

output "role_permissions_boundaries" {
  description = "permissions_boundary attribute of every IAM role of this module."
  value       = { neptune_bulk_load = aws_iam_role.bulk_load.permissions_boundary }
}
