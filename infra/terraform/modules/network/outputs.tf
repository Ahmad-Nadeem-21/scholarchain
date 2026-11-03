output "vpc_id" {
  description = "VPC ID."
  value       = aws_vpc.this.id
}

output "vpc_cidr" {
  description = "VPC CIDR."
  value       = aws_vpc.this.cidr_block
}

output "app_subnet_ids" {
  description = "Private application subnet IDs (two Availability Zones)."
  value       = aws_subnet.app[*].id
}

output "data_subnet_ids" {
  description = "Private data subnet IDs (two Availability Zones)."
  value       = aws_subnet.data[*].id
}

output "sg_api_id" {
  description = "Security group of the api service tasks."
  value       = aws_security_group.api.id
}

output "sg_worker_id" {
  description = "Security group of the embedding-worker tasks."
  value       = aws_security_group.worker.id
}

output "sg_loader_id" {
  description = "Security group of the loader tasks."
  value       = aws_security_group.loader.id
}

output "sg_neptune_id" {
  description = "Security group of the Neptune cluster."
  value       = aws_security_group.neptune.id
}

output "sg_alb_id" {
  description = "Security group of the internal load balancer."
  value       = aws_security_group.alb.id
}

output "sg_client_id" {
  description = "Security group of in-VPC API clients (demo-access host, load-generator tasks)."
  value       = aws_security_group.client.id
}

output "sg_emr_master_id" {
  description = "EMR primary node security group."
  value       = aws_security_group.emr_master.id
}

output "sg_emr_core_id" {
  description = "EMR core and task node security group."
  value       = aws_security_group.emr_core.id
}

output "sg_emr_service_id" {
  description = "EMR service access security group."
  value       = aws_security_group.emr_service.id
}

output "interface_endpoint_services" {
  description = "Interface endpoint services created."
  value       = sort(keys(aws_vpc_endpoint.interface))
}

output "s3_endpoint_delete_resources" {
  description = "Object ARNs on which the S3 gateway endpoint policy allows s3:DeleteObject (job output prefixes only)."
  value       = local.job_output_object_arns
}

output "interface_endpoint_count" {
  description = "Number of interface endpoints created (each is billed per AZ)."
  value       = length(aws_vpc_endpoint.interface)
}

output "endpoint_az_count" {
  description = "Availability Zones that hold interface-endpoint network interfaces (derived from the subnet list the endpoints use)."
  value       = length(slice(aws_subnet.app[*].id, 0, var.endpoint_az_count))
}

output "role_permissions_boundaries" {
  description = "permissions_boundary attribute of every IAM role of this module."
  value       = { vpc_flow_logs = aws_iam_role.flow.permissions_boundary }
}
