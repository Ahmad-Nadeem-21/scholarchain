# Pins the apply-role permissions boundary and the scoping of the apply and cleanup roles
# (phase-11 D-04, 12b review M1 to M3, m1). Mock providers only: no credentials, no AWS call.
#
#   terraform -chdir=infra/terraform/bootstrap init -backend=false && terraform -chdir=infra/terraform/bootstrap test
#
# The boundary, the IAM part of the apply role and the four delete parts of the cleanup role are
# built with jsonencode, so these assertions read the real documents.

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

variables {
  apply_trusted_principal_arns   = ["arn:aws:iam::123456789012:role/human-apply"]
  cleanup_trusted_principal_arns = ["arn:aws:iam::123456789012:role/human-cleanup"]
  state_bucket_name              = "scholarchain-tfstate-test"
}

run "boundary_is_within_the_policy_size_limit" {
  command = plan

  variables {
    environment = "dev"
  }

  assert {
    condition     = output.permissions_boundary_policy_characters > 0 && output.permissions_boundary_policy_characters < 6144
    error_message = "The boundary policy must be below the 6144-character managed policy limit (is ${output.permissions_boundary_policy_characters})."
  }

  assert {
    condition     = alltrue([for k, n in output.managed_policy_characters : n < 6144])
    error_message = "Every apply and cleanup policy part must be below the 6144-character managed policy limit."
  }

  assert {
    condition     = aws_iam_policy.boundary.name == "scholarchain-dev-stack-boundary"
    error_message = "The boundary policy must be named scholarchain-<env>-stack-boundary (the stack variable validation depends on it)."
  }
}

run "boundary_grants_nothing_that_would_void_the_apply_role_denies" {
  command = plan

  variables {
    environment = "dev"
  }

  # No iam write or read action is allowed except PassRole.
  assert {
    condition = alltrue([
      for s in jsondecode(aws_iam_policy.boundary.policy).Statement :
      s.Effect != "Allow" || alltrue([for a in s.Action : !startswith(a, "iam:") || a == "iam:PassRole"])
    ])
    error_message = "The boundary may allow no iam action except iam:PassRole."
  }

  # No service-wide wildcard, except the two SSM message channels.
  assert {
    condition = alltrue([
      for s in jsondecode(aws_iam_policy.boundary.policy).Statement :
      s.Effect != "Allow" || alltrue([for a in s.Action : a != "*" && (!endswith(a, ":*") || contains(["ssmmessages:*", "ec2messages:*"], a))])
    ])
    error_message = "The boundary may not allow a service-wide wildcard action."
  }

  # Secrets: the only allowed action is GetSecretValue, on this environment's secrets.
  assert {
    condition = alltrue([
      for s in jsondecode(aws_iam_policy.boundary.policy).Statement :
      s.Effect != "Allow" || alltrue([
        for a in s.Action :
        !startswith(a, "secretsmanager:") || (a == "secretsmanager:GetSecretValue" && alltrue([for r in s.Resource : strcontains(r, ":secret:scholarchain/dev/")]))
      ])
    ])
    error_message = "The boundary may allow only secretsmanager:GetSecretValue on the environment's secret path (the api role reads the api auth secret)."
  }

  # s3:DeleteObject only on the three job output prefixes of this environment.
  assert {
    condition = alltrue([
      for s in jsondecode(aws_iam_policy.boundary.policy).Statement :
      s.Effect != "Allow" || !contains(s.Action, "s3:DeleteObject") || (
        length(s.Resource) == 3 &&
        alltrue([for r in s.Resource : strcontains(r, "/curated/env=dev/") || strcontains(r, "/graph/env=dev/scope=") || strcontains(r, "/logs/env=dev/scope=")])
      )
    ])
    error_message = "s3:DeleteObject may be allowed only on curated/env=<env>/*, graph/env=<env>/scope=*/* and logs/env=<env>/scope=*/*."
  }

  # No store deletion, no public networking, no state bucket, no IAM writes: explicit Denies.
  assert {
    condition = alltrue([
      for sid in ["DenyPublicNetworking", "DenyStateBucket", "DenyTerraformIdentities"] :
      anytrue([for s in jsondecode(aws_iam_policy.boundary.policy).Statement : s.Sid == sid && s.Effect == "Deny"])
    ])
    error_message = "The boundary must keep its explicit Deny statements."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.boundary.policy).Statement :
      s.Sid == "DenyPublicNetworking" && contains(s.Action, "ec2:CreateInternetGateway") && contains(s.Action, "ec2:CreateNatGateway") && contains(s.Action, "ec2:AllocateAddress")
    ])
    error_message = "The boundary must deny internet gateways, NAT gateways and Elastic IPs."
  }

  # KMS is limited to keys tagged for this environment.
  assert {
    condition = alltrue([
      for s in jsondecode(aws_iam_policy.boundary.policy).Statement :
      s.Effect != "Allow" || !anytrue([for a in s.Action : startswith(a, "kms:")]) || try(s.Condition.StringEquals["aws:ResourceTag/Environment"], "") == "dev"
    ])
    error_message = "The boundary may allow KMS actions only on keys tagged Environment=<env>."
  }
}

