variable "name_prefix" {
  description = "scholarchain-<env>-<scope>."
  type        = string
}

variable "permissions_boundary_arn" {
  description = "ARN of the environment's stack permissions-boundary policy (bootstrap output permissions_boundary_arn). Set on every role of this module."
  type        = string
}

variable "subnet_id" {
  description = "Private application subnet of the interface-endpoint Availability Zone (the first application subnet)."
  type        = string
}

variable "security_group_id" {
  description = "Client security group (egress to the ALB, the api task port and the interface endpoints only; no ingress)."
  type        = string
}

variable "kms_key_arn" {
  description = "Environment KMS key ARN for the encrypted root volume."
  type        = string
}

variable "instance_type" {
  description = "Instance type. A nano instance is enough for port forwarding."
  type        = string
  default     = "t3.nano"
}

variable "ami_ssm_parameter" {
  description = "Public SSM parameter that resolves to the latest Amazon Linux 2023 AMI (read at plan time; the AMI is not replaced afterwards)."
  type        = string
  default     = "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-x86_64"
}
