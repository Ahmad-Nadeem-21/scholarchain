# Identity: ECS task roles, loader roles and the application deployment role, exactly the actions
# of integration contract section 7 (with the Phase 10 D-02 additions: the Titan embedding model
# and the Nova 2 Lite synthesis profile). Runtime and deployment permissions are separate roles.
# Runtime graph access is read-only: the api role holds neptune-db:ReadDataViaQuery and nothing
# else on the graph. No role here holds any Delete* action, a wildcard resource on a store, or
# iam:* beyond the bounded PassRole of the deploy role.
#
# The EMR service role and instance profile (7.4) are in modules/emr, the Step Functions role is in
# modules/pipeline, the demo-access host role is in modules/demo_access, and the identity that
# runs terraform apply (7.5) is in infra/terraform/bootstrap (outside this stack, so that a
# cleanup of this stack cannot delete the identity that performs it).

terraform {
  required_version = ">= 1.10.0, < 2.0.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "6.71.0"
    }
  }
}

data "aws_caller_identity" "current" {}
data "aws_partition" "current" {}

locals {
  account_id = data.aws_caller_identity.current.account_id
  partition  = data.aws_partition.current.partition
  env        = var.environment
  scope      = var.run_scope

  # Bedrock: geographic inference profile statement shape from
  # https://docs.aws.amazon.com/bedrock/latest/userguide/geographic-cross-region-inference.html
  synthesis_profile_arn = "arn:${local.partition}:bedrock:${var.region}:${local.account_id}:inference-profile/${var.synthesis_inference_profile_id}"
  synthesis_model_arns = [
    for r in var.synthesis_destination_regions :
    "arn:${local.partition}:bedrock:${r}::foundation-model/${var.synthesis_foundation_model_id}"
  ]
  embedding_model_arn = "arn:${local.partition}:bedrock:${var.region}::foundation-model/${var.embedding_model_id}"

  # S3 prefixes (KeyLayout.scala).
  curated_summaries = "${var.curated_bucket_arn}/semantic-context/env=${local.env}/summaries"
  artifact_bundles  = "${var.artifact_bucket_arn}/reports/env=${local.env}/evidence-bundles"
  curated_graph     = "${var.curated_bucket_arn}/graph/env=${local.env}/scope=${local.scope}"
  curated_marker    = "${var.curated_bucket_arn}/scholarchain-target/env=${local.env}"
  artifact_marker   = "${var.artifact_bucket_arn}/scholarchain-target/env=${local.env}"
  # KeyLayout.scala: the one marker object the runtime api may read (phase-14 B11).
  artifact_scope_marker = "${var.artifact_bucket_arn}/scholarchain-target/env=${local.env}/scope.json"
  artifact_runs         = "${var.artifact_bucket_arn}/runs/env=${local.env}/scope=${local.scope}"
  artifact_reports      = "${var.artifact_bucket_arn}/reports/env=${local.env}/scope=${local.scope}"
  neptune_data_arn      = "arn:${local.partition}:neptune-db:${var.region}:${local.account_id}:${var.neptune_cluster_resource_id}/*"
  index_arns            = values(var.vector_index_arns)
  read_table_names      = ["run-ledger", "entity-link-cache", "artifact-registry"]
  session_table_names   = ["query-session", "evidence-bundle"]
  writer_table_names    = ["run-ledger", "entity-link-cache", "artifact-registry"]
}

# ---------------------------------------------------------------------------------------------
# Shared building blocks.
# ---------------------------------------------------------------------------------------------

data "aws_iam_policy_document" "ecs_tasks_assume" {
  statement {
    sid     = "EcsTasksAssume"
    effect  = "Allow"
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["ecs-tasks.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [local.account_id]
    }
  }
}

# ---------------------------------------------------------------------------------------------
# ECS task execution role (image pull and log delivery only; no data-plane access).
# ---------------------------------------------------------------------------------------------

