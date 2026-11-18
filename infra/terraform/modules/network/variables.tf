variable "name_prefix" {
  description = "Resource name prefix, for example scholarchain-dev."
  type        = string
}

variable "environment" {
  description = "Approved environment (dev or staging)."
  type        = string
}

variable "run_scope" {
  description = "Run scope (bounded or full); part of the job output prefixes in the S3 endpoint policy."
  type        = string
}

variable "permissions_boundary_arn" {
  description = "ARN of the environment's stack permissions-boundary policy (bootstrap output permissions_boundary_arn). Set on every role of this module."
  type        = string
}

variable "region" {
  description = "AWS Region (endpoint service names)."
  type        = string
}

variable "vpc_cidr" {
  description = "VPC CIDR. Must be a /16 so that the /24 subnet plan fits."
  type        = string

  validation {
    condition     = can(cidrhost(var.vpc_cidr, 0)) && endswith(var.vpc_cidr, "/16")
    error_message = "vpc_cidr must be a valid /16 CIDR block."
  }
}

variable "kms_key_arn" {
  description = "Environment KMS key ARN (flow-log group encryption)."
  type        = string
}

variable "log_retention_days" {
  description = "Flow-log retention in days."
  type        = number
  default     = 30
}

variable "neptune_port" {
  description = "Neptune port (GraphCredentials default 8182)."
  type        = number
  default     = 8182
}

variable "api_port" {
  description = "Service HTTP port (contract C-3)."
  type        = number
  default     = 8080
}

variable "alb_listener_port" {
  description = "Internal ALB listener port (80 without a certificate, 443 with one)."
  type        = number
  default     = 80

  validation {
    condition     = contains([80, 443], var.alb_listener_port)
    error_message = "alb_listener_port must be 80 or 443."
  }
}

variable "endpoint_az_count" {
  description = "Number of Availability Zones that get interface-endpoint network interfaces: 1 in dev (phase-11 D-02 item 1), 2 in staging. Each extra AZ doubles the hourly endpoint cost."
  type        = number

  validation {
    condition     = contains([1, 2], var.endpoint_az_count)
    error_message = "endpoint_az_count must be 1 or 2."
  }
}

variable "enable_demo_access" {
  description = "Add the SSM interface endpoints (ssm, ssmmessages, ec2messages) that the SSM demo-access host needs. Three more interface endpoints of hourly cost."
  type        = bool
  default     = false
}

variable "interface_endpoint_services" {
  description = "Interface endpoint service suffixes (integration contract section 6, plus elasticmapreduce for private-subnet EMR clusters). Each adds hourly cost per Availability Zone."
  type        = list(string)
  default = [
    "ecr.api",
    "ecr.dkr",
    "logs",
    "sqs",
    "kms",
    "sts",
    "secretsmanager",
    "bedrock-runtime",
    "s3vectors",
    "elasticmapreduce",
  ]
}

variable "s3_aws_read_arns" {
  description = "AWS-owned S3 object ARNs the S3 gateway endpoint policy allows for read: ECR layer storage, Amazon Linux repositories and the EMR regional buckets. Extend only with a reason (an EMR bootstrap that needs another AWS-owned bucket)."
  type        = list(string)
  default = [
    "arn:aws:s3:::prod-us-east-1-starport-layer-bucket/*",
    "arn:aws:s3:::amazonlinux.us-east-1.amazonaws.com/*",
    "arn:aws:s3:::amazonlinux-2-repos-us-east-1/*",
    "arn:aws:s3:::al2023-repos-us-east-1-de612dc2/*",
    "arn:aws:s3:::us-east-1.elasticmapreduce/*",
    "arn:aws:s3:::elasticmapreduce/*",
    # EMR repository bucket: required by every EMR release since 5.22.0 (EMR management guide,
    # "Sample policies for private subnets that access Amazon S3"; Phase 15 audit finding B3).
    "arn:aws:s3:::repo.us-east-1.emr.amazonaws.com/*",
  ]
}

variable "s3_aws_write_arns" {
  description = "AWS-owned S3 object ARNs the S3 gateway endpoint policy allows for PutObject: the EMR system-logs bucket (us-east-1: aws157-logs-prod; other Regions aws157-logs-prod-<region>). Cluster logging needs PUT on it (Phase 15 audit finding B3)."
  type        = list(string)
  default     = ["arn:aws:s3:::aws157-logs-prod/*"]
}

variable "emr8_service_endpoint" {
  description = "EMR8-SPECIFIC. Create the EMR service interface endpoint (aws.api.<region>.emr-service-cell01) that EMR 8.0.0+ / emr-spark-8.0.0+ clusters in private subnets need, with the 443 rules on the EMR security groups and the EMR instance-data buckets in the S3 gateway endpoint policy. Set true exactly when cluster S (the Spark cluster) uses an emr-spark-8.x release label (always, since spark_release_label is validated emr-spark-8.x). The endpoint, the 443 rules and the bucket entries are VPC-level: cluster H (emr-7.x) shares the security groups but has no use for them. Adds interface-endpoint hourly cost per endpoint_az_count AZ."
  type        = bool
  default     = false
}

variable "s3_emr8_read_arns" {
  description = "EMR8-SPECIFIC. EMR instance-data buckets that EMR 8.0.0+ / emr-spark-8.0.0+ require (EMR management guide, same page as s3_aws_read_arns). Added to the S3 gateway endpoint policy only when emr8_service_endpoint is true."
  type        = list(string)
  default = [
    "arn:aws:s3:::aws157-instance-data-0-prod-us-east-1/*",
    "arn:aws:s3:::aws157-instance-data-1-prod-us-east-1/*",
  ]
}
