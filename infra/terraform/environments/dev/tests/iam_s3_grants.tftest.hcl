# Phase-14 B10 and B11 (decisions D-02 items 2 and 8, escalation rule 3). Mock providers only: no
# credentials, no AWS call. The IAM module is tested directly with literal bucket ARNs so that the
# exact resource strings can be compared.
#
#   B10  run_loader and vector_loader read the graph export prefix
#        arn:aws:s3:::scholarchain-dev-curated/graph/env=dev/scope=bounded/*: s3:GetObject on that
#        prefix, s3:ListBucket on the curated bucket under an s3:prefix StringLike of the same
#        prefix, and no PutObject (or any Delete*) there
#   B11  the api (runtime query) role reads EXACTLY one object,
#        arn:aws:s3:::scholarchain-dev-artifacts/scholarchain-target/env=dev/scope.json:
#        no wildcard, no ListBucket, no PutObject on that key

variables {
  permissions_boundary_arn      = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
  image_tag                     = "abcdef1"
  snapshot_label                = "2026-09-01"
  deploy_trusted_principal_arns = ["arn:aws:iam::123456789012:role/deployer"]
}

mock_provider "aws" {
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

run "b10_loaders_read_the_graph_export_prefix_and_never_write_it" {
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
    }
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
  }

  # GetObject on the graph prefix: exactly one statement per role, exactly one action and resource.
  assert {
    condition = alltrue([
      for st in [
        [for s in data.aws_iam_policy_document.run_loader.statement : s if s.sid == "ReadCuratedGraphPrefix"],
        [for s in data.aws_iam_policy_document.vector_loader.statement : s if s.sid == "ReadCuratedGraphPrefix"],
      ] : length(st) == 1 &&
      toset(st[0].actions) == toset(["s3:GetObject"]) &&
      toset(st[0].resources) == toset(["arn:aws:s3:::scholarchain-dev-curated/graph/env=dev/scope=bounded/*"]) &&
      length(st[0].condition) == 0
    ])
    error_message = "run_loader and vector_loader must have s3:GetObject (only) on arn:aws:s3:::scholarchain-dev-curated/graph/env=dev/scope=bounded/* (B10)."
  }

  # ListBucket on the curated bucket only, constrained to the graph prefix.
  assert {
    condition = alltrue([
      for st in [
        [for s in data.aws_iam_policy_document.run_loader.statement : s if s.sid == "ListCuratedGraphPrefix"],
        [for s in data.aws_iam_policy_document.vector_loader.statement : s if s.sid == "ListCuratedGraphPrefix"],
      ] : length(st) == 1 &&
      toset(st[0].actions) == toset(["s3:ListBucket"]) &&
      toset(st[0].resources) == toset(["arn:aws:s3:::scholarchain-dev-curated"]) &&
      length(st[0].condition) == 1 &&
      one(st[0].condition).test == "StringLike" &&
      one(st[0].condition).variable == "s3:prefix" &&
      toset(one(st[0].condition).values) == toset(["graph/env=dev/scope=bounded/*"])
    ])
    error_message = "run_loader and vector_loader must have s3:ListBucket on the curated bucket only, under s3:prefix StringLike graph/env=dev/scope=bounded/* (B10)."
  }

  # No statement of either role puts to a graph prefix; neither role holds Delete* or s3:*.
  assert {
    condition = alltrue([
      for s in concat(data.aws_iam_policy_document.run_loader.statement, data.aws_iam_policy_document.vector_loader.statement) :
      !(contains(s.actions, "s3:PutObject") && anytrue([for r in s.resources : strcontains(r, "/graph/")])) &&
      !anytrue([for a in s.actions : can(regex("^s3:(Delete|\\*)", a))])
    ])
    error_message = "run_loader and vector_loader must hold no PutObject on the graph prefix and no s3:Delete* or s3:* action (B10)."
  }

  # The graph loader keeps its existing read/write grant on the same prefix (unchanged).
  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.graph_loader.statement :
      s.sid == "ReadWriteGraphPrefix" && toset(s.actions) == toset(["s3:GetObject", "s3:PutObject"]) &&
      toset(s.resources) == toset(["arn:aws:s3:::scholarchain-dev-curated/graph/env=dev/scope=bounded/*"])
    ])
    error_message = "The graph loader's ReadWriteGraphPrefix statement must be unchanged."
  }
}

run "b11_api_reads_exactly_one_scope_marker_object" {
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
    }
    permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
  }

  assert {
    condition = (
      length([for s in data.aws_iam_policy_document.api.statement : s if s.sid == "ReadTargetScopeMarker"]) == 1 &&
      anytrue([
        for s in data.aws_iam_policy_document.api.statement :
        s.sid == "ReadTargetScopeMarker" &&
        toset(s.actions) == toset(["s3:GetObject"]) &&
        toset(s.resources) == toset(["arn:aws:s3:::scholarchain-dev-artifacts/scholarchain-target/env=dev/scope.json"]) &&
        length(s.condition) == 0
      ])
    )
    error_message = "The api role must read exactly arn:aws:s3:::scholarchain-dev-artifacts/scholarchain-target/env=dev/scope.json with s3:GetObject only (B11)."
  }

  # No other api statement names the marker prefix as a resource or a list condition, so there is no
  # wildcard, ListBucket or PutObject on that key.
  assert {
    condition = alltrue([
      for s in data.aws_iam_policy_document.api.statement :
      s.sid == "ReadTargetScopeMarker" || (
        !anytrue([for r in s.resources : strcontains(r, "scholarchain-target")]) &&
        !anytrue([for c in s.condition : anytrue([for v in c.values : strcontains(v, "scholarchain-target")])])
      )
    ])
    error_message = "No other api statement may reach scholarchain-target/ (B11 is exactly one object)."
  }

  # No statement of the api role contains a wildcard resource ending at the artifact bucket root or
  # at scholarchain-target, and the only PutObject is on the evidence-bundle prefix; no Delete*.
  assert {
    condition = alltrue([
      for s in data.aws_iam_policy_document.api.statement :
      (!contains(s.actions, "s3:PutObject") || (s.sid == "ReadWriteEvidenceBundles" && toset(s.resources) == toset(["arn:aws:s3:::scholarchain-dev-artifacts/reports/env=dev/evidence-bundles/*"]))) &&
      !anytrue([for a in s.actions : can(regex("^s3:(Delete|\\*)", a))])
    ])
    error_message = "The api role may PutObject only under reports/env=dev/evidence-bundles/ and holds no s3:Delete* (B11)."
  }
}
