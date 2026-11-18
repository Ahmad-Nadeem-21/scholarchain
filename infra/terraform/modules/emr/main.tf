# EMR (Hadoop + Spark) for the bounded pipeline: roles (integration contract 7.4), the cluster
# security configuration, the bootstrap script and every setting the Step Functions state machine
# needs to launch a TRANSIENT cluster.
#
# No aws_emr_cluster is created here on purpose. A cluster is a billed, always-on resource, so the
# bounded pipeline creates TWO per run, one after the other (Phase 15 D-03 item 11; modules/pipeline:
# createCluster.sync -> steps -> terminateCluster.sync, twice), and terminates each:
#   cluster H  emr-7.x       (Hadoop MapReduce stages, then the ER wrapper step)  var.hadoop_release_label
#   cluster S  emr-spark-8.x (SparkAnalytics)                                      var.spark_release_label
# What the two share (service role, bootstrap script, ER script, security groups) exists once; every
# 8.x-only piece (security configuration without the EMRFS block, the multipart grants of the
# instance profile) exists for cluster S only. Safety nets: an idle-timeout auto-termination policy
# on each cluster, a state-machine timeout, and a bounded managed-scaling ceiling.
#
# Bounded capacity: 1 primary node + core nodes, managed scaling to at most var.max_total_instances
# instances in total (primary included) PER CLUSTER; the clusters never run together. That ceiling is validated at 5, the placeholder in
# docs/agents.md escalation rule 6; raising it is a human gate. On-demand only: Spot task capacity
# is not used because no step handles a Spot interruption.
#
# Private subnets without NAT: S3 and DynamoDB gateway endpoints, interface endpoints for the EMR
# API, STS, KMS and logs (modules/network). Each release is one pinned label. EMR8-SPECIFIC: the 8.x
# labels need the EMR service endpoint in the VPC, created in modules/network (a VPC-level resource;
# cluster H's nodes share the security groups but do not use it; EMR management guide, "Private subnets").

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

  raw_arn      = var.raw_bucket_arn
  curated_arn  = var.curated_bucket_arn
  artifact_arn = var.artifact_bucket_arn

  # Artifact-bucket prefixes. logs/ and runs/ are in the contract (3.3); emr-code/ holds the jars
  # and the bootstrap script (PROPOSED, departure 8 in the 12b report).
  logs_root_prefix = "logs/env=${local.env}/scope=${local.scope}"
  log_prefix       = "${local.logs_root_prefix}/emr"
  code_prefix      = "emr-code/env=${local.env}/scope=${local.scope}"
  bootstrap_key    = "${local.code_prefix}/bootstrap/bootstrap.sh"
  runs_prefix      = "runs/env=${local.env}/scope=${local.scope}"
  curated_prefix   = "curated/env=${local.env}"
  graph_prefix     = "graph/env=${local.env}/scope=${local.scope}"
  emr_aws_read_arn = ["arn:${local.partition}:s3:::${var.region}.elasticmapreduce/*", "arn:${local.partition}:s3:::elasticmapreduce/*"]

  er_step_key = "${local.code_prefix}/step/er-step.sh"

  # vCPUs per instance of the instance types this module accepts. An unknown type fails the
  # capacity precondition below (fail closed): adding one is a reviewed change.
  vcpus_by_instance_type = {
    "m5.large"   = 2
    "m5.xlarge"  = 4
    "m5.2xlarge" = 8
    "m5.4xlarge" = 16
  }
  vcpus_per_instance = lookup(local.vcpus_by_instance_type, var.instance_type, null)
  max_total_vcpus    = local.vcpus_per_instance == null ? null : var.max_total_instances * local.vcpus_per_instance

  # Initial size of each cluster: 1 primary + core nodes.
  hadoop_initial_vcpus = local.vcpus_per_instance == null ? null : (1 + var.hadoop_core_instance_count) * local.vcpus_per_instance
  spark_initial_vcpus  = local.vcpus_per_instance == null ? null : (1 + var.spark_core_instance_count) * local.vcpus_per_instance

  synthesis_profile_arn = "arn:${local.partition}:bedrock:${var.region}:${local.account_id}:inference-profile/${var.adjudication_inference_profile_id}"
  synthesis_model_arns = [
    for r in var.adjudication_destination_regions :
    "arn:${local.partition}:bedrock:${r}::foundation-model/${var.adjudication_foundation_model_id}"
  ]
}