data "aws_iam_policy_document" "execution" {
  statement {
    sid       = "EcrAuthToken"
    effect    = "Allow"
    actions   = ["ecr:GetAuthorizationToken"]
    resources = ["*"]
  }

  statement {
    sid    = "PullServicesImage"
    effect = "Allow"
    actions = [
      "ecr:BatchCheckLayerAvailability",
      "ecr:GetDownloadUrlForLayer",
      "ecr:BatchGetImage",
    ]
    resources = [var.ecr_repository_arn]
  }

  statement {
    sid       = "DeliverContainerLogs"
    effect    = "Allow"
    actions   = ["logs:CreateLogStream", "logs:PutLogEvents"]
    resources = [for arn in values(var.log_group_arns) : "${arn}:*"]
  }
}

resource "aws_iam_role" "execution" {
  name                 = "${var.name_prefix}-ecs-execution"
  description          = "ECS task execution: image pull and log delivery"
  assume_role_policy   = data.aws_iam_policy_document.ecs_tasks_assume.json
  permissions_boundary = var.permissions_boundary_arn
}

resource "aws_iam_role_policy" "execution" {
  name   = "pull-image-and-write-logs"
  role   = aws_iam_role.execution.id
  policy = data.aws_iam_policy_document.execution.json
}

# ---------------------------------------------------------------------------------------------
# 7.1 Runtime query role (api task role).
# ---------------------------------------------------------------------------------------------

data "aws_iam_policy_document" "api" {
  statement {
    sid    = "VectorsQueryAndFetch"
    effect = "Allow"
    # ListTagsForResource: the scope claim of an index lives in its tags (integration contract 7.1,
    # phase-12 D-03 item 4). Read only, on the environment's five index ARNs.
    actions   = ["s3vectors:GetIndex", "s3vectors:QueryVectors", "s3vectors:GetVectors", "s3vectors:ListTagsForResource"]
    resources = local.index_arns
  }

  statement {
    sid       = "GraphReadOnly"
    effect    = "Allow"
    actions   = ["neptune-db:ReadDataViaQuery"]
    resources = [local.neptune_data_arn]
  }

  statement {
    sid       = "ReadLedgerCacheRegistry"
    effect    = "Allow"
    actions   = ["dynamodb:GetItem", "dynamodb:Query"]
    resources = [for n in local.read_table_names : var.table_arns[n]]
  }

  statement {
    sid    = "SessionAndEvidenceTables"
    effect = "Allow"
    actions = [
      "dynamodb:GetItem",
      "dynamodb:Query",
      "dynamodb:PutItem",
      "dynamodb:UpdateItem",
    ]
    resources = [for n in local.session_table_names : var.table_arns[n]]
  }

  statement {
    sid       = "ReadSummaryTexts"
    effect    = "Allow"
    actions   = ["s3:GetObject"]
    resources = ["${local.curated_summaries}/*"]
  }

  statement {
    sid       = "ListSummaryPrefix"
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = [var.curated_bucket_arn]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["semantic-context/env=${local.env}/summaries/*"]
    }
  }

  statement {
    sid       = "ReadWriteEvidenceBundles"
    effect    = "Allow"
    actions   = ["s3:GetObject", "s3:PutObject"]
    resources = ["${local.artifact_bundles}/*"]
  }

  # Phase-14 B11 (D-02 item 8, escalation rule 3): EvidenceBundle.record verifies the target-scope
  # marker first (TargetScope.verifyOrClaim, RuntimeZone.Reports). EXACTLY one object, read only: no
  # wildcard, no ListBucket (a missing marker is AccessDenied, which fails closed), no PutObject.
  statement {
    sid       = "ReadTargetScopeMarker"
    effect    = "Allow"
    actions   = ["s3:GetObject"]
    resources = [local.artifact_scope_marker]
  }

  statement {
    sid       = "ListEvidenceBundlePrefix"
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = [var.artifact_bucket_arn]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["reports/env=${local.env}/evidence-bundles/*"]
    }
  }

  # Synthesis: the Nova 2 Lite geographic inference profile (statement 1) and its foundation models in
  # every destination Region, reachable only through that profile (statement 2).
  statement {
    sid       = "InvokeSynthesisProfile"
    effect    = "Allow"
    actions   = ["bedrock:InvokeModel"]
    resources = [local.synthesis_profile_arn]
  }

  statement {
    sid       = "InvokeSynthesisFoundationModelViaProfile"
    effect    = "Allow"
    actions   = ["bedrock:InvokeModel"]
    resources = local.synthesis_model_arns
    condition {
      test     = "StringEquals"
      variable = "bedrock:InferenceProfileArn"
      values   = [local.synthesis_profile_arn]
    }
  }

  # Query-vector embedding: in-Region Titan Text Embeddings V2 (no inference profile).
  statement {
    sid       = "InvokeEmbeddingModel"
    effect    = "Allow"
    actions   = ["bedrock:InvokeModel"]
    resources = [local.embedding_model_arn]
  }

  statement {
    sid       = "EnvironmentKeyUse"
    effect    = "Allow"
    actions   = ["kms:Decrypt", "kms:GenerateDataKey", "kms:DescribeKey"]
    resources = [var.kms_key_arn]
  }

  statement {
    sid       = "ReadApiAuthSecret"
    effect    = "Allow"
    actions   = ["secretsmanager:GetSecretValue"]
    resources = [var.api_auth_secret_arn]
  }
}

