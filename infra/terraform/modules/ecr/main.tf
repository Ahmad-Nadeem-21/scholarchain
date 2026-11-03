# ECR repository for the single services image (contract section 4.5): immutable tags (Git SHA),
# scan on push, KMS encryption, a lifecycle policy that keeps the most recent images.

terraform {
  required_version = ">= 1.10.0, < 2.0.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "6.71.0"
    }
  }
}

# prevent_destroy must be a literal: protected (staging) and unprotected (dev) variants chosen by
# var.protect_stateful (README, "Protected and unprotected variants").
resource "aws_ecr_repository" "protected" {
  count = var.protect_stateful ? 1 : 0

  name                 = "${var.name_prefix}-services"
  image_tag_mutability = "IMMUTABLE"
  force_delete         = false

  image_scanning_configuration {
    scan_on_push = true
  }

  encryption_configuration {
    encryption_type = "KMS"
    kms_key         = var.kms_key_arn
  }

  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_ecr_repository" "unprotected" {
  count = var.protect_stateful ? 0 : 1

  name                 = "${var.name_prefix}-services"
  image_tag_mutability = "IMMUTABLE"

  # dev only: images are rebuildable from their Git SHA (not evidence), and the confirmed full
  # cleanup must be able to remove a repository that still holds images.
  force_delete = true

  image_scanning_configuration {
    scan_on_push = true
  }

  encryption_configuration {
    encryption_type = "KMS"
    kms_key         = var.kms_key_arn
  }
}

locals {
  repository = one(concat(aws_ecr_repository.protected[*], aws_ecr_repository.unprotected[*]))
}

resource "aws_ecr_lifecycle_policy" "services" {
  repository = local.repository.name

  policy = jsonencode({
    rules = [
      {
        rulePriority = 1
        description  = "Keep the most recent ${var.keep_image_count} images"
        selection = {
          tagStatus   = "any"
          countType   = "imageCountMoreThan"
          countNumber = var.keep_image_count
        }
        action = {
          type = "expire"
        }
      }
    ]
  })
}