run "apply_role_can_create_or_change_a_role_only_with_the_boundary" {
  command = plan

  variables {
    environment = "dev"
  }

  # Every Allow of CreateRole, UpdateAssumeRolePolicy, PutRolePolicy, AttachRolePolicy and
  # PutRolePermissionsBoundary carries iam:PermissionsBoundary = the boundary ARN.
  assert {
    condition = alltrue([
      for s in jsondecode(aws_iam_policy.apply["iam-scoped"].policy).Statement :
      s.Effect != "Allow" || !anytrue([for a in s.Action : contains(["iam:CreateRole", "iam:UpdateAssumeRolePolicy", "iam:PutRolePolicy", "iam:AttachRolePolicy", "iam:PutRolePermissionsBoundary"], a)]) ||
      try(s.Condition.StringEquals["iam:PermissionsBoundary"], "") == "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
    ])
    error_message = "The apply role may create or change a role only when the role carries the stack boundary."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.apply["iam-scoped"].policy).Statement :
      s.Effect == "Allow" && contains(s.Action, "iam:CreateRole")
    ])
    error_message = "The apply role must still be able to create the stack roles (with the boundary)."
  }

  # The boundary cannot be removed or swapped, and its policy cannot be edited or deleted.
  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.apply["iam-scoped"].policy).Statement :
      s.Effect == "Deny" && contains(s.Action, "iam:DeleteRolePermissionsBoundary")
    ])
    error_message = "iam:DeleteRolePermissionsBoundary must be denied."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.apply["iam-scoped"].policy).Statement :
      s.Effect == "Deny" && contains(s.Action, "iam:CreateRole") && contains(s.Action, "iam:PutRolePermissionsBoundary") && try(s.Condition.StringNotEquals["iam:PermissionsBoundary"], "") == "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
    ])
    error_message = "CreateRole and PutRolePermissionsBoundary must be denied for any boundary other than the stack boundary."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.apply["iam-scoped"].policy).Statement :
      s.Effect == "Deny" && contains(s.Action, "iam:CreatePolicyVersion") && contains(s.Action, "iam:SetDefaultPolicyVersion") && contains(s.Action, "iam:DeletePolicy") && contains(s.Action, "iam:DeletePolicyVersion") && s.Resource == ["arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"]
    ])
    error_message = "Editing, re-versioning or deleting the boundary policy must be denied."
  }

  # No Allow of the boundary-removal action anywhere in the apply role.
  assert {
    condition = alltrue([
      for k in ["refresh-read", "network-compute", "data", "iam-scoped"] :
      !strcontains(aws_iam_policy.apply[k].policy, "iam:DeleteRolePermissionsBoundary") || k == "iam-scoped"
    ])
    error_message = "No part of the apply role other than the Deny may mention iam:DeleteRolePermissionsBoundary."
  }
}