resource "aws_iam_role" "api" {
  name                 = "${var.name_prefix}-api-task"
  description          = "Runtime query role: read-only graph, vector query, session and evidence writes (contract 7.1)"
  assume_role_policy   = data.aws_iam_policy_document.ecs_tasks_assume.json
  permissions_boundary = var.permissions_boundary_arn
}

resource "aws_iam_role_policy" "api" {
  name   = "runtime-query"
  role   = aws_iam_role.api.id
  policy = data.aws_iam_policy_document.api.json
}

# ---------------------------------------------------------------------------------------------
# 7.2 Embedding worker role.
# ---------------------------------------------------------------------------------------------

data "aws_iam_policy_document" "worker" {
  statement {
    sid    = "ConsumeEmbeddingQueue"
    effect = "Allow"
    actions = [
      "sqs:ReceiveMessage",
      "sqs:DeleteMessage",
      "sqs:ChangeMessageVisibility",
      "sqs:GetQueueAttributes",
    ]
    resources = [var.queue_arn]
  }

  statement {
    sid       = "ReadSummaryTexts"
    effect    = "Allow"
    actions   = ["s3:GetObject"]
    resources = ["${local.curated_summaries}/*"]
  }

  statement {
    sid       = "ListSummaryPrefix"
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = [var.curated_bucket_arn]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["semantic-context/env=${local.env}/summaries/*"]
    }
  }

  statement {
    sid       = "InvokeEmbeddingModel"
    effect    = "Allow"
    actions   = ["bedrock:InvokeModel"]
    resources = [local.embedding_model_arn]
  }

  # The dead-letter queue: attribute read only (phase-13 D-03 item 2). No receive, send or delete.
  statement {
    sid       = "ReadDeadLetterQueueAttributes"
    effect    = "Allow"
    actions   = ["sqs:GetQueueAttributes"]
    resources = [var.dlq_arn]
  }

  statement {
    sid       = "DecryptEnvironmentKey"
    effect    = "Allow"
    actions   = ["kms:Decrypt"]
    resources = [var.kms_key_arn]
  }
}

resource "aws_iam_role" "worker" {
  name                 = "${var.name_prefix}-embedding-worker-task"
  description          = "Embedding worker: consume the queue, read summary texts, embed (contract 7.2)"
  assume_role_policy   = data.aws_iam_policy_document.ecs_tasks_assume.json
  permissions_boundary = var.permissions_boundary_arn
}

resource "aws_iam_role_policy" "worker" {
  name   = "embedding-worker"
  role   = aws_iam_role.worker.id
  policy = data.aws_iam_policy_document.worker.json
}

