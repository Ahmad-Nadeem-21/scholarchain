# ScholarChain `staging` environment root (integration-contract-v4).
# Run scope: bounded only (contract C-2 leaves the staging scope to the human; bounded is the
# conservative default). staging is a persistent environment: deletion protection is on.

locals {
  # Required tags on every taggable resource, applied through the provider default_tags block.
  required_tags = {
    Project     = "scholarchain"
    Environment = "staging"
    RunScope    = var.run_scope
    Owner       = var.owner
    ManagedBy   = "terraform"
    Contract    = "integration-contract-v4"
  }
}

provider "aws" {
  region = var.region

  # Optional guard against applying to the wrong account. The ID is a variable, never a literal.
  allowed_account_ids = var.allowed_account_id == null ? null : [var.allowed_account_id]

  default_tags {
    tags = local.required_tags
  }
}

# The project budget lives in the dev bootstrap/ state (phase-12 D-02 item 4), not in this root.

module "stack" {
  source = "../../modules/stack"

  environment                   = "staging"
  permissions_boundary_arn      = var.permissions_boundary_arn
  run_scope                     = var.run_scope
  region                        = var.region
  vpc_cidr                      = "10.30.0.0/16"
  required_tags                 = local.required_tags
  deletion_protection           = true
  protect_stateful              = true  # staging keeps lifecycle prevent_destroy on every stateful resource
  endpoint_az_count             = 2     # staging may keep interface endpoints in two Availability Zones
  enable_demo_access            = false # staging is reached by in-VPC clients; set true only for a demo
  alb_certificate_arn           = var.alb_certificate_arn
  image_tag                     = var.image_tag
  snapshot_label                = var.snapshot_label
  deploy_trusted_principal_arns = var.deploy_trusted_principal_arns
  extra_environment             = var.extra_environment
  neptune_max_ncu               = var.neptune_max_ncu
  api_min_tasks                 = var.api_min_tasks
  api_max_tasks                 = var.api_max_tasks
  worker_min_tasks              = var.worker_min_tasks
  worker_max_tasks              = var.worker_max_tasks
  api_command                   = var.api_command
  worker_command                = var.worker_command
  loader_commands               = var.loader_commands
  alarm_actions                 = var.alarm_actions
  alarm_emails                  = var.alarm_emails
  emr_max_total_instances       = var.emr_max_total_instances
  emr_max_vcpus                 = var.emr_max_vcpus

  allow_adjudication_bedrock        = var.allow_adjudication_bedrock
  adjudication_inference_profile_id = var.adjudication_inference_profile_id
  adjudication_foundation_model_id  = var.adjudication_foundation_model_id
  adjudication_destination_regions  = var.adjudication_destination_regions
}
