# API authentication secret CONTAINER (phase-11 D-02 item 2, D-03 item 2; contract section 8).
#
# This module creates the Secrets Manager secret and nothing else. It creates NO secret version:
# the value (the bearer API keys) is set by the human, outside Terraform source, variables, state
# outputs and plans, with the AWS console or CLI (aws secretsmanager put-secret-value). The state
# therefore never holds the value. Only the ARN is exported; the api task role is granted
# secretsmanager:GetSecretValue on that ARN by the iam module.
#
# Encrypted with the environment KMS key. Rotation is not configured: the keys are rotated by the
# human by writing a new value (checkov CKV2_AWS_57 is skipped with that reason).

terraform {
  required_version = ">= 1.10.0, < 2.0.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "6.71.0"
    }
  }
}

resource "aws_secretsmanager_secret" "this" {
  #checkov:skip=CKV2_AWS_57: bearer API keys are rotated manually by the human; automatic rotation needs a rotation Lambda the course environment does not have
  name        = "${var.project}/${var.environment}/api-auth"
  description = "ScholarChain ${var.environment} API bearer-key set. Container only; the value is set by the human outside Terraform."
  kms_key_id  = var.kms_key_arn

  # 0 deletes immediately (dev: the cleanup destroys everything and the name must be reusable);
  # staging keeps the recovery window.
  recovery_window_in_days = var.recovery_window_days
}