# ---------------------------------------------------------------------------------------------
# 7.2b Embedder role (ECS task role of the `embedder` service; Phase 15 D-01 item 9, D-03 change
# set 2). The third independently deployable runtime service: it drains the embedding work queue
# (scales from 0 on backlog), embeds with Titan and writes vectors. Tightened to the interfaces in
# storage report 37: queue consume, summary text read, Titan, key, and four S3 Vectors actions. No
# Delete* action (except consuming its own queue messages), no S3 write, no ListBucket, no wildcard
# resource on a store, no queue Send, no DLQ access, no graph, no DynamoDB.
# ---------------------------------------------------------------------------------------------

data "aws_iam_policy_document" "embedder" {
  statement {
    sid    = "ConsumeEmbeddingQueue"
    effect = "Allow"
    actions = [
      "sqs:ReceiveMessage",
      "sqs:DeleteMessage",
      "sqs:ChangeMessageVisibility",
      "sqs:GetQueueAttributes",
    ]
    resources = [var.queue_arn]
  }

  # Exactly what EmbedderMain uses (storage report 37): put vectors, and read back the stored vector
  # and the index metadata/tags for its per-message decision. No ListVectors, no QueryVectors.
  statement {
    sid    = "VectorsPutAndRead"
    effect = "Allow"
    actions = [
      "s3vectors:GetIndex",
      "s3vectors:PutVectors",
      "s3vectors:GetVectors",
      "s3vectors:ListTagsForResource",
    ]
    resources = local.index_arns
  }

  # Reads the summary text by exact key (no listing): AccessDenied on a missing key fails closed.
  # The embedder writes nothing to S3 and touches no DynamoDB table.
  statement {
    sid       = "ReadSummaryTexts"
    effect    = "Allow"
    actions   = ["s3:GetObject"]
    resources = ["${local.curated_summaries}/*"]
  }

  # Titan embeddings: InvokeModel ONLY, on the configured embedding model (var.embedding_model_id).
  statement {
    sid       = "InvokeEmbeddingModel"
    effect    = "Allow"
    actions   = ["bedrock:InvokeModel"]
    resources = [local.embedding_model_arn]
  }

  statement {
    sid       = "EnvironmentKeyUse"
    effect    = "Allow"
    actions   = ["kms:Decrypt", "kms:GenerateDataKey"]
    resources = [var.kms_key_arn]
  }
}

resource "aws_iam_role" "embedder" {
  name                 = "${var.name_prefix}-embedder-task"
  description          = "Embedder service: consume the queue, read summary texts, embed with Titan, put vectors (no S3 write; Phase 15 D-03)"
  assume_role_policy   = data.aws_iam_policy_document.ecs_tasks_assume.json
  permissions_boundary = var.permissions_boundary_arn
}

resource "aws_iam_role_policy" "embedder" {
  name   = "embedder"
  role   = aws_iam_role.embedder.id
  policy = data.aws_iam_policy_document.embedder.json
}

# ---------------------------------------------------------------------------------------------
# 7.3 Loader roles (ECS one-off tasks, C-7). Three roles, none with a Delete* action.
# ---------------------------------------------------------------------------------------------

data "aws_iam_policy_document" "ledger_writer" {
  statement {
    sid    = "WriteLedgerCacheRegistry"
    effect = "Allow"
    actions = [
      "dynamodb:GetItem",
      "dynamodb:Query",
      "dynamodb:PutItem",
      "dynamodb:UpdateItem",
    ]
    resources = [for n in local.writer_table_names : var.table_arns[n]]
  }
}

