# Smoke-test token secret CONTAINER (phase-13 D-03 item 3). dev only.
#
# This module creates the Secrets Manager secret and nothing else. It creates NO secret version:
# the value (the bearer token scripts/smoke-test.sh sends to the api) is written by the human with
# the human's own IAM Identity Center profile, outside Terraform source, variables, state outputs
# and plans, so the state never holds it. Only the ARN is exported.
#
# No role of the stack or of bootstrap may read it: the api task role reads the api auth secret
# only, the apply role has an explicit Deny on secret values, and the permissions boundary allows
# GetSecretValue on the api auth secret only. The human reads and writes it with the SSO profile.
#
# It is data tier: a session teardown (which targets the seven hourly modules) never touches it,
# and a full dev cleanup deletes it (the cleanup role holds secretsmanager:DeleteSecret on
# scholarchain/<env>/*). Encrypted with the environment KMS key. Rotation is not configured: the
# token is replaced by the human writing a new value (checkov CKV2_AWS_57 is skipped with that
# reason).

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
  #checkov:skip=CKV2_AWS_57: the smoke token is replaced manually by the human; automatic rotation needs a rotation Lambda the course environment does not have
  name        = "${var.project}/${var.environment}/smoke-token"
  description = "ScholarChain ${var.environment} smoke-test bearer token. Container only; the value is written by the human outside Terraform."
  kms_key_id  = var.kms_key_arn

  # 0 deletes immediately: dev is ephemeral and the name must be reusable after a full cleanup.
  recovery_window_in_days = 0
}