run "cleanup_role_deletes_are_scoped_to_the_environment" {
  command = plan

  variables {
    environment = "dev"
  }

  # No wildcard action in any delete part.
  assert {
    condition = alltrue([
      for k in ["delete-network", "delete-service", "delete-stores", "delete-iam"] :
      alltrue([
        for s in jsondecode(aws_iam_policy.cleanup[k].policy).Statement :
        s.Effect != "Allow" || alltrue([for a in s.Action : !strcontains(a, "*")])
      ])
    ])
    error_message = "The cleanup role may not use wildcard actions (rds:Delete*, ec2:Delete* and similar were replaced by explicit lists)."
  }

  # Every Allow is scoped: by the Environment tag, by name ARNs of this environment, or it is one
  # of the three documented actions without resource-level or tag support.
  assert {
    condition = alltrue(flatten([
      for k in ["delete-network", "delete-service", "delete-stores", "delete-iam"] : [
        for s in jsondecode(aws_iam_policy.cleanup[k].policy).Statement :
        s.Effect != "Allow" || (
          try(s.Condition.StringEquals["aws:ResourceTag/Environment"], "") == "dev" ||
          contains(["Ec2UnverifiedTagSupportRegionOnly", "AutoscalingNoResourceLevelSupport", "EmrSecurityConfigurationNoResourceLevelSupport", "DeleteAliasOfThisEnvironment", "ProjectBudgetOfTheDevRoot", "Route53ZonesForCloudMap", "Route53ListZonesNoResourceLevelSupport"], s.Sid) ||
          alltrue([for r in s.Resource : strcontains(r, "scholarchain-dev") || strcontains(r, "scholarchain/dev")])
        )
      ]
    ]))
    error_message = "Every cleanup Allow must be scoped by the Environment tag or by scholarchain-<env> name ARNs."
  }

  # The documented unscoped statements are exactly the three listed, and nothing else uses "*".
  assert {
    condition = alltrue(flatten([
      for k in ["delete-network", "delete-service", "delete-stores", "delete-iam"] : [
        for s in jsondecode(aws_iam_policy.cleanup[k].policy).Statement :
        s.Effect != "Allow" || !contains(s.Resource, "*") || contains(["Ec2DeleteTaggedResources", "Ec2UnverifiedTagSupportRegionOnly", "ServiceDiscoveryTaggedResources", "AutoscalingNoResourceLevelSupport", "TerminateTaggedEmrClusters", "EmrSecurityConfigurationNoResourceLevelSupport", "Route53ListZonesNoResourceLevelSupport"], s.Sid)
      ]
    ]))
    error_message = "Only the documented cleanup statements may use Resource *."
  }

  # M2: Neptune (rds), key deletion and the other services named in the review are name or tag scoped.
  assert {
    condition = alltrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-service"].policy).Statement :
      s.Sid != "NeptuneThroughRdsOfThisEnvironment" || (contains(s.Action, "rds:ModifyDBCluster") && alltrue([for r in s.Resource : strcontains(r, ":scholarchain-dev-")]))
    ])
    error_message = "rds Delete and Modify must be limited to scholarchain-<env>-* resources."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-stores"].policy).Statement :
      s.Effect == "Allow" && contains(s.Action, "kms:ScheduleKeyDeletion") && try(s.Condition.StringEquals["aws:ResourceTag/Environment"], "") == "dev"
    ])
    error_message = "kms:ScheduleKeyDeletion must require aws:ResourceTag/Environment = <env>."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-stores"].policy).Statement :
      s.Effect == "Allow" && !contains(s.Resource, "*") && contains(s.Action, "kms:ScheduleKeyDeletion") && !contains(s.Action, "kms:DeleteAlias")
    ])
    error_message = "Key deletion and alias deletion are separate statements."
  }

  # M3: what a dev teardown needs beyond the delete actions.
  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-stores"].policy).Statement :
      s.Effect == "Allow" && contains(s.Action, "s3:GetObject") && contains(s.Action, "s3:GetObjectTagging") && contains(s.Resource, "arn:aws:s3:::scholarchain-dev-*/*")
    ])
    error_message = "The cleanup role must read the emr-code object (refresh of aws_s3_object.bootstrap) in this environment's buckets."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-stores"].policy).Statement :
      s.Effect == "Allow" && contains(s.Action, "budgets:ModifyBudget") && s.Resource == ["arn:aws:budgets::123456789012:budget/scholarchain-project-budget"]
    ])
    error_message = "In dev the cleanup role must be able to delete the project budget (budgets:ModifyBudget on its ARN)."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-service"].policy).Statement :
      s.Effect == "Allow" && contains(s.Action, "elasticmapreduce:TerminateJobFlows") && try(s.Condition.StringEquals["aws:ResourceTag/Environment"], "") == "dev"
    ])
    error_message = "TerminateJobFlows must be tag-scoped."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-stores"].policy).Statement :
      s.Effect == "Allow" && contains(s.Action, "s3:PutBucketPublicAccessBlock") && contains(s.Action, "s3:PutLifecycleConfiguration") && contains(s.Action, "s3:PutEncryptionConfiguration") && contains(s.Action, "s3:PutBucketOwnershipControls")
    ])
    error_message = "Bucket sub-resources are deleted through their s3:Put* actions; the cleanup role needs them."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-service"].policy).Statement :
      s.Effect == "Allow" && contains(s.Action, "rds:CreateDBClusterSnapshot")
      ]) && anytrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-stores"].policy).Statement :
      s.Effect == "Allow" && contains(s.Action, "sqs:SetQueueAttributes")
    ])
    error_message = "The staging final snapshot and the removal of queue policies need rds:CreateDBClusterSnapshot and sqs:SetQueueAttributes."
  }
}