# Graph loader.
data "aws_iam_policy_document" "graph_loader" {
  statement {
    sid    = "GraphLoad"
    effect = "Allow"
    actions = [
      "neptune-db:ReadDataViaQuery",
      "neptune-db:WriteDataViaQuery",
      "neptune-db:StartLoaderJob",
      "neptune-db:GetLoaderJobStatus",
      "neptune-db:ListLoaderJobs",
      "neptune-db:CancelLoaderJob",
    ]
    resources = [local.neptune_data_arn]
  }

  statement {
    sid       = "ReadWriteGraphPrefix"
    effect    = "Allow"
    actions   = ["s3:GetObject", "s3:PutObject"]
    resources = ["${local.curated_graph}/*"]
  }

  statement {
    sid       = "ReadWriteRunRecords"
    effect    = "Allow"
    actions   = ["s3:GetObject", "s3:PutObject"]
    resources = ["${local.artifact_runs}/*", "${local.artifact_marker}/*"]
  }

  statement {
    sid       = "ListLoaderPrefixes"
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = [var.curated_bucket_arn, var.artifact_bucket_arn]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values = [
        "graph/env=${local.env}/scope=${local.scope}/*",
        "runs/env=${local.env}/scope=${local.scope}/*",
        "scholarchain-target/env=${local.env}/*",
      ]
    }
  }

  statement {
    sid       = "EnvironmentKeyUse"
    effect    = "Allow"
    actions   = ["kms:Decrypt", "kms:GenerateDataKey"]
    resources = [var.kms_key_arn]
  }
}

resource "aws_iam_role" "graph_loader" {
  name                 = "${var.name_prefix}-graph-loader-task"
  description          = "Graph loader: Neptune write and bulk load, graph and run prefixes (contract 7.3)"
  assume_role_policy   = data.aws_iam_policy_document.ecs_tasks_assume.json
  permissions_boundary = var.permissions_boundary_arn
}

resource "aws_iam_role_policy" "graph_loader" {
  name   = "graph-loader"
  role   = aws_iam_role.graph_loader.id
  policy = data.aws_iam_policy_document.graph_loader.json
}

resource "aws_iam_role_policy" "graph_loader_ledger" {
  name   = "ledger-writer"
  role   = aws_iam_role.graph_loader.id
  policy = data.aws_iam_policy_document.ledger_writer.json
}

# Run / S3 loader.
data "aws_iam_policy_document" "run_loader" {
  statement {
    sid       = "ReadWriteSemanticContext"
    effect    = "Allow"
    actions   = ["s3:GetObject", "s3:PutObject"]
    resources = ["${local.curated_summaries}/*", "${local.curated_marker}/*"]
  }

  statement {
    sid       = "ReadWriteRunRecordsAndReports"
    effect    = "Allow"
    actions   = ["s3:GetObject", "s3:PutObject"]
    resources = ["${local.artifact_runs}/*", "${local.artifact_reports}/*", "${local.artifact_marker}/*"]
  }

  statement {
    sid       = "ListLoaderPrefixes"
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = [var.curated_bucket_arn, var.artifact_bucket_arn]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values = [
        "semantic-context/env=${local.env}/*",
        "runs/env=${local.env}/scope=${local.scope}/*",
        "reports/env=${local.env}/scope=${local.scope}/*",
        "scholarchain-target/env=${local.env}/*",
      ]
    }
  }

  # Phase-14 B10 (D-02 item 2, escalation rule 3): read the graph export the loader stages for
  # Neptune (hash and shape checks). Read only: no PutObject on this prefix.
  statement {
    sid       = "ReadCuratedGraphPrefix"
    effect    = "Allow"
    actions   = ["s3:GetObject"]
    resources = ["${local.curated_graph}/*"]
  }

  statement {
    sid       = "ListCuratedGraphPrefix"
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = [var.curated_bucket_arn]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["graph/env=${local.env}/scope=${local.scope}/*"]
    }
  }

  statement {
    sid       = "EnvironmentKeyUse"
    effect    = "Allow"
    actions   = ["kms:Decrypt", "kms:GenerateDataKey"]
    resources = [var.kms_key_arn]
  }
}

resource "aws_iam_role" "run_loader" {
  name                 = "${var.name_prefix}-run-loader-task"
  description          = "Run and S3 loader: conditional puts to semantic-context and run prefixes (contract 7.3)"
  assume_role_policy   = data.aws_iam_policy_document.ecs_tasks_assume.json
  permissions_boundary = var.permissions_boundary_arn
}

