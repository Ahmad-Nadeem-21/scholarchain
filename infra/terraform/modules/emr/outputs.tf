output "service_role_arn" {
  description = "EMR service role ARN."
  value       = aws_iam_role.service.arn
}

output "service_role_name" {
  description = "EMR service role name (RunJobFlow ServiceRole)."
  value       = aws_iam_role.service.name
}

output "ec2_role_arn" {
  description = "Cluster H EMR EC2 instance profile role ARN."
  value       = aws_iam_role.ec2.arn
}

output "instance_profile_name" {
  description = "Cluster H EMR instance profile name (RunJobFlow JobFlowRole)."
  value       = aws_iam_instance_profile.ec2.name
}

output "security_configuration_name" {
  description = "Cluster H EMR security configuration name (with the EMRFS SSE-KMS block)."
  value       = aws_emr_security_configuration.this.name
}

output "spark_ec2_role_arn" {
  description = "Cluster S EMR EC2 instance profile role ARN (EMR8-SPECIFIC: adds the multipart grants)."
  value       = aws_iam_role.ec2_spark.arn
}

output "spark_instance_profile_name" {
  description = "Cluster S EMR instance profile name (RunJobFlow JobFlowRole)."
  value       = aws_iam_instance_profile.ec2_spark.name
}

output "spark_security_configuration_name" {
  description = "Cluster S EMR security configuration name (EMR8-SPECIFIC: no EMRFS block)."
  value       = aws_emr_security_configuration.spark.name
}

output "bootstrap_script_uri" {
  description = "s3:// URI of the bootstrap script."
  value       = "s3://${aws_s3_object.bootstrap.bucket}/${aws_s3_object.bootstrap.key}"
}

output "er_step_script_uri" {
  description = "s3:// URI of the entity-resolution wrapper script (files/er-step.sh); equals <code_prefix_uri>step/er-step.sh."
  value       = "s3://${aws_s3_object.er_step.bucket}/${aws_s3_object.er_step.key}"
}

output "log_uri" {
  description = "EMR LogUri (artifact bucket logs/ prefix)."
  value       = "s3://${var.artifact_bucket_name}/${local.log_prefix}/"
}

output "code_prefix_uri" {
  description = "s3:// prefix for Hadoop and Spark job jars (uploaded by the approved package/deploy scripts)."
  value       = "s3://${var.artifact_bucket_name}/${local.code_prefix}/"
}

output "hadoop_release_label" {
  description = "Pinned release label of cluster H (emr-7.x)."
  value       = var.hadoop_release_label
}

output "spark_release_label" {
  description = "Pinned release label of cluster S (emr-spark-8.x)."
  value       = var.spark_release_label
}

output "hadoop_java_home" {
  description = "Optional JAVA_HOME of cluster H (empty = EMR default)."
  value       = var.hadoop_java_home
}

output "instance_type" {
  description = "Primary and core instance type."
  value       = var.instance_type
}

output "hadoop_core_instance_count" {
  description = "Initial core node count of cluster H."
  value       = var.hadoop_core_instance_count
}

output "spark_core_instance_count" {
  description = "Initial core node count of cluster S."
  value       = var.spark_core_instance_count
}

output "max_total_instances" {
  description = "Total instance ceiling (primary included)."
  value       = var.max_total_instances
}

output "max_total_vcpus" {
  description = "vCPUs of the cluster at its largest (max_total_instances x the vCPUs of instance_type). Evaluated after the capacity ceiling holds."
  value       = local.max_total_vcpus
  depends_on  = [terraform_data.capacity_ceiling]
}

output "max_vcpus" {
  description = "vCPU ceiling the cluster is validated against."
  value       = var.max_vcpus
}

output "idle_timeout_seconds" {
  description = "Auto-termination idle timeout."
  value       = var.idle_timeout_seconds
}

output "adjudication_config" {
  description = "The adjudication Bedrock grant settings in effect (gate, inference profile, foundation model, destination Regions). No secret."
  value = {
    enabled              = var.allow_adjudication_bedrock
    inference_profile_id = var.adjudication_inference_profile_id
    foundation_model_id  = var.adjudication_foundation_model_id
    destination_regions  = var.adjudication_destination_regions
  }
}

output "role_permissions_boundaries" {
  description = "permissions_boundary attribute of every IAM role of this module."
  value = {
    emr_service = aws_iam_role.service.permissions_boundary
    emr_ec2     = aws_iam_role.ec2.permissions_boundary
    emr_ec2_s   = aws_iam_role.ec2_spark.permissions_boundary
  }
}