# EACH cluster at its largest (primary + managed-scaling core nodes up to max_total_instances; the
# clusters run one after the other, never together) must fit the vCPU ceiling (phase-13 D-02 item 15: 20 vCPUs by default under the approved 64 vCPU
# On-Demand Standard quota; 16 is the variable-reachable fallback), in addition
# to the instance-count ceiling validated on max_total_instances. The pipeline module launches the
# cluster with exactly these numbers.
resource "terraform_data" "capacity_ceiling" {
  lifecycle {
    precondition {
      condition     = local.vcpus_per_instance != null
      error_message = "instance_type ${var.instance_type} is not in the vCPU table of modules/emr (m5.large, m5.xlarge, m5.2xlarge, m5.4xlarge). Add it there after review."
    }

    precondition {
      condition     = local.max_total_vcpus != null && local.max_total_vcpus <= var.max_vcpus
      error_message = "The cluster would reach ${local.max_total_vcpus == null ? "an unknown number of" : local.max_total_vcpus} vCPUs (max_total_instances ${var.max_total_instances} x ${local.vcpus_per_instance == null ? "unknown" : local.vcpus_per_instance} vCPUs), above max_vcpus ${var.max_vcpus}. Lower emr_max_total_instances or use a smaller instance type; raising max_vcpus needs the EC2 vCPU quota and a human decision."
    }

    precondition {
      condition     = local.max_total_vcpus != null && local.hadoop_initial_vcpus <= var.max_vcpus && var.hadoop_core_instance_count + 1 <= var.max_total_instances
      error_message = "The initial cluster H (1 primary + hadoop_core_instance_count core nodes) must fit max_vcpus and max_total_instances."
    }

    precondition {
      condition     = local.max_total_vcpus != null && local.spark_initial_vcpus <= var.max_vcpus && var.spark_core_instance_count + 1 <= var.max_total_instances
      error_message = "The initial cluster S (1 primary + spark_core_instance_count core nodes) must fit max_vcpus and max_total_instances."
    }
  }
}

# ---------------------------------------------------------------------------------------------
# EMR service role. EMR-managed policy for cluster management (contract 7.4) plus use of the
# environment key for EBS encryption. The managed policy requires the
# for-use-with-amazon-emr-managed-policies tag on the cluster, subnets and security groups.
# ---------------------------------------------------------------------------------------------

data "aws_iam_policy_document" "service_assume" {
  statement {
    sid     = "EmrServiceAssume"
    effect  = "Allow"
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["elasticmapreduce.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [local.account_id]
    }
    condition {
      test     = "ArnLike"
      variable = "aws:SourceArn"
      values   = ["arn:${local.partition}:elasticmapreduce:${var.region}:${local.account_id}:*"]
    }
  }
}

resource "aws_iam_role" "service" {
  name                 = "${var.name_prefix}-emr-service"
  description          = "EMR service role: EMR-managed policy for cluster management (contract 7.4)"
  assume_role_policy   = data.aws_iam_policy_document.service_assume.json
  permissions_boundary = var.permissions_boundary_arn
}

resource "aws_iam_role_policy_attachment" "service" {
  role       = aws_iam_role.service.name
  policy_arn = "arn:${local.partition}:iam::aws:policy/service-role/AmazonEMRServicePolicy_v2"
}

data "aws_iam_policy_document" "service_kms" {
  statement {
    sid    = "EnvironmentKeyForEbsEncryption"
    effect = "Allow"
    actions = [
      "kms:Decrypt",
      "kms:DescribeKey",
      "kms:GenerateDataKeyWithoutPlaintext",
      "kms:ReEncrypt*",
    ]
    resources = [var.kms_key_arn]
  }

  statement {
    sid       = "EnvironmentKeyGrantsForEbs"
    effect    = "Allow"
    actions   = ["kms:CreateGrant"]
    resources = [var.kms_key_arn]
    condition {
      test     = "Bool"
      variable = "kms:GrantIsForAWSResource"
      values   = ["true"]
    }
  }
}

resource "aws_iam_role_policy" "service_kms" {
  name   = "environment-key"
  role   = aws_iam_role.service.id
  policy = data.aws_iam_policy_document.service_kms.json
}