resource "aws_iam_role_policy" "run_loader" {
  name   = "run-loader"
  role   = aws_iam_role.run_loader.id
  policy = data.aws_iam_policy_document.run_loader.json
}

resource "aws_iam_role_policy" "run_loader_ledger" {
  name   = "ledger-writer"
  role   = aws_iam_role.run_loader.id
  policy = data.aws_iam_policy_document.ledger_writer.json
}

# Vector loader.
data "aws_iam_policy_document" "vector_loader" {
  statement {
    sid    = "VectorsWrite"
    effect = "Allow"
    actions = [
      "s3vectors:GetIndex",
      "s3vectors:PutVectors",
      "s3vectors:GetVectors",
      "s3vectors:ListVectors",
      "s3vectors:QueryVectors",
      # The scope claim lives in the index tags (integration contract 7.3, phase-12 D-03 item 4).
      "s3vectors:ListTagsForResource",
    ]
    resources = local.index_arns
  }

  statement {
    sid       = "EnqueueEmbeddingWork"
    effect    = "Allow"
    actions   = ["sqs:SendMessage", "sqs:GetQueueAttributes"]
    resources = [var.queue_arn]
  }

  # Hash checks of the textRef objects (phase-11 D-02 item 5): read only, no PutObject, no Delete.
  statement {
    sid       = "ReadSummaryTextsForHashChecks"
    effect    = "Allow"
    actions   = ["s3:GetObject"]
    resources = ["${local.curated_summaries}/*"]
  }

  # Phase-14 B10 (D-02 item 2, escalation rule 3): read the graph export prefix. Read only: no
  # PutObject on this prefix.
  statement {
    sid       = "ReadCuratedGraphPrefix"
    effect    = "Allow"
    actions   = ["s3:GetObject"]
    resources = ["${local.curated_graph}/*"]
  }

  statement {
    sid       = "ListCuratedGraphPrefix"
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = [var.curated_bucket_arn]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["graph/env=${local.env}/scope=${local.scope}/*"]
    }
  }

  # Titan embeddings: InvokeModel ONLY (no Converse, no InvokeModelWithResponseStream).
  statement {
    sid       = "InvokeEmbeddingModel"
    effect    = "Allow"
    actions   = ["bedrock:InvokeModel"]
    resources = [local.embedding_model_arn]
  }

  statement {
    sid       = "EnvironmentKeyUse"
    effect    = "Allow"
    actions   = ["kms:Decrypt", "kms:GenerateDataKey"]
    resources = [var.kms_key_arn]
  }
}

# Graph count task (Phase 15 infra-a7, storage report 71; escalation rule 3 security change). GraphCountMain is a
# ONE-OFF read-only task the S2 session runs after the Neptune restore (scripts/run-bounded-pipeline.sh
# count-restored-graph). A dedicated role instead of the api role: the api role also writes evidence bundles and session
# tables and reads secrets-adjacent markers, none of which a count needs, and the count needs one write the api must
# never have. Exactly: read-only graph queries (neptune-db:ReadDataViaQuery, the api's own grant), the key, and
# s3:PutObject on the restored-counts prefix of the curated graph prefix (the --output object, a conditional put that
# never overwrites). The role holds no s3:GetObject, so a put onto an EXISTING key (HTTP 412) cannot be settled as a
# same-content no-op: every attempt writes a NEW key (count-restored-graph appends the attempt's UTC time). No other S3 action, no Delete, no DynamoDB, no queue, no graph write.
# UNVERIFIED: that the run-pointer and scope reads of ExecutorGraphReadPort need nothing else (they are graph reads).
data "aws_iam_policy_document" "graph_count" {
  statement {
    sid       = "GraphReadOnly"
    effect    = "Allow"
    actions   = ["neptune-db:ReadDataViaQuery"]
    resources = [local.neptune_data_arn]
  }

  statement {
    sid       = "PutRestoredCountsOnly"
    effect    = "Allow"
    actions   = ["s3:PutObject"]
    resources = ["${local.curated_graph}/staging/restored-counts/*"]
  }

  statement {
    sid       = "EnvironmentKeyUse"
    effect    = "Allow"
    actions   = ["kms:Decrypt", "kms:GenerateDataKey"]
    resources = [var.kms_key_arn]
  }
}

