# Pins that EVERY IAM role of the dev stack carries the permissions boundary created by
# infra/terraform/bootstrap (phase-11 D-04, 12b review M1), and that the S3 gateway endpoint policy
# allows s3:DeleteObject on the job output prefixes only (M4). Mock providers only.
#
# The stack exposes role_permissions_boundaries: the permissions_boundary attribute of every
# aws_iam_role, by role. A new aws_iam_role must be added to a module's role_permissions_boundaries
# output; this test lists the expected roles by name, so an unlisted or boundary-less role is a
# visible test change (the apply role cannot create a role without the boundary anyway).

variables {
  permissions_boundary_arn      = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
  image_tag                     = "abcdef1"
  snapshot_label                = "2026-09-01"
  deploy_trusted_principal_arns = ["arn:aws:iam::123456789012:role/deployer"]
}

mock_provider "aws" {
  mock_data "aws_availability_zones" {
    defaults = {
      names = ["us-east-1a", "us-east-1b"]
    }
  }

  mock_data "aws_partition" {
    defaults = {
      partition = "aws"
    }
  }

  mock_data "aws_iam_policy_document" {
    defaults = {
      json = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"sts:AssumeRole\",\"Principal\":{\"Service\":\"ec2.amazonaws.com\"}}]}"
    }
  }
}

run "every_dev_role_carries_the_boundary" {
  command = plan

  assert {
    condition = toset(keys(output.role_permissions_boundaries)) == toset([
      "execution", "api", "worker", "embedder", "graph_loader", "run_loader", "vector_loader", "graph_count", "deploy",
      "emr_service", "emr_ec2", "emr_ec2_s", "pipeline_states", "vpc_flow_logs", "neptune_bulk_load", "demo_access",
    ])
    error_message = "The dev stack has exactly these 15 IAM roles (with deploy principals and demo access). Add a new role to its module's role_permissions_boundaries output and to this list."
  }

  assert {
    condition     = alltrue([for k, v in output.role_permissions_boundaries : v == "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"])
    error_message = "Every IAM role of the stack must carry permissions_boundary = the bootstrap boundary ARN."
  }
}

run "s3_endpoint_deletes_job_output_prefixes_only" {
  command = plan

  assert {
    condition = toset(output.s3_endpoint_delete_resources) == toset([
      "arn:aws:s3:::scholarchain-dev-*/curated/env=dev/*",
      "arn:aws:s3:::scholarchain-dev-*/graph/env=dev/scope=bounded/*",
      "arn:aws:s3:::scholarchain-dev-*/logs/env=dev/scope=bounded/*",
    ])
    error_message = "s3:DeleteObject in the endpoint policy is limited to curated/env=<env>/*, graph/env=<env>/scope=<scope>/* and logs/env=<env>/scope=<scope>/*."
  }
}

