output "bucket_name" {
  description = "Access-log bucket name. Depends on the bucket policy so that log producers (the ALB, S3 server access logging) are created after delivery is permitted."
  value       = aws_s3_bucket.this.bucket

  depends_on = [aws_s3_bucket_policy.this]
}

output "bucket_arn" {
  description = "Access-log bucket ARN."
  value       = aws_s3_bucket.this.arn
}