resource "aws_iam_role" "graph_count" {
  name                 = "${var.name_prefix}-graph-count-task"
  description          = "Graph count one-off task: read-only graph counts, one S3 prefix to write the result"
  assume_role_policy   = data.aws_iam_policy_document.ecs_tasks_assume.json
  permissions_boundary = var.permissions_boundary_arn
}

resource "aws_iam_role_policy" "graph_count" {
  name   = "graph-count"
  role   = aws_iam_role.graph_count.id
  policy = data.aws_iam_policy_document.graph_count.json
}

resource "aws_iam_role" "vector_loader" {
  name                 = "${var.name_prefix}-vector-loader-task"
  description          = "Vector loader: put vectors into the five indexes, enqueue and embed (contract 7.3)"
  assume_role_policy   = data.aws_iam_policy_document.ecs_tasks_assume.json
  permissions_boundary = var.permissions_boundary_arn
}

resource "aws_iam_role_policy" "vector_loader" {
  name   = "vector-loader"
  role   = aws_iam_role.vector_loader.id
  policy = data.aws_iam_policy_document.vector_loader.json
}

resource "aws_iam_role_policy" "vector_loader_ledger" {
  name   = "ledger-writer"
  role   = aws_iam_role.vector_loader.id
  policy = data.aws_iam_policy_document.ledger_writer.json
}

# ---------------------------------------------------------------------------------------------
# 7.5 Application deployment role. Distinct from every runtime role. Assumed only by principals
# the human lists in var.deploy_trusted_principal_arns (the approved scripts run under them).
# Scope: push to the services repository, update the ECS services (api, embedding-worker, embedder) and register task
# definitions, run the three loader tasks, read logs. It cannot delete anything and it cannot
# change IAM. The identity that applies Terraform is managed by the human outside this stack.
# ---------------------------------------------------------------------------------------------

data "aws_iam_policy_document" "deploy_assume" {
  count = length(var.deploy_trusted_principal_arns) > 0 ? 1 : 0

  statement {
    sid     = "TrustedDeployPrincipals"
    effect  = "Allow"
    actions = ["sts:AssumeRole"]
    principals {
      type        = "AWS"
      identifiers = var.deploy_trusted_principal_arns
    }
  }
}

