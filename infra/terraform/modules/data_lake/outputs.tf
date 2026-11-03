output "raw_bucket_name" {
  description = "Raw bucket name (tf:raw_bucket_name)."
  value       = local.bucket["raw"].bucket
}

output "raw_bucket_arn" {
  description = "Raw bucket ARN."
  value       = local.bucket["raw"].arn
}

output "curated_bucket_name" {
  description = "Curated bucket name (tf:curated_bucket_name)."
  value       = local.bucket["curated"].bucket
}

output "curated_bucket_arn" {
  description = "Curated bucket ARN."
  value       = local.bucket["curated"].arn
}

output "artifact_bucket_name" {
  description = "Artifact bucket name (tf:artifact_bucket_name)."
  value       = local.bucket["artifact"].bucket
}

output "artifact_bucket_arn" {
  description = "Artifact bucket ARN."
  value       = local.bucket["artifact"].arn
}

output "controls" {
  description = "Facts about the controls attached to the buckets, derived from the resources that exist (asserted by environments/dev/tests/stateful_tier.tftest.hcl)."
  value = {
    public_access_blocked = length(aws_s3_bucket_public_access_block.this) == 3 && alltrue([
      for b in values(aws_s3_bucket_public_access_block.this) :
      b.block_public_acls && b.block_public_policy && b.ignore_public_acls && b.restrict_public_buckets
    ])
    kms_default_encryption = length(aws_s3_bucket_server_side_encryption_configuration.this) == 3 && alltrue([
      for e in values(aws_s3_bucket_server_side_encryption_configuration.this) :
      alltrue(flatten([for r in e.rule : [for d in r.apply_server_side_encryption_by_default : d.sse_algorithm == "aws:kms"]]))
    ])
    logged_buckets    = length(aws_s3_bucket_logging.this)
    versioned_buckets = length(aws_s3_bucket_versioning.this)
    lifecycle_rules = {
      raw      = length(aws_s3_bucket_lifecycle_configuration.raw.rule)
      curated  = length(aws_s3_bucket_lifecycle_configuration.curated.rule)
      artifact = length(aws_s3_bucket_lifecycle_configuration.artifact.rule)
    }
  }
}

output "protected" {
  description = "True when the buckets are the prevent_destroy variant (derived from the resources that exist)."
  value       = length(aws_s3_bucket.protected) == 3
}