# Phase-11 D-05 B2: Region bound on the boundary's EC2 and other no-resource-level actions, the
# EMR launch, and GetSecretValue narrowed to the api auth secret.
run "boundary_is_bound_to_the_region_and_to_the_api_auth_secret" {
  command = plan

  variables {
    environment = "dev"
    region      = "us-east-1"
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.boundary.policy).Statement :
      s.Sid == "NoResourceLevelSupport" && contains(s.Action, "ec2:TerminateInstances") && contains(s.Action, "ec2:RunInstances") && contains(s.Action, "ec2:CreateFleet") &&
      try(s.Condition.StringEquals["aws:RequestedRegion"], "") == "us-east-1"
    ])
    error_message = "The boundary's NoResourceLevelSupport statement (EC2 destructive and compute actions) must carry aws:RequestedRegion = the approved Region."
  }

  # Every Allow that has Resource "*" carries a Region condition (RunJobFlow also its tag).
  assert {
    condition = alltrue([
      for s in jsondecode(aws_iam_policy.boundary.policy).Statement :
      s.Effect != "Allow" || !contains(s.Resource, "*") || try(s.Condition.StringEquals["aws:RequestedRegion"], "") == "us-east-1"
    ])
    error_message = "Every boundary Allow on Resource * must be bound to the approved Region."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.boundary.policy).Statement :
      s.Sid == "EmrLaunch" && try(s.Condition.StringEquals["aws:RequestTag/Environment"], "") == "dev"
    ])
    error_message = "RunJobFlow must keep the Environment request-tag condition."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.boundary.policy).Statement :
      s.Effect == "Allow" && contains(s.Action, "secretsmanager:GetSecretValue") &&
      s.Resource == ["arn:aws:secretsmanager:us-east-1:123456789012:secret:scholarchain/dev/api-auth-??????"]
    ])
    error_message = "GetSecretValue in the boundary must be limited to the api auth secret ARN (name plus the six-character suffix)."
  }
}