# AmazonEMRServicePolicy_v2 allows iam:PassRole only for a role NAMED EMR_EC2_DefaultRole
# (https://docs.aws.amazon.com/emr/latest/ManagementGuide/emr-iam-role.html, statement
# PassRoleForEC2). The instance-profile role of this stack has its own name, so without this grant
# the cluster launch fails when EMR passes the instance role to EC2 (12b review Q1).
data "aws_iam_policy_document" "service_passrole" {
  statement {
    sid       = "PassInstanceProfileRoleToEc2"
    effect    = "Allow"
    actions   = ["iam:PassRole"]
    resources = [aws_iam_role.ec2.arn, aws_iam_role.ec2_spark.arn]
    condition {
      test     = "StringEquals"
      variable = "iam:PassedToService"
      values   = ["ec2.amazonaws.com"]
    }
  }
}

resource "aws_iam_role_policy" "service_passrole" {
  name   = "pass-instance-profile-role"
  role   = aws_iam_role.service.id
  policy = data.aws_iam_policy_document.service_passrole.json
}

# ---------------------------------------------------------------------------------------------
# EMR EC2 instance profile (Hadoop and Spark jobs). Data only through S3 (CLAUDE.md boundary
# rule 2): no Neptune, DynamoDB, S3 Vectors or (by default) Bedrock action.
# ---------------------------------------------------------------------------------------------

data "aws_iam_policy_document" "ec2_assume" {
  statement {
    sid     = "Ec2Assume"
    effect  = "Allow"
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["ec2.amazonaws.com"]
    }
  }
}

data "aws_iam_policy_document" "ec2" {
  statement {
    sid       = "ReadRaw"
    effect    = "Allow"
    actions   = ["s3:GetObject"]
    resources = ["${local.raw_arn}/*"]
  }

  statement {
    sid       = "ReadWriteCuratedAndGraph"
    effect    = "Allow"
    actions   = ["s3:GetObject", "s3:PutObject"]
    resources = ["${local.curated_arn}/${local.curated_prefix}/*", "${local.curated_arn}/${local.graph_prefix}/*"]
  }

  statement {
    sid     = "ReadWriteRunsAndLogs"
    effect  = "Allow"
    actions = ["s3:GetObject", "s3:PutObject"]
    resources = [
      "${local.artifact_arn}/${local.runs_prefix}/*",
      "${local.artifact_arn}/${local.log_prefix}/*",
    ]
  }

  # The Hadoop FileOutputCommitter and EMRFS commit by copy and delete (_temporary/ then final), so
  # DeleteObject is required on the JOB OUTPUT prefixes (12b review M4, phase-11 D-04). Nothing is
  # deletable under raw, runs/, semantic-context summaries, emr-code or any other prefix. The same
  # prefixes (and only these) are in the S3 gateway endpoint policy (modules/network).
  statement {
    sid     = "DeleteJobOutputPrefixesOnly"
    effect  = "Allow"
    actions = ["s3:DeleteObject"]
    resources = [
      "${local.curated_arn}/${local.curated_prefix}/*",
      "${local.curated_arn}/${local.graph_prefix}/*",
      "${local.artifact_arn}/${local.logs_root_prefix}/*",
    ]
  }

  statement {
    sid       = "ReadJobCodeAndBootstrap"
    effect    = "Allow"
    actions   = ["s3:GetObject"]
    resources = ["${local.artifact_arn}/${local.code_prefix}/*"]
  }

  statement {
    sid       = "ListRawBucket"
    effect    = "Allow"
    actions   = ["s3:ListBucket", "s3:GetBucketLocation"]
    resources = [local.raw_arn]
  }

  statement {
    sid       = "ListCuratedPrefixes"
    effect    = "Allow"
    actions   = ["s3:ListBucket", "s3:GetBucketLocation"]
    resources = [local.curated_arn]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["${local.curated_prefix}/*", "${local.graph_prefix}/*", "graph/env=${local.env}", "curated/env=${local.env}"]
    }
  }

  statement {
    sid       = "ListArtifactPrefixes"
    effect    = "Allow"
    actions   = ["s3:ListBucket", "s3:GetBucketLocation"]
    resources = [local.artifact_arn]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["${local.runs_prefix}/*", "${local.log_prefix}/*", "${local.code_prefix}/*"]
    }
  }

  # Private-subnet EMR reads AWS-owned buckets for bootstrap and package installs.
  statement {
    sid       = "ReadEmrRegionalBuckets"
    effect    = "Allow"
    actions   = ["s3:GetObject"]
    resources = local.emr_aws_read_arn
  }

  statement {
    sid       = "EnvironmentKeyUse"
    effect    = "Allow"
    actions   = ["kms:Decrypt", "kms:GenerateDataKey", "kms:DescribeKey"]
    resources = [var.kms_key_arn]
  }

  statement {
    sid       = "EnvironmentKeyGrantsForEbsAndLocalDisk"
    effect    = "Allow"
    actions   = ["kms:CreateGrant"]
    resources = [var.kms_key_arn]
    condition {
      test     = "Bool"
      variable = "kms:GrantIsForAWSResource"
      values   = ["true"]
    }
  }

  # Entity-resolution adjudication on EMR (contract 7.4): only when the human enables it.
  dynamic "statement" {
    for_each = var.allow_adjudication_bedrock ? [1] : []
    content {
      sid       = "InvokeAdjudicationProfile"
      effect    = "Allow"
      actions   = ["bedrock:InvokeModel"]
      resources = [local.synthesis_profile_arn]
    }
  }

  dynamic "statement" {
    for_each = var.allow_adjudication_bedrock ? [1] : []
    content {
      sid       = "InvokeAdjudicationFoundationModelViaProfile"
      effect    = "Allow"
      actions   = ["bedrock:InvokeModel"]
      resources = local.synthesis_model_arns
      condition {
        test     = "StringEquals"
        variable = "bedrock:InferenceProfileArn"
        values   = [local.synthesis_profile_arn]
      }
    }
  }
}