# Phase-12 D-03 item 4: the runtime query role (contract 7.1) and the vector loader role (7.3) may
# read the tags of the environment's vector indexes (the scope claim lives in the tags), and
# nothing wider.
run "vector_roles_may_read_index_tags_on_index_arns_only" {
  command = plan

  module {
    source = "../../modules/iam"
  }

  variables {
    name_prefix                 = "scholarchain-dev-bounded"
    environment                 = "dev"
    run_scope                   = "bounded"
    region                      = "us-east-1"
    kms_key_arn                 = "arn:aws:kms:us-east-1:123456789012:key/00000000-0000-0000-0000-000000000000"
    curated_bucket_arn          = "arn:aws:s3:::scholarchain-dev-curated"
    artifact_bucket_arn         = "arn:aws:s3:::scholarchain-dev-artifacts"
    queue_arn                   = "arn:aws:sqs:us-east-1:123456789012:scholarchain-dev-embedding"
    dlq_arn                     = "arn:aws:sqs:us-east-1:123456789012:scholarchain-dev-embedding-dlq"
    neptune_cluster_resource_id = "cluster-ABCDEFGHIJKLMNOP"
    api_auth_secret_arn         = "arn:aws:secretsmanager:us-east-1:123456789012:secret:scholarchain/dev/api-auth-AbCdEf"
    ecr_repository_arn          = "arn:aws:ecr:us-east-1:123456789012:repository/scholarchain-dev-services"
    ecs_cluster_name            = "scholarchain-dev-bounded"
    log_group_arns              = { api = "arn:aws:logs:us-east-1:123456789012:log-group:/scholarchain/dev/api" }
    table_arns = {
      run-ledger        = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-run-ledger"
      entity-link-cache = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-entity-link-cache"
      artifact-registry = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-artifact-registry"
      query-session     = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-query-session"
      evidence-bundle   = "arn:aws:dynamodb:us-east-1:123456789012:table/scholarchain-dev-evidence-bundle"
    }
    vector_index_arns = {
      a = "arn:aws:s3vectors:us-east-1:123456789012:bucket/scholarchain-dev-vectors/index/a"
      b = "arn:aws:s3vectors:us-east-1:123456789012:bucket/scholarchain-dev-vectors/index/b"
    }
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
  }

  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.api.statement :
      s.sid == "VectorsQueryAndFetch" && contains(s.actions, "s3vectors:ListTagsForResource") && toset(s.resources) == toset(values(var.vector_index_arns))
    ])
    error_message = "The runtime query role must hold s3vectors:ListTagsForResource on the vector index ARNs only (contract 7.1)."
  }

  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.vector_loader.statement :
      s.sid == "VectorsWrite" && contains(s.actions, "s3vectors:ListTagsForResource") && toset(s.resources) == toset(values(var.vector_index_arns))
    ])
    error_message = "The vector loader role must hold s3vectors:ListTagsForResource on the vector index ARNs only (contract 7.3)."
  }

  # The tag read is on the index ARNs only: no other statement of either role carries it.
  assert {
    condition = alltrue([
      for d in [data.aws_iam_policy_document.api.statement, data.aws_iam_policy_document.vector_loader.statement] : alltrue([
        for s in d : !contains(s.actions, "s3vectors:ListTagsForResource") || (!contains(s.resources, "*") && alltrue([for r in s.resources : strcontains(r, "/index/")]))
      ])
    ])
    error_message = "s3vectors:ListTagsForResource may be granted only on index ARNs."
  }
}

# Phase-12 D-03 item 4: the loader task receives the Neptune bulk-load role ARN under the exact
# core env name; the api and worker tasks do not.
run "loader_environment_has_the_bulk_load_role_arn" {
  command = plan

  assert {
    condition     = contains(keys(output.environment_variables_loader), "SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN") && contains(keys(output.environment_variables_loader), "SCHOLARCHAIN_NEPTUNE_WRITER_ROLE_ARN")
    error_message = "The loader task needs SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN (the cluster-associated bulk-load role) and SCHOLARCHAIN_NEPTUNE_WRITER_ROLE_ARN (the process role)."
  }

  assert {
    condition     = !contains(keys(output.environment_variables_api), "SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN") && !contains(keys(output.environment_variables_worker), "SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN")
    error_message = "Only the loader tasks receive the bulk-load role ARN."
  }
}

run "boundary_of_another_environment_is_refused" {
  command = plan

  variables {
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-staging-stack-boundary"
  }

  expect_failures = [var.permissions_boundary_arn]
}

run "a_missing_boundary_is_refused" {
  command = plan

  variables {
    permissions_boundary_arn = ""
  }

  expect_failures = [var.permissions_boundary_arn]
}

# Phase-12 D-05 item 1 (review M1): the api task, and only the api task, receives the served
# snapshot label under the exact core env name (services.snapshot_label).
run "only_the_api_task_gets_the_snapshot_label" {
  command = plan

  assert {
    condition     = output.environment_variables_api["SCHOLARCHAIN_SERVICES_SNAPSHOT_LABEL"] == "2026-09-01"
    error_message = "The api task needs SCHOLARCHAIN_SERVICES_SNAPSHOT_LABEL set from var.snapshot_label."
  }

  assert {
    condition     = !contains(keys(output.environment_variables_worker), "SCHOLARCHAIN_SERVICES_SNAPSHOT_LABEL") && !contains(keys(output.environment_variables_loader), "SCHOLARCHAIN_SERVICES_SNAPSHOT_LABEL")
    error_message = "Only the api task receives the snapshot label."
  }

  assert {
    condition = alltrue([
      for o in [output.environment_variables_api, output.environment_variables_worker, output.environment_variables_loader] : !contains(keys(o), "SCHOLARCHAIN_SNAPSHOT_LABEL")
    ])
    error_message = "The interim name SCHOLARCHAIN_SNAPSHOT_LABEL must not be set anywhere."
  }
}

run "a_malformed_snapshot_label_is_refused" {
  command = plan

  variables {
    snapshot_label = "2026 09 01"
  }

  expect_failures = [var.snapshot_label]
}

run "an_empty_snapshot_label_is_refused" {
  command = plan

  variables {
    snapshot_label = ""
  }

  expect_failures = [var.snapshot_label]
}
