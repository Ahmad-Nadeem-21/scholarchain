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
  ]
}