resource "aws_iam_role" "ec2" {
  name                 = "${var.name_prefix}-emr-ec2"
  description          = "EMR instance profile role: S3 data only, no store or model access (contract 7.4)"
  assume_role_policy   = data.aws_iam_policy_document.ec2_assume.json
  permissions_boundary = var.permissions_boundary_arn
}

resource "aws_iam_role_policy" "ec2" {
  name   = "emr-job-data"
  role   = aws_iam_role.ec2.id
  policy = data.aws_iam_policy_document.ec2.json
}

resource "aws_iam_instance_profile" "ec2" {
  name = "${var.name_prefix}-emr-ec2"
  role = aws_iam_role.ec2.name
}

# EMR8-SPECIFIC: the instance profile of cluster S = the cluster H policy plus the multipart grants.
# emr-spark-8.x writes S3 output with the Hadoop S3A/multipart path rather than the EMRFS committer,
# so multipart uploads must be abortable and listable (Phase 15 D-01 item 5). Same prefixes as the
# job output statements above; the S3 gateway endpoint policy already allows both actions on this
# environment's buckets. Cluster H (EMRFS, emr-7.x) does not get them.
data "aws_iam_policy_document" "ec2_spark_extra" {
  statement {
    sid     = "AbortMultipartUploadsOnJobOutputPrefixes"
    effect  = "Allow"
    actions = ["s3:AbortMultipartUpload"]
    resources = [
      "${local.curated_arn}/${local.curated_prefix}/*",
      "${local.curated_arn}/${local.graph_prefix}/*",
      "${local.artifact_arn}/${local.logs_root_prefix}/*",
      "${local.artifact_arn}/${local.runs_prefix}/*",
    ]
  }

  # No s3:prefix condition here on purpose (review 03 m7). Whether s3:ListBucketMultipartUploads honours s3:prefix
  # could not be confirmed: the Service Authorization Reference page for S3
  # (https://docs.aws.amazon.com/service-authorization/latest/reference/list_s3.html) was not retrievable down to
  # this action's condition-key row. A condition the action does not support would deny the call and fail the
  # Spark write mid-run (a lost run costs more than the exposure). The grant lists upload metadata only (no
  # object read or write), on the two buckets of this environment; AbortMultipartUpload stays prefix-scoped.
  statement {
    sid       = "ListMultipartUploadsCuratedAndArtifact"
    effect    = "Allow"
    actions   = ["s3:ListBucketMultipartUploads"]
    resources = [local.curated_arn, local.artifact_arn]
  }
}

data "aws_iam_policy_document" "ec2_spark" {
  source_policy_documents = [
    data.aws_iam_policy_document.ec2.json,
    data.aws_iam_policy_document.ec2_spark_extra.json,
  ]
}

resource "aws_iam_role" "ec2_spark" {
  name                 = "${var.name_prefix}-emr-ec2-spark"
  description          = "EMR instance profile role of the Spark cluster (emr-spark-8.x): S3 data only plus multipart grants (contract 7.4)"
  assume_role_policy   = data.aws_iam_policy_document.ec2_assume.json
  permissions_boundary = var.permissions_boundary_arn
}

resource "aws_iam_role_policy" "ec2_spark" {
  name   = "emr-job-data"
  role   = aws_iam_role.ec2_spark.id
  policy = data.aws_iam_policy_document.ec2_spark.json
}