data "aws_iam_policy_document" "deploy" {
  count = length(var.deploy_trusted_principal_arns) > 0 ? 1 : 0

  statement {
    sid       = "EcrAuthToken"
    effect    = "Allow"
    actions   = ["ecr:GetAuthorizationToken"]
    resources = ["*"]
  }

  statement {
    sid    = "PushServicesImage"
    effect = "Allow"
    actions = [
      "ecr:BatchCheckLayerAvailability",
      "ecr:InitiateLayerUpload",
      "ecr:UploadLayerPart",
      "ecr:CompleteLayerUpload",
      "ecr:PutImage",
      "ecr:BatchGetImage",
      "ecr:GetDownloadUrlForLayer",
      "ecr:DescribeImages",
    ]
    resources = [var.ecr_repository_arn]
  }

  statement {
    sid    = "UpdateServices"
    effect = "Allow"
    actions = [
      "ecs:UpdateService",
      "ecs:DescribeServices",
    ]
    resources = ["arn:${local.partition}:ecs:${var.region}:${local.account_id}:service/${var.ecs_cluster_name}/*"]
  }

  statement {
    sid    = "RunLoaderTasks"
    effect = "Allow"
    actions = [
      "ecs:RunTask",
      "ecs:DescribeTasks",
      "ecs:StopTask",
    ]
    resources = [
      "arn:${local.partition}:ecs:${var.region}:${local.account_id}:task-definition/${var.name_prefix}-*",
      "arn:${local.partition}:ecs:${var.region}:${local.account_id}:task/${var.ecs_cluster_name}/*",
    ]
  }

  statement {
    sid       = "RegisterTaskDefinitions"
    effect    = "Allow"
    actions   = ["ecs:RegisterTaskDefinition", "ecs:DescribeTaskDefinition"]
    resources = ["*"]
  }

  statement {
    sid       = "DescribeCluster"
    effect    = "Allow"
    actions   = ["ecs:DescribeClusters"]
    resources = ["arn:${local.partition}:ecs:${var.region}:${local.account_id}:cluster/${var.ecs_cluster_name}"]
  }

  statement {
    sid     = "PassTaskRolesToEcs"
    effect  = "Allow"
    actions = ["iam:PassRole"]
    resources = [
      aws_iam_role.execution.arn,
      aws_iam_role.api.arn,
      aws_iam_role.worker.arn,
      aws_iam_role.embedder.arn,
      aws_iam_role.graph_loader.arn,
      aws_iam_role.run_loader.arn,
      aws_iam_role.vector_loader.arn,
      aws_iam_role.graph_count.arn,
    ]
    condition {
      test     = "StringEquals"
      variable = "iam:PassedToService"
      values   = ["ecs-tasks.amazonaws.com"]
    }
  }

  statement {
    sid       = "ReadServiceLogs"
    effect    = "Allow"
    actions   = ["logs:GetLogEvents", "logs:FilterLogEvents", "logs:DescribeLogStreams"]
    resources = [for arn in values(var.log_group_arns) : "${arn}:*"]
  }

  # Job jars for the transient EMR cluster (uploaded by the approved package/deploy scripts).
  statement {
    sid       = "PublishEmrJobCode"
    effect    = "Allow"
    actions   = ["s3:PutObject", "s3:GetObject"]
    resources = ["${var.artifact_bucket_arn}/emr-code/env=${local.env}/scope=${local.scope}/*"]
  }

  statement {
    sid       = "ListEmrJobCode"
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = [var.artifact_bucket_arn]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["emr-code/env=${local.env}/scope=${local.scope}/*"]
    }
  }

  statement {
    sid       = "EncryptEmrJobCode"
    effect    = "Allow"
    actions   = ["kms:GenerateDataKey", "kms:Decrypt"]
    resources = [var.kms_key_arn]
  }

  statement {
    sid       = "ReadQueueDepth"
    effect    = "Allow"
    actions   = ["sqs:GetQueueAttributes"]
    resources = [var.queue_arn]
  }

  # Step Functions start for the bounded pipeline (contract 7.5). The ARN is built from the
  # state machine name (no module cycle: the pipeline module needs the loader roles above).
  dynamic "statement" {
    for_each = var.pipeline_state_machine_name == null ? [] : [1]
    content {
      sid     = "RunBoundedPipeline"
      effect  = "Allow"
      actions = ["states:StartExecution", "states:DescribeExecution", "states:StopExecution"]
      resources = [
        "arn:${local.partition}:states:${var.region}:${local.account_id}:stateMachine:${var.pipeline_state_machine_name}",
        "arn:${local.partition}:states:${var.region}:${local.account_id}:execution:${var.pipeline_state_machine_name}:*",
      ]
    }
  }
}

resource "aws_iam_role" "deploy" {
  count = length(var.deploy_trusted_principal_arns) > 0 ? 1 : 0

  name                 = "${var.name_prefix}-app-deploy"
  description          = "Application deployment: image push, ECS service update, loader task start (contract 7.5)"
  assume_role_policy   = data.aws_iam_policy_document.deploy_assume[0].json
  max_session_duration = 3600
  permissions_boundary = var.permissions_boundary_arn
}

resource "aws_iam_role_policy" "deploy" {
  count = length(var.deploy_trusted_principal_arns) > 0 ? 1 : 0

  name   = "app-deploy"
  role   = aws_iam_role.deploy[0].id
  policy = data.aws_iam_policy_document.deploy[0].json
}