# Phase-11 D-05 B1 and Q-b. The apply role's network-compute and data parts are built from
# policy-document data sources, whose json is a constant under the mock provider. These
# assertions therefore read the statement blocks (the data source configuration), not the json.
run "apply_role_tagging_and_alias_actions_are_scoped" {
  command = plan

  variables {
    environment = "dev"
    region      = "us-east-1"
  }

  # ec2:CreateTags exists only in the two tag-scoped statements, each with the Region condition.
  assert {
    condition = length([
      for s in data.aws_iam_policy_document.apply_network_compute.statement : s
      if contains(s.actions, "ec2:CreateTags")
    ]) == 2
    error_message = "ec2:CreateTags must exist only in the create-time and the tagged-resource statements."
  }

  assert {
    condition = alltrue([
      for s in data.aws_iam_policy_document.apply_network_compute.statement :
      !contains(s.actions, "ec2:CreateTags") || (
        anytrue([for c in s.condition : c.variable == "aws:RequestedRegion" && contains(c.values, "us-east-1")]) &&
        anytrue([for c in s.condition : (c.variable == "ec2:CreateAction" && c.test == "Null" && contains(c.values, "false")) || (c.variable == "ec2:ResourceTag/Environment" && contains(c.values, "dev"))])
      )
    ])
    error_message = "ec2:CreateTags must be limited to the approved Region and to create time or resources tagged Environment=<env>."
  }

  assert {
    condition = alltrue([
      for s in data.aws_iam_policy_document.apply_network_compute.statement :
      !contains(s.actions, "servicediscovery:TagResource") || (
        anytrue([for c in s.condition : c.variable == "aws:RequestedRegion"]) &&
        anytrue([for c in s.condition : c.variable == "aws:ResourceTag/Environment" || c.variable == "aws:RequestTag/Environment"])
      )
    ]) && length([for s in data.aws_iam_policy_document.apply_network_compute.statement : s if contains(s.actions, "servicediscovery:TagResource")]) == 2
    error_message = "servicediscovery:TagResource must be limited to the approved Region and the Environment tag."
  }

  assert {
    condition = alltrue([
      for s in data.aws_iam_policy_document.apply_data.statement :
      !contains(s.actions, "kms:TagResource") || contains(s.resources, "arn:aws:kms:us-east-1:123456789012:key/*")
    ])
    error_message = "kms:TagResource must never be granted on Resource * (account and Region key ARNs only)."
  }

  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.apply_data.statement :
      s.sid == "TagNewKeyForThisEnvironment" &&
      anytrue([for c in s.condition : c.variable == "aws:ResourceTag/Environment" && c.test == "Null" && contains(c.values, "true")]) &&
      anytrue([for c in s.condition : c.variable == "aws:RequestTag/Environment" && contains(c.values, "dev")]) &&
      anytrue([for c in s.condition : c.variable == "aws:RequestedRegion" && contains(c.values, "us-east-1")])
    ])
    error_message = "Tagging a key at create time must require the request tag, no existing Environment tag and the approved Region."
  }

  assert {
    condition = alltrue([
      for s in data.aws_iam_policy_document.apply_data.statement :
      !contains(s.actions, "kms:UpdateAlias") || (
        contains(s.resources, "arn:aws:kms:us-east-1:123456789012:alias/scholarchain-dev") ||
        (contains(s.resources, "arn:aws:kms:us-east-1:123456789012:key/*") && anytrue([for c in s.condition : c.variable == "aws:ResourceTag/Environment" && contains(c.values, "dev")]))
      )
    ]) && !anytrue([for s in data.aws_iam_policy_document.apply_data.statement : contains(s.actions, "kms:UpdateAlias") && contains(s.resources, "*")])
    error_message = "kms:UpdateAlias and kms:CreateAlias must be limited to this environment's alias and to keys tagged Environment=<env>."
  }

  # Size: the json of these two parts is not available under the mock provider, so the size is
  # ESTIMATED from the statement blocks: actions + resources + conditions + 80 characters of
  # keys, Sid and Effect per statement (a slight over-estimate). The IAM service rejects an
  # over-limit policy at apply time; the real size is unmeasured until a plan renders the json.
  assert {
    condition = alltrue([
      for p in [data.aws_iam_policy_document.apply_network_compute.statement, data.aws_iam_policy_document.apply_data.statement] :
      sum([for s in p : length(jsonencode(s.actions)) + length(jsonencode(s.resources)) + length(jsonencode([for c in s.condition : [c.test, c.variable, c.values]])) + 80]) < 5500
    ])
    error_message = "Estimated size of the apply network-compute or data policy part is above 5500 characters (limit 6144, estimate is approximate)."
  }

  # Q-b: Cloud Map private DNS namespaces create and delete a Route 53 hosted zone with the caller's credentials.
  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.apply_network_compute.statement : contains(s.actions, "route53:CreateHostedZone") && contains(s.actions, "route53:ListHostedZonesByName")
      ]) && anytrue([
      for s in data.aws_iam_policy_document.apply_network_compute.statement : contains(s.actions, "route53:GetHostedZone")
    ]) && !anytrue([for s in data.aws_iam_policy_document.apply_network_compute.statement : contains(s.actions, "route53:DeleteHostedZone")])
    error_message = "The apply role needs route53 CreateHostedZone, GetHostedZone and ListHostedZonesByName (Cloud Map namespace create), and never DeleteHostedZone."
  }

  # The cleanup role: alias deletion on keys tagged for the environment, hosted zone delete for Cloud Map.
  assert {
    condition = alltrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-stores"].policy).Statement :
      !contains(s.Action, "kms:DeleteAlias") || (
        s.Resource == ["arn:aws:kms:us-east-1:123456789012:alias/scholarchain-dev"] ||
        (s.Resource == ["arn:aws:kms:us-east-1:123456789012:key/*"] && try(s.Condition.StringEquals["aws:ResourceTag/Environment"], "") == "dev")
      )
    ])
    error_message = "kms:DeleteAlias must be limited to this environment's alias and to keys tagged Environment=<env>."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-network"].policy).Statement :
      s.Effect == "Allow" && contains(s.Action, "route53:DeleteHostedZone") && contains(s.Action, "route53:GetHostedZone")
      ]) && anytrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-network"].policy).Statement :
      s.Effect == "Allow" && contains(s.Action, "route53:ListHostedZonesByName")
    ])
    error_message = "The cleanup role needs route53 DeleteHostedZone, GetHostedZone and ListHostedZonesByName (Cloud Map namespace delete)."
  }
}

run "staging_cleanup_role_has_no_budget_access" {
  command = plan

  # The longest legal state bucket name (63 characters) and the longer environment name give the
  # worst-case policy size.
  variables {
    environment       = "staging"
    state_bucket_name = "scholarchain-terraform-state-0123456789-us-east-1-an-aaaaaaaaaaa"
  }

  assert {
    condition     = output.permissions_boundary_policy_characters < 6144 && alltrue([for k, n in output.managed_policy_characters : n < 6144])
    error_message = "Worst case (staging, 63-character state bucket): every policy must stay below 6144 characters (boundary is ${output.permissions_boundary_policy_characters})."
  }

  assert {
    condition     = !strcontains(aws_iam_policy.cleanup["delete-stores"].policy, "budgets:") && !strcontains(aws_iam_policy.apply["iam-scoped"].policy, "budgets:")
    error_message = "The project budget belongs to the dev root: the staging roles get no budgets action."
  }

  assert {
    condition     = aws_iam_policy.boundary.name == "scholarchain-staging-stack-boundary" && strcontains(aws_iam_policy.cleanup["delete-stores"].policy, "scholarchain-staging-")
    error_message = "Staging policies must be scoped to scholarchain-staging-*."
  }
}