resource "aws_iam_instance_profile" "ec2_spark" {
  name = "${var.name_prefix}-emr-ec2-spark"
  role = aws_iam_role.ec2_spark.name
}

# ---------------------------------------------------------------------------------------------
# Security configurations: encryption at rest for local disks and EBS with the environment key,
# and IMDSv2 only. In-transit encryption is off: it needs a certificate bundle in S3 (a managed
# artifact the course environment does not have); traffic stays inside the VPC.
#   this   cluster H (emr-7.x): also EMRFS SSE-KMS.
#   spark  cluster S (EMR8-SPECIFIC): NO EMRFS S3EncryptionConfiguration block, because EMRFS is
#          not the S3 client on emr-spark-8.x; objects are encrypted by the bucket default SSE-KMS
#          (modules/data_lake).
# ---------------------------------------------------------------------------------------------

resource "aws_emr_security_configuration" "this" {
  #checkov:skip=CKV_AWS_351: human-ratified exception, phase-11 D-05 item 5 (extends D-04 item 4): EMR intra-cluster traffic (Hadoop and Spark shuffle, HDFS, YARN) is plaintext. The clusters are in private subnets only, transient (idle auto-termination), single-tenant (one run scope) and bounded (at most 5 instances); in-transit encryption would need a TLS certificate bundle in S3 that this environment does not have
  name = "${var.name_prefix}-emr-security"

  configuration = jsonencode({
    EncryptionConfiguration = {
      EnableInTransitEncryption = false
      EnableAtRestEncryption    = true
      AtRestEncryptionConfiguration = {
        S3EncryptionConfiguration = {
          EncryptionMode = "SSE-KMS"
          AwsKmsKey      = var.kms_key_arn
        }
        LocalDiskEncryptionConfiguration = {
          EncryptionKeyProviderType = "AwsKms"
          AwsKmsKey                 = var.kms_key_arn
          EnableEbsEncryption       = true
        }
      }
    }
    InstanceMetadataServiceConfiguration = {
      MinimumInstanceMetadataServiceVersion = 2
      HttpPutResponseHopLimit               = 1
    }
  })
}

# EMR8-SPECIFIC: cluster S. No EMRFS S3EncryptionConfiguration block.
resource "aws_emr_security_configuration" "spark" {
  #checkov:skip=CKV_AWS_351: same human-ratified exception as aws_emr_security_configuration.this (phase-11 D-05 item 5): plaintext intra-cluster traffic on a private-subnet, transient, bounded cluster
  name = "${var.name_prefix}-emr-security-s"

  configuration = jsonencode({
    EncryptionConfiguration = {
      EnableInTransitEncryption = false
      EnableAtRestEncryption    = true
      AtRestEncryptionConfiguration = {
        LocalDiskEncryptionConfiguration = {
          EncryptionKeyProviderType = "AwsKms"
          AwsKmsKey                 = var.kms_key_arn
          EnableEbsEncryption       = true
        }
      }
    }
    InstanceMetadataServiceConfiguration = {
      MinimumInstanceMetadataServiceVersion = 2
      HttpPutResponseHopLimit               = 1
    }
  })
}

# ---------------------------------------------------------------------------------------------
# Bootstrap script: provenance markers only (no package install: the cluster has no internet).
# ---------------------------------------------------------------------------------------------

resource "aws_s3_object" "bootstrap" {
  bucket       = var.artifact_bucket_name
  key          = local.bootstrap_key
  content      = file("${path.module}/files/bootstrap.sh")
  content_type = "text/x-shellscript"
  kms_key_id   = var.kms_key_arn

  # Re-upload when the script changes (etag is unusable with SSE-KMS).
  source_hash = md5(file("${path.module}/files/bootstrap.sh"))
}

# ---------------------------------------------------------------------------------------------
# Entity-resolution wrapper script (Phase 15 D-01 item 6). A fixed, reviewed script that the state
# machine's ER step downloads and runs on the primary node with `bash`; every variable part arrives
# as a positional argument that the script quotes, so no execution-input text is ever interpolated
# into shell code. Read through the existing ReadJobCodeAndBootstrap grant (emr-code prefix).
# ---------------------------------------------------------------------------------------------

resource "aws_s3_object" "er_step" {
  bucket       = var.artifact_bucket_name
  key          = local.er_step_key
  content      = file("${path.module}/files/er-step.sh")
  content_type = "text/x-shellscript"
  kms_key_id   = var.kms_key_arn

  source_hash = md5(file("${path.module}/files/er-step.sh"))
}
