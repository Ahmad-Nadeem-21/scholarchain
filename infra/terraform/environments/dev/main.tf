# ScholarChain `dev` environment root (integration-contract-v4). Default environment.
# Run scope: bounded only (contract C-2); `full` is named in the contract but not provisioned.

locals {
  # Required tags on every taggable resource, applied through the provider default_tags block.
  required_tags = {
    Project     = "scholarchain"
    Environment = "dev"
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

# The project budget lives in bootstrap/ (phase-12 D-02 item 4), not in this root.

module "stack" {
  source = "../../modules/stack"

  environment                   = "dev"
  permissions_boundary_arn      = var.permissions_boundary_arn
  run_scope                     = var.run_scope
  region                        = var.region
  vpc_cidr                      = "10.20.0.0/16"
  required_tags                 = local.required_tags
  deletion_protection           = false # dev is ephemeral: session teardown must be able to remove Neptune and tables
  protect_stateful              = false # phase-11 D-02 item 4: dev has NO prevent_destroy (the cleanup destroys everything after confirmation)
  endpoint_az_count             = 1     # phase-11 D-02 item 1: dev interface endpoints in ONE Availability Zone
  enable_demo_access            = true  # phase-11 D-03 item 1: SSM port-forwarding host plus its three SSM endpoints
  enable_smoke_token_secret     = true  # phase-13 D-03 item 3: smoke token secret container, dev only, no value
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
  emr_release_label             = var.emr_release_label       # EMR8-SPECIFIC switch
  emr_core_instance_count       = var.emr_core_instance_count # Phase 15: 2 core nodes
  emr_max_total_instances       = var.emr_max_total_instances
  emr_max_vcpus                 = var.emr_max_vcpus

  allow_adjudication_bedrock        = var.allow_adjudication_bedrock
  adjudication_inference_profile_id = var.adjudication_inference_profile_id
  adjudication_foundation_model_id  = var.adjudication_foundation_model_id
  adjudication_destination_regions  = var.adjudication_destination_regions
}
