# Phase 15 infra-a7 (storage report 71): the one-off read-only GraphCountMain task. Mock providers only.
#
#   env     exactly six entries, reader endpoint and its own reader role, NO writer or bulk-load role
#   ecs     the module refuses a writer role in that environment; the task runs GraphCountMain, no command in the definition
#   iam     the role: read-only graph queries, s3:PutObject on the restored-counts prefix only, the environment key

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

  mock_data "aws_caller_identity" {
    defaults = {
      account_id = "123456789012"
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

run "graph_count_task_has_exactly_six_environment_entries_and_no_writer_role" {
  command = plan

  assert {
    condition = (
      toset(keys(output.graph_count_task.environment)) == toset([
        "SCHOLARCHAIN_ENV", "SCHOLARCHAIN_RUN_SCOPE", "SCHOLARCHAIN_AWS_REGION", "SCHOLARCHAIN_AWS_ACCOUNT_ID",
        "SCHOLARCHAIN_NEPTUNE_ENDPOINT", "SCHOLARCHAIN_NEPTUNE_READER_ROLE_ARN",
      ]) &&
      !contains(keys(output.graph_count_task.environment), "SCHOLARCHAIN_NEPTUNE_WRITER_ROLE_ARN") &&
      !contains(keys(output.graph_count_task.environment), "SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN") &&
      output.graph_count_task.environment.SCHOLARCHAIN_ENV == "dev" &&
      output.graph_count_task.environment.SCHOLARCHAIN_RUN_SCOPE == "bounded"
    )
    error_message = "The graph count container gets exactly ENV, RUN_SCOPE, AWS_REGION, AWS_ACCOUNT_ID, NEPTUNE_ENDPOINT and NEPTUNE_READER_ROLE_ARN (its own role): no writer role, no bulk-load role."
  }

  assert {
    condition     = output.graph_count_task.family == "scholarchain-dev-bounded-graph-count" && output.graph_count_task.container == "graph-count" && output.contract_outputs.graph_count_task_definition_family == "scholarchain-dev-bounded-graph-count"
    error_message = "The task definition family is <cluster>-graph-count, container graph-count, and it is a contract output."
  }
}

run "graph_count_module_refuses_a_writer_role_in_its_environment" {
  command = plan

  module {
    source = "../../modules/ecs"
  }

  variables {
    cluster_name                        = "scholarchain-dev-bounded"
    region                              = "us-east-1"
    vpc_id                              = "vpc-0123456789abcdef0"
    app_subnet_ids                      = ["subnet-0123456789abcdef0"]
    api_security_group_id               = "sg-0123456789abcdef0"
    worker_security_group_id            = "sg-0123456789abcdef1"
    embedder_security_group_id          = "sg-0123456789abcdef1"
    repository_url                      = "123456789012.dkr.ecr.us-east-1.amazonaws.com/scholarchain-dev-services"
    image_tag                           = "abcdef1"
    execution_role_arn                  = "arn:aws:iam::123456789012:role/e"
    api_task_role_arn                   = "arn:aws:iam::123456789012:role/a"
    worker_task_role_arn                = "arn:aws:iam::123456789012:role/w"
    embedder_task_role_arn              = "arn:aws:iam::123456789012:role/m"
    log_group_names                     = { api = "a", embedding-worker = "w", embedder = "m", loader = "l" }
    queue_name                          = "q"
    api_environment                     = {}
    worker_environment                  = {}
    embedder_environment                = {}
    embedder_visibility_timeout_seconds = 300
    embedder_max_receive_count          = 5
    loader_task_role_arns               = {}
    loader_environment                  = {}
    graph_count_enabled                 = true
    graph_count_task_role_arn           = "arn:aws:iam::123456789012:role/c"
    graph_count_environment             = { SCHOLARCHAIN_NEPTUNE_WRITER_ROLE_ARN = "arn:aws:iam::123456789012:role/w" }
  }

  expect_failures = [var.graph_count_environment]
}

run "graph_count_task_definition_runs_graph_count_main_under_its_role" {
  command = plan

  module {
    source = "../../modules/ecs"
  }

  variables {
    cluster_name                        = "scholarchain-dev-bounded"
    region                              = "us-east-1"
    vpc_id                              = "vpc-0123456789abcdef0"
    app_subnet_ids                      = ["subnet-0123456789abcdef0"]
    api_security_group_id               = "sg-0123456789abcdef0"
    worker_security_group_id            = "sg-0123456789abcdef1"
    embedder_security_group_id          = "sg-0123456789abcdef1"
    repository_url                      = "123456789012.dkr.ecr.us-east-1.amazonaws.com/scholarchain-dev-services"
    image_tag                           = "abcdef1"
    execution_role_arn                  = "arn:aws:iam::123456789012:role/e"
    api_task_role_arn                   = "arn:aws:iam::123456789012:role/a"
    worker_task_role_arn                = "arn:aws:iam::123456789012:role/w"
    embedder_task_role_arn              = "arn:aws:iam::123456789012:role/m"
    log_group_names                     = { api = "a", embedding-worker = "w", embedder = "m", loader = "l" }
    queue_name                          = "q"
    api_environment                     = {}
    worker_environment                  = {}
    embedder_environment                = {}
    embedder_visibility_timeout_seconds = 300
    embedder_max_receive_count          = 5
    loader_task_role_arns               = {}
    loader_environment                  = {}
    graph_count_enabled                 = true
    graph_count_task_role_arn           = "arn:aws:iam::123456789012:role/c"
    graph_count_environment             = { SCHOLARCHAIN_ENV = "dev" }
  }

  assert {
    condition = (
      aws_ecs_task_definition.graph_count[0].task_role_arn == "arn:aws:iam::123456789012:role/c" &&
      jsondecode(aws_ecs_task_definition.graph_count[0].container_definitions)[0].entryPoint[length(jsondecode(aws_ecs_task_definition.graph_count[0].container_definitions)[0].entryPoint) - 1] == "scholarchain.storage.cli.GraphCountMain" &&
      jsondecode(aws_ecs_task_definition.graph_count[0].container_definitions)[0].readonlyRootFilesystem == true &&
      !contains(keys(jsondecode(aws_ecs_task_definition.graph_count[0].container_definitions)[0]), "command")
    )
    error_message = "The graph count task runs GraphCountMain from the services image under its own role, read-only root file system, no command in the definition (the output location is a per-run override)."
  }

  assert {
    condition     = output.graph_count_task_definition_family == "scholarchain-dev-bounded-graph-count" && output.graph_count_container_name == "graph-count"
    error_message = "Family and container name outputs."
  }
}

run "graph_count_role_is_read_only_graph_and_one_s3_prefix" {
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
    queue_arn                   = "arn:aws:sqs:us-east-1:123456789012:q"
    dlq_arn                     = "arn:aws:sqs:us-east-1:123456789012:q-dlq"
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
    }
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
  }

  assert {
    condition = (
      aws_iam_role.graph_count.name == "scholarchain-dev-bounded-graph-count-task" &&
      aws_iam_role.graph_count.permissions_boundary == "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary" &&
      toset([for s in data.aws_iam_policy_document.graph_count.statement : s.sid]) == toset(["GraphReadOnly", "PutRestoredCountsOnly", "EnvironmentKeyUse"])
    )
    error_message = "The graph count role has exactly three statements: read-only graph queries, PutObject on the restored-counts prefix, the environment key."
  }

  assert {
    condition = (
      anytrue([for s in data.aws_iam_policy_document.graph_count.statement : s.sid == "GraphReadOnly" && s.actions == toset(["neptune-db:ReadDataViaQuery"])]) &&
      anytrue([for s in data.aws_iam_policy_document.graph_count.statement : s.sid == "PutRestoredCountsOnly" && s.actions == toset(["s3:PutObject"]) && s.resources == toset(["arn:aws:s3:::scholarchain-dev-curated/graph/env=dev/scope=bounded/staging/restored-counts/*"])]) &&
      alltrue([for s in data.aws_iam_policy_document.graph_count.statement : !contains(s.resources, "*") && alltrue([for a in s.actions : !startswith(a, "dynamodb:") && !startswith(a, "sqs:") && !startswith(a, "neptune-db:Write") && !strcontains(lower(a), "delete") && a != "s3:GetObject" && a != "s3:ListBucket"])])
    )
    error_message = "Read-only graph, s3:PutObject on the restored-counts prefix only; no wildcard resource, no Delete, no Get or List, no DynamoDB, no queue, no graph write."
  }
}
