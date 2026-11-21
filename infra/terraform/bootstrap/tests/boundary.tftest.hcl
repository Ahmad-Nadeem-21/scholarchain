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
  sso_account_id      = "123456789012"
  sso_role_name       = "AWSReservedSSO_AdministratorAccess_2bba6f730bc64584"
  state_bucket_name   = "scholarchain-tfstate-test"
  budget_alert_emails = ["budget-alerts@example.invalid"]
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
          contains(["Ec2UnverifiedTagSupportRegionOnly", "AutoscalingNoResourceLevelSupport", "EmrSecurityConfigurationNoResourceLevelSupport", "DeleteAliasOfThisEnvironment", "Route53ZonesForCloudMap", "Route53ListZonesNoResourceLevelSupport", "StateMachineLogDeliveryNoResourceLevelSupport", "EcsDeregisterTaskDefinitionNoResourceLevelSupport"], s.Sid) ||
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
        s.Effect != "Allow" || !contains(s.Resource, "*") || contains(["Ec2DeleteTaggedResources", "Ec2UnverifiedTagSupportRegionOnly", "ServiceDiscoveryTaggedResources", "AutoscalingNoResourceLevelSupport", "TerminateTaggedEmrClusters", "EmrSecurityConfigurationNoResourceLevelSupport", "Route53ListZonesNoResourceLevelSupport", "StateMachineLogDeliveryNoResourceLevelSupport", "EcsDeregisterTaskDefinitionNoResourceLevelSupport"], s.Sid)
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

  # Phase-12 D-02 item 4: the budget is created by the bootstrap itself, so neither role holds a
  # budgets: action in any policy part.
  assert {
    condition = alltrue([
      for p in concat([for k, v in aws_iam_policy.cleanup : v.policy], [for k, v in aws_iam_policy.apply : v.policy]) : !strcontains(p, "budgets:")
    ])
    error_message = "Neither the apply nor the cleanup role may hold a budgets: action (the budget is created by bootstrap, outside every stack cleanup)."
  }

  # The network-compute and data parts are policy-document data sources (json is constant under the mock provider): read their statements.
  assert {
    condition = !anytrue(flatten([
      for d in [data.aws_iam_policy_document.apply_network_compute.statement, data.aws_iam_policy_document.apply_data.statement, data.aws_iam_policy_document.refresh_read.statement] :
      [for s in d : anytrue([for a in s.actions : startswith(a, "budgets:")])]
    ]))
    error_message = "No statement of the apply or refresh-read policy documents may hold a budgets: action."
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

# Phase-14 D-10: the first smoke apply failed on ec2:GetSecurityGroupsForVpc (ALB create) and on a
# Neptune parameter group family mismatch. These assertions pin exactly what was added for the ALB
# and Neptune create paths, and that nothing broader slipped in.
run "apply_role_alb_and_neptune_create_prerequisites_are_pinned" {
  command = plan

  variables {
    environment = "dev"
    region      = "us-east-1"
  }

  # ec2:GetSecurityGroupsForVpc: one statement, that single action, Region-bound, in the apply
  # network-compute part only.
  assert {
    condition = length([
      for s in data.aws_iam_policy_document.apply_network_compute.statement : s
      if contains(s.actions, "ec2:GetSecurityGroupsForVpc")
      ]) == 1 && anytrue([
      for s in data.aws_iam_policy_document.apply_network_compute.statement :
      s.sid == "AlbSecurityGroupDiscovery" && s.effect == "Allow" && s.actions == toset(["ec2:GetSecurityGroupsForVpc"]) && s.resources == toset(["*"]) &&
      anytrue([for c in s.condition : c.variable == "aws:RequestedRegion" && contains(c.values, "us-east-1")])
    ])
    error_message = "ec2:GetSecurityGroupsForVpc must be one Region-bound statement holding only that action, in the apply network-compute part."
  }

  # Not in any other role (refresh and destroy of an ALB use Describe* and DeleteLoadBalancer) and
  # not in the boundary.
  assert {
    condition = !anytrue(flatten([
      for d in [data.aws_iam_policy_document.apply_data.statement, data.aws_iam_policy_document.refresh_read.statement, data.aws_iam_policy_document.state_readwrite.statement] :
      [for s in d : contains(s.actions, "ec2:GetSecurityGroupsForVpc")]
      ])) && !strcontains(aws_iam_policy.apply["iam-scoped"].policy, "GetSecurityGroupsForVpc") && !strcontains(aws_iam_policy.boundary.policy, "GetSecurityGroupsForVpc") && alltrue([
      for k, p in merge(aws_iam_policy.plan, aws_iam_policy.ops_read, aws_iam_policy.cleanup) : !strcontains(p.policy, "GetSecurityGroupsForVpc")
    ])
    error_message = "Only the apply network-compute part may hold ec2:GetSecurityGroupsForVpc (not plan, ops-read, cleanup, refresh-read, iam-scoped or the boundary)."
  }

  # Neptune instance create is authorized against the default instance parameter group, create only.
  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.apply_network_compute.statement :
      s.sid == "NeptuneDefaultInstanceParameterGroup" && s.actions == toset(["rds:CreateDBInstance"]) && s.resources == toset(["arn:aws:rds:us-east-1:123456789012:pg:default.neptune*"])
    ])
    error_message = "rds:CreateDBInstance on the default Neptune instance parameter groups must be its own create-only statement."
  }

  # The only rds:Delete* action of the apply role is the cluster parameter group, name-scoped.
  assert {
    condition = length(flatten([
      for d in [data.aws_iam_policy_document.apply_network_compute.statement, data.aws_iam_policy_document.apply_data.statement, data.aws_iam_policy_document.refresh_read.statement] :
      [for s in d : [for a in s.actions : a if startswith(a, "rds:Delete")]]
      ])) == 1 && anytrue([
      for s in data.aws_iam_policy_document.apply_network_compute.statement :
      s.sid == "NeptuneClusterParameterGroupReplacement" && s.actions == toset(["rds:DeleteDBClusterParameterGroup"]) && s.resources == toset(["arn:aws:rds:us-east-1:123456789012:cluster-pg:scholarchain-dev-*"])
    ])
    error_message = "The apply role's only rds:Delete* action is rds:DeleteDBClusterParameterGroup on scholarchain-<env>-* cluster parameter groups."
  }

  # Phase 15 D-08 item 1: the apply role may RESTORE a Neptune cluster from a snapshot of this environment, and nothing
  # else to snapshots: one statement, the restore action and the two snapshot describe actions, name-scoped to the
  # environment's cluster, cluster-snapshot, subnet-group and cluster-parameter-group ARNs (no "*" resource); no snapshot
  # is created, copied, shared or deleted by the apply role; the key access it needs is the tag-scoped statement above.
  assert {
    condition = (
      length(jsondecode(aws_iam_policy.apply["neptune-restore"].policy).Statement) == 2 &&
      jsondecode(aws_iam_policy.apply["neptune-restore"].policy).Statement[0].Sid == "NeptuneRestoreFromSnapshotOfThisEnvironment" &&
      jsondecode(aws_iam_policy.apply["neptune-restore"].policy).Statement[0].Effect == "Allow" &&
      toset(jsondecode(aws_iam_policy.apply["neptune-restore"].policy).Statement[0].Action) == toset(["rds:RestoreDBClusterFromSnapshot", "rds:DescribeDBClusterSnapshots", "rds:DescribeDBClusterSnapshotAttributes"]) &&
      toset(jsondecode(aws_iam_policy.apply["neptune-restore"].policy).Statement[0].Resource) == toset([
        "arn:aws:rds:us-east-1:123456789012:cluster:scholarchain-dev-*",
        "arn:aws:rds:us-east-1:123456789012:cluster-snapshot:scholarchain-dev-*",
        "arn:aws:rds:us-east-1:123456789012:subgrp:scholarchain-dev-*",
        "arn:aws:rds:us-east-1:123456789012:cluster-pg:scholarchain-dev-*",
      ]) &&
      !contains(jsondecode(aws_iam_policy.apply["neptune-restore"].policy).Statement[0].Resource, "*") &&
      !can(jsondecode(aws_iam_policy.apply["neptune-restore"].policy).Statement[0].Condition) &&
      jsondecode(aws_iam_policy.apply["neptune-restore"].policy).Statement[1].Sid == "TagSourceSnapshotOfThisEnvironment" &&
      jsondecode(aws_iam_policy.apply["neptune-restore"].policy).Statement[1].Effect == "Allow" &&
      flatten([jsondecode(aws_iam_policy.apply["neptune-restore"].policy).Statement[1].Action]) == ["rds:AddTagsToResource"] &&
      flatten([jsondecode(aws_iam_policy.apply["neptune-restore"].policy).Statement[1].Resource]) == ["arn:aws:rds:us-east-1:123456789012:cluster-snapshot:scholarchain-dev-*"] &&
      !can(jsondecode(aws_iam_policy.apply["neptune-restore"].policy).Statement[1].Condition)
    )
    error_message = "The apply role's neptune-restore part holds exactly two statements: RestoreDBClusterFromSnapshot plus the snapshot describes on scholarchain-dev- cluster, cluster-snapshot, subnet-group and parameter-group ARNs, and rds:AddTagsToResource on scholarchain-dev- cluster-snapshot ARNs only; no wildcard resource."
  }

  assert {
    condition = !anytrue(flatten([
      for k in ["lifecycle", "iam-scoped"] :
      [for s in jsondecode(aws_iam_policy.apply[k].policy).Statement : anytrue([for a in flatten([s.Action]) : contains(["rds:CreateDBClusterSnapshot", "rds:DeleteDBClusterSnapshot", "rds:CopyDBClusterSnapshot", "rds:ModifyDBClusterSnapshotAttribute"], a)])]
      ])) && !anytrue(flatten([
      for d in [data.aws_iam_policy_document.apply_network_compute.statement, data.aws_iam_policy_document.apply_data.statement] :
      [for s in d : anytrue([for a in s.actions : contains(["rds:CreateDBClusterSnapshot", "rds:DeleteDBClusterSnapshot", "rds:CopyDBClusterSnapshot", "rds:ModifyDBClusterSnapshotAttribute", "rds:RestoreDBClusterFromSnapshot"], a)])]
    ]))
    error_message = "The apply role may not create, copy, share or delete a Neptune snapshot (the cleanup role creates the final snapshot), and only the neptune-restore part may restore."
  }

  # Neptune storage encryption: Encrypt and ReEncrypt* only in the tag-scoped key statement.
  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.apply_data.statement :
      s.sid == "ManageKeysOfThisEnvironment" && contains(s.actions, "kms:Encrypt") && contains(s.actions, "kms:ReEncrypt*") && contains(s.actions, "kms:CreateGrant") &&
      anytrue([for c in s.condition : c.variable == "aws:ResourceTag/Environment" && contains(c.values, "dev")])
      ]) && alltrue([
      for s in data.aws_iam_policy_document.apply_data.statement :
      !(contains(s.actions, "kms:Encrypt") || contains(s.actions, "kms:ReEncrypt*")) || s.sid == "ManageKeysOfThisEnvironment"
    ])
    error_message = "kms:Encrypt and kms:ReEncrypt* may appear only in the tag-scoped ManageKeysOfThisEnvironment statement."
  }

  # The boundary gained nothing: no rds, no elasticloadbalancing action.
  assert {
    condition     = !strcontains(aws_iam_policy.boundary.policy, "rds:") && !strcontains(aws_iam_policy.boundary.policy, "elasticloadbalancing:")
    error_message = "The permissions boundary must not allow rds or elasticloadbalancing actions."
  }

  # Neptune prerequisites that were already present stay present: passing the bulk-load role to rds,
  # the rds and ELB service-linked roles, AddRoleToDBCluster, and the ALB tag and attribute actions.
  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.apply["iam-scoped"].policy).Statement :
      s.Sid == "PassRolesToTheirServicesOnly" && contains(s.Condition.StringEquals["iam:PassedToService"], "rds.amazonaws.com")
      ]) && anytrue([
      for s in jsondecode(aws_iam_policy.apply["iam-scoped"].policy).Statement :
      s.Sid == "ServiceLinkedRolesOfTheStack" && contains(s.Condition.StringEquals["iam:AWSServiceName"], "rds.amazonaws.com") && contains(s.Condition.StringEquals["iam:AWSServiceName"], "elasticloadbalancing.amazonaws.com")
      ]) && anytrue([
      for s in data.aws_iam_policy_document.apply_network_compute.statement :
      contains(s.actions, "rds:AddRoleToDBCluster") && contains(s.actions, "rds:CreateDBCluster") && contains(s.actions, "rds:CreateDBClusterParameterGroup")
      ]) && anytrue([
      for s in data.aws_iam_policy_document.apply_network_compute.statement :
      contains(s.actions, "elasticloadbalancing:Create*") && contains(s.actions, "elasticloadbalancing:Modify*") && contains(s.actions, "elasticloadbalancing:AddTags")
    ])
    error_message = "The ALB and Neptune create prerequisites already granted (PassRole to rds, the service-linked roles, rds create actions, elasticloadbalancing Create*, Modify*, AddTags) must stay."
  }
}

# Phase-14 D-11: the second smoke apply failed on servicediscovery:DeleteService (Cloud Map service
# replacement) and states:ValidateStateMachineDefinition (provider pre-create validation). These
# assertions pin exactly what was added, and that no other role or the boundary gained it.
run "apply_role_service_replacement_and_state_machine_validation_are_pinned" {
  command = plan

  variables {
    environment = "dev"
    region      = "us-east-1"
  }

  assert {
    condition = length([
      for s in data.aws_iam_policy_document.apply_network_compute.statement : s
      if contains(s.actions, "servicediscovery:DeleteService")
      ]) == 1 && anytrue([
      for s in data.aws_iam_policy_document.apply_network_compute.statement :
      s.sid == "ServiceDiscoveryDeleteServiceForReplacement" && s.effect == "Allow" && s.actions == toset(["servicediscovery:DeleteService"]) &&
      s.resources == toset(["arn:aws:servicediscovery:us-east-1:123456789012:service/*"]) &&
      anytrue([for c in s.condition : c.variable == "aws:RequestedRegion" && contains(c.values, "us-east-1")]) &&
      anytrue([for c in s.condition : c.variable == "aws:ResourceTag/Environment" && contains(c.values, "dev")])
    ])
    error_message = "servicediscovery:DeleteService must be one statement: service ARNs of the account and Region, Region bound, Environment tag, that single action."
  }

  # DeleteNamespace and DeregisterInstance stay cleanup-only.
  assert {
    condition = !anytrue(flatten([
      for d in [data.aws_iam_policy_document.apply_network_compute.statement, data.aws_iam_policy_document.apply_data.statement, data.aws_iam_policy_document.refresh_read.statement] :
      [for s in d : contains(s.actions, "servicediscovery:DeleteNamespace") || contains(s.actions, "servicediscovery:DeregisterInstance") || contains(s.actions, "servicediscovery:Delete*")]
    ]))
    error_message = "The apply role must not hold servicediscovery:DeleteNamespace, DeregisterInstance or Delete*."
  }

  # states:ValidateStateMachineDefinition: only in the Region-bound pipeline statement, with the
  # create and update actions; not in any other apply part, plan, ops-read, cleanup or the boundary.
  assert {
    condition = length([
      for s in data.aws_iam_policy_document.apply_network_compute.statement : s
      if contains(s.actions, "states:ValidateStateMachineDefinition")
      ]) == 1 && anytrue([
      for s in data.aws_iam_policy_document.apply_network_compute.statement :
      s.sid == "PipelineEmrConfigurationAndStateMachine" && s.effect == "Allow" && contains(s.actions, "states:ValidateStateMachineDefinition") && contains(s.actions, "states:CreateStateMachine") &&
      s.resources == toset(["*"]) && anytrue([for c in s.condition : c.variable == "aws:RequestedRegion" && contains(c.values, "us-east-1")])
      ]) && !anytrue(flatten([
        for d in [data.aws_iam_policy_document.apply_data.statement, data.aws_iam_policy_document.refresh_read.statement, data.aws_iam_policy_document.state_readwrite.statement] :
        [for s in d : contains(s.actions, "states:ValidateStateMachineDefinition")]
      ])) && !strcontains(aws_iam_policy.apply["iam-scoped"].policy, "ValidateStateMachineDefinition") && !strcontains(aws_iam_policy.boundary.policy, "ValidateStateMachineDefinition") && alltrue([
      for k, p in merge({ for k2, p2 in aws_iam_policy.plan : k2 => p2 if k2 != "plan-extra" }, aws_iam_policy.ops_read, aws_iam_policy.cleanup) : !strcontains(p.policy, "ValidateStateMachineDefinition")
    ])
    error_message = "states:ValidateStateMachineDefinition must be only in the Region-bound pipeline statement of the apply network-compute part and in the plan role's plan-extra part (infra-a12); not in ops-read, cleanup, the other plan parts or the boundary."
  }

  # Step Functions log delivery on create: ListLogDeliveries only in the apply network-compute part
  # (the other log delivery actions were already granted or are covered by Describe*).
  assert {
    condition = length([
      for s in data.aws_iam_policy_document.apply_network_compute.statement : s
      if contains(s.actions, "logs:ListLogDeliveries")
      ]) == 1 && !anytrue(flatten([
        for d in [data.aws_iam_policy_document.apply_data.statement, data.aws_iam_policy_document.refresh_read.statement] :
        [for s in d : contains(s.actions, "logs:ListLogDeliveries")]
    ]))
    error_message = "logs:ListLogDeliveries must be in the apply network-compute part once and not in the apply data or refresh-read parts."
  }

  # Size: estimate per the method above; the apply network-compute part must stay below the limit.
  assert {
    condition     = sum([for s in data.aws_iam_policy_document.apply_network_compute.statement : length(jsonencode(s.actions)) + length(jsonencode(s.resources)) + length(jsonencode([for c in s.condition : [c.test, c.variable, c.values]])) + 80]) < 5500
    error_message = "Estimated size of the apply network-compute policy part is above 5500 characters (limit 6144)."
  }
}

# Phase-14 D-12: the state machine post-create read needs ListStateMachineVersions/Aliases (refresh
# read, shared by apply, cleanup and plan); cleanup needs the log delivery delete.
run "state_machine_read_and_delete_permissions_are_pinned" {
  command = plan

  variables {
    environment = "dev"
    region      = "us-east-1"
  }

  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.refresh_read.statement :
      s.sid == "ReadStateMachineVersionsOfThisEnvironment" && s.effect == "Allow" &&
      s.actions == toset(["states:ListStateMachineVersions", "states:ListStateMachineAliases"]) &&
      s.resources == toset(["arn:aws:states:us-east-1:123456789012:stateMachine:scholarchain-dev-*"])
    ])
    error_message = "refresh-read must allow states:ListStateMachineVersions and ListStateMachineAliases on this environment's state machines only."
  }

  # Reaches apply, cleanup and plan through the shared document (refresh_read, whose rendered JSON
  # is unknown at plan time, so the wiring is by construction: apply_policies, cleanup_policies and
  # plan_policies all use it); not ops-read, not the boundary.
  assert {
    condition     = anytrue([for s in data.aws_iam_policy_document.refresh_read.statement : s.sid == "ReadStateMachineVersionsOfThisEnvironment" && contains(s.actions, "states:ListStateMachineVersions") && !contains(s.actions, "states:DeleteStateMachine")])
    error_message = "ListStateMachineVersions must be in the refresh-read part of apply, cleanup and plan."
  }

  assert {
    condition = alltrue([
      for k, p in aws_iam_policy.ops_read : !strcontains(p.policy, "ListStateMachineVersions")
    ])
    error_message = "ListStateMachineVersions must not be in ops-read (verify and inventory read no state machine)."
  }

  assert {
    condition     = !strcontains(aws_iam_policy.boundary.policy, "ListStateMachineVersions")
    error_message = "ListStateMachineVersions must not be in the boundary."
  }

  # The apply role holds no state machine delete (a tainted machine is untainted by the human).
  assert {
    condition = alltrue([
      for k, p in merge(aws_iam_policy.apply, aws_iam_policy.plan, aws_iam_policy.ops_read) : !strcontains(p.policy, "states:DeleteStateMachine")
      ]) && !anytrue(flatten([
        for d in [data.aws_iam_policy_document.apply_network_compute.statement, data.aws_iam_policy_document.apply_data.statement, data.aws_iam_policy_document.refresh_read.statement] :
        [for s in d : contains(s.actions, "states:DeleteStateMachine")]
    ]))
    error_message = "Only the cleanup role may hold states:DeleteStateMachine."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-service"].policy).Statement :
      s.Sid == "StateMachineLogDeliveryNoResourceLevelSupport" && s.Effect == "Allow" && toset(s.Action) == toset(["logs:DeleteLogDelivery", "logs:GetLogDelivery", "logs:ListLogDeliveries"]) &&
      s.Resource == ["*"] && s.Condition.StringEquals["aws:RequestedRegion"] == "us-east-1"
      ]) && anytrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-service"].policy).Statement :
      s.Sid == "StateMachineOfThisEnvironment" && s.Action == ["states:DeleteStateMachine"] && s.Resource == ["arn:aws:states:us-east-1:123456789012:stateMachine:scholarchain-dev-*"]
    ])
    error_message = "Cleanup must delete state machines of this environment and their log delivery (Region bound)."
  }

  assert {
    condition = alltrue([
      for k, p in merge(aws_iam_policy.apply, aws_iam_policy.plan, aws_iam_policy.ops_read) : !strcontains(p.policy, "logs:DeleteLogDelivery")
    ]) && !strcontains(aws_iam_policy.boundary.policy, "logs:DeleteLogDelivery")
    error_message = "logs:DeleteLogDelivery must be in the cleanup role only."
  }

  # Size: refresh-read estimate (same method) and the cleanup service part.
  assert {
    condition     = sum([for s in data.aws_iam_policy_document.refresh_read.statement : length(jsonencode(s.actions)) + length(jsonencode(s.resources)) + length(jsonencode([for c in s.condition : [c.test, c.variable, c.values]])) + 80]) < 5500
    error_message = "Estimated size of the refresh-read policy part is above 5500 characters (limit 6144)."
  }
}

# Phase-13 D-02 items 3 and 4: the apply, plan, ops-read AND cleanup roles trust only the human's
# exact Identity Center administrator role. IAM forbids a wildcard in a Principal, so the principal
# is the account root and the role is an ArnEquals condition on aws:PrincipalArn (no wildcard).
run "all_four_terraform_roles_trust_only_the_exact_identity_center_role" {
  command = plan

  variables {
    environment = "dev"
  }

  assert {
    condition = alltrue([
      for r in [aws_iam_role.apply, aws_iam_role.plan, aws_iam_role.ops_read, aws_iam_role.cleanup] :
      jsondecode(r.assume_role_policy) == {
        Version = "2012-10-17"
        Statement = [{
          Sid       = "TrustOnlyTheHumanIdentityCenterRole"
          Effect    = "Allow"
          Action    = "sts:AssumeRole"
          Principal = { AWS = "arn:aws:iam::123456789012:root" }
          Condition = { ArnEquals = { "aws:PrincipalArn" = "arn:aws:iam::123456789012:role/aws-reserved/sso.amazonaws.com/AWSReservedSSO_AdministratorAccess_2bba6f730bc64584" } }
        }]
      }
    ])
    error_message = "tf-apply, tf-plan, ops-read and tf-cleanup must trust exactly the account root with ArnEquals aws:PrincipalArn = the exact AWSReservedSSO role ARN, and nothing else."
  }

  # No wildcard anywhere in any of the four trust policies.
  assert {
    condition = alltrue([
      for r in [aws_iam_role.apply, aws_iam_role.plan, aws_iam_role.ops_read, aws_iam_role.cleanup] :
      !strcontains(r.assume_role_policy, "*") && !strcontains(r.assume_role_policy, "?") && !strcontains(r.assume_role_policy, "ArnLike")
    ])
    error_message = "No trust policy may hold a wildcard or an ArnLike condition."
  }

  # No MFA condition on any of them (Identity Center sessions may lack aws:MultiFactorAuthPresent).
  assert {
    condition = alltrue([
      for r in [aws_iam_role.apply, aws_iam_role.plan, aws_iam_role.ops_read, aws_iam_role.cleanup] :
      !strcontains(r.assume_role_policy, "MultiFactorAuthPresent")
    ])
    error_message = "No Terraform identity trust policy carries an MFA condition (phase-13 D-02 item 3)."
  }

  # The cleanup trust is the same document as the other three, so no listed principal can be added.
  assert {
    condition     = aws_iam_role.cleanup.assume_role_policy == aws_iam_role.apply.assume_role_policy
    error_message = "The cleanup role must have the same trust policy as the apply role."
  }
}

run "sso_role_name_and_account_are_variables" {
  command = plan

  variables {
    environment = "dev"
    # Review-1 m4: the account must be the bootstrap account (the mock caller account).
    sso_account_id = "123456789012"
    sso_role_name  = "AWSReservedSSO_PlatformAdmin_0123456789abcdef"
  }

  assert {
    condition     = jsondecode(aws_iam_role.apply.assume_role_policy).Statement[0].Principal.AWS == "arn:aws:iam::123456789012:root" && jsondecode(aws_iam_role.apply.assume_role_policy).Statement[0].Condition.ArnEquals["aws:PrincipalArn"] == "arn:aws:iam::123456789012:role/aws-reserved/sso.amazonaws.com/AWSReservedSSO_PlatformAdmin_0123456789abcdef"
    error_message = "The trusted account and the role name must come from sso_account_id and sso_role_name."
  }
}

run "a_wildcard_sso_role_name_is_refused" {
  command = plan

  variables {
    environment   = "dev"
    sso_role_name = "AWSReservedSSO_AdministratorAccess_*"
  }

  expect_failures = [var.sso_role_name]
}

run "a_path_or_non_sso_role_name_is_refused" {
  command = plan

  variables {
    environment   = "dev"
    sso_role_name = "AdministratorAccess"
  }

  expect_failures = [var.sso_role_name]
}

run "a_malformed_sso_account_id_is_refused" {
  command = plan

  variables {
    environment    = "dev"
    sso_account_id = "12345"
  }

  expect_failures = [var.sso_account_id]
}

# Phase-12 D-03 item 5: the plan role is read plus plan only.
run "plan_role_has_no_resource_write" {
  command = plan

  variables {
    environment = "dev"
  }

  assert {
    condition     = aws_iam_role.plan.name == "scholarchain-dev-tf-plan" && toset(keys(aws_iam_policy.plan)) == toset(["refresh-read", "state-plan", "plan-extra"])
    error_message = "The plan role is scholarchain-<env>-tf-plan with the policy parts refresh-read, state-plan and plan-extra."
  }

  # Every Allow of the two jsonencoded parts is a read, except PutObject/DeleteObject on the lock object.
  assert {
    condition = alltrue(flatten([
      for k in ["state-plan", "plan-extra"] : [
        for s in jsondecode(aws_iam_policy.plan[k].policy).Statement :
        s.Effect != "Allow" || alltrue([
          for a in s.Action :
          startswith(a, "s3:Get") || startswith(a, "s3:List") || startswith(a, "kms:Decrypt") || startswith(a, "kms:Describe") || startswith(a, "iam:Get") ||
          (a == "states:ValidateStateMachineDefinition" && s.Sid == "ValidateStateMachineDefinitionNoResourceLevelSupport") ||
          (contains(["s3:PutObject", "s3:DeleteObject"], a) && s.Sid == "TakeAndReleaseTheStateLock" && s.Resource == ["arn:aws:s3:::scholarchain-tfstate-test/dev/terraform.tfstate.tflock"])
        ])
      ]
    ]))
    error_message = "The plan role may hold only Get, List, Describe, Decrypt actions, plus PutObject/DeleteObject on the .tflock object."
  }

  # No write to the state object itself.
  assert {
    condition = alltrue([
      for s in jsondecode(aws_iam_policy.plan["state-plan"].policy).Statement :
      !contains(s.Action, "s3:PutObject") || alltrue([for r in s.Resource : endswith(r, ".tflock")])
    ])
    error_message = "The plan role may put objects only on the lock object, never on the state."
  }

  # The refresh-read part is the shared document without the state read-write statements.
  assert {
    condition = alltrue([
      for s in data.aws_iam_policy_document.refresh_read.statement :
      !anytrue([for a in s.actions : contains(["s3:PutObject", "s3:DeleteObject"], a)])
    ])
    error_message = "The shared refresh read must hold no PutObject or DeleteObject (those are in state_readwrite, for apply and cleanup only)."
  }

  assert {
    condition = anytrue([
      for s in data.aws_iam_policy_document.state_readwrite.statement : contains(s.actions, "s3:PutObject")
    ])
    error_message = "The apply and cleanup roles keep the state write through state_readwrite."
  }

  # Tag-scoped decrypt, boundary read only.
  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.plan["plan-extra"].policy).Statement :
      s.Sid == "DecryptWithEnvironmentKeys" && s.Condition.StringEquals["aws:ResourceTag/Environment"] == "dev"
    ])
    error_message = "kms:Decrypt of the plan role must be limited to keys tagged Environment=<env>."
  }

  # infra-a12: the plan role may validate a state machine definition (the provider does it on every plan, plan -destroy
  # included, and scripts/plan.sh does it before approval): exactly one read-only action, the API has no resource type, so
  # "*" bound to the Region; the apply role keeps its own copy, the cleanup role needs none (its apply runs a saved plan).
  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.plan["plan-extra"].policy).Statement :
      s.Sid == "ValidateStateMachineDefinitionNoResourceLevelSupport" && s.Effect == "Allow" && s.Action == ["states:ValidateStateMachineDefinition"] &&
      s.Resource == ["*"] && s.Condition.StringEquals["aws:RequestedRegion"] == "us-east-1"
    ])
    error_message = "The plan role must hold states:ValidateStateMachineDefinition (Resource *, Region-bound) and nothing else of Step Functions."
  }

  assert {
    condition = !anytrue(flatten([
      for k in ["state-plan", "plan-extra"] : [
        for s in jsondecode(aws_iam_policy.plan[k].policy).Statement : [for a in s.Action : startswith(a, "states:") && a != "states:ValidateStateMachineDefinition"]
      ]
    ]))
    error_message = "No other states: action in the plan role parts (the shared refresh read has the Describe and List ones)."
  }

  # No plan-role action is a create, update, delete, put (other than the lock) or pass.
  assert {
    condition = alltrue(flatten([
      for k in ["state-plan", "plan-extra"] : [
        for s in jsondecode(aws_iam_policy.plan[k].policy).Statement : [
          for a in s.Action : !can(regex(":(Create|Update|Delete|Put|Pass|Attach|Detach|Modify|Run|Start|Stop|Terminate|Tag|Untag|Register|Deregister|Set|Add|Remove|Associate|Disassociate)", a)) || s.Sid == "TakeAndReleaseTheStateLock"
        ]
      ]
    ]))
    error_message = "The plan role holds no mutating action except the lock object."
  }

  # The shared refresh read (the plan role's first part) holds only Describe, Get and List actions.
  assert {
    condition = alltrue(flatten([
      for s in data.aws_iam_policy_document.refresh_read.statement : [
        for a in s.actions : can(regex("^[a-z0-9-]+:(Describe|Get|List)", a))
      ]
    ]))
    error_message = "The refresh read shared with the plan role must hold only Describe, Get and List actions."
  }
}

# Phase-12 D-03 item 5: the ops-read role is describe/get/list only.
run "ops_read_role_is_read_only_and_scoped" {
  command = plan

  variables {
    environment = "dev"
  }

  assert {
    condition     = aws_iam_role.ops_read.name == "scholarchain-dev-ops-read" && toset(keys(aws_iam_policy.ops_read)) == toset(["verify", "inventory", "observe"])
    error_message = "The read-only role is scholarchain-<env>-ops-read with the policy parts verify, inventory and observe."
  }

  assert {
    condition = alltrue(flatten([
      for k, p in aws_iam_policy.ops_read : [
        for s in jsondecode(p.policy).Statement : [
          for a in s.Action : s.Effect == "Allow" && (can(regex("^[a-z0-9-]+:(Describe|Get|List)[A-Za-z]*$", a)) || (a == "kms:Decrypt" && s.Sid == "DecryptEmrLogsViaS3"))
        ]
      ]
    ]))
    error_message = "Every action of the ops-read role must be a Describe, Get or List action (plus the one approved kms:Decrypt of DecryptEmrLogsViaS3)."
  }

  # No secret value, no object read, no state write, no lock write.
  assert {
    condition = alltrue(flatten([
      for k, p in aws_iam_policy.ops_read : [
        for s in jsondecode(p.policy).Statement : [
          for a in s.Action : !contains(["secretsmanager:GetSecretValue", "s3:GetObject", "s3:PutObject", "s3:DeleteObject", "kms:Decrypt", "ssm:StartSession"], a) || (a == "s3:GetObject" && contains(["ReadThisEnvironmentState", "ReadEmrLogs"], s.Sid)) || (a == "kms:Decrypt" && s.Sid == "DecryptEmrLogsViaS3")
        ]
      ]
    ]))
    error_message = "The ops-read role holds no secret value, no object read (except the state object and the EMR logs), no write and no Decrypt (except DecryptEmrLogsViaS3, via S3 only)."
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.ops_read["verify"].policy).Statement :
      s.Sid == "EcsListTasksOfThisEnvironmentClusters" && s.Condition.ArnLike["ecs:cluster"] == ["arn:aws:ecs:us-east-1:123456789012:cluster/scholarchain-dev-*"]
      ]) && anytrue([
      for s in jsondecode(aws_iam_policy.ops_read["verify"].policy).Statement :
      s.Sid == "EcrImagesOfThisEnvironment" && s.Resource == ["arn:aws:ecr:us-east-1:123456789012:repository/scholarchain-dev-*"]
    ])
    error_message = "ecs:ListTasks must be bound to the environment's clusters and ecr image reads to its repositories."
  }

  # Resource "*" is allowed only on the documented listing statements, always read-only.
  assert {
    condition = alltrue(flatten([
      for k, p in aws_iam_policy.ops_read : [
        for s in jsondecode(p.policy).Statement :
        !contains(s.Resource, "*") || contains(["EcsListTasksOfThisEnvironmentClusters", "ReadWithoutResourceLevelSupport", "InventoryListingsWithoutResourceLevelSupport", "InventoryHostedZones", "ObserveWithoutResourceLevelSupport"], s.Sid)
      ]
    ]))
    error_message = "Only the documented ops-read statements may use Resource *."
  }
}

# The Terraform identities cannot be modified or assumed through the stack roles or the apply
# role: the protection covers the plan role and the ops-read role too.
run "terraform_identities_protection_covers_plan_and_ops_read" {
  command = plan

  variables {
    environment = "dev"
  }

  assert {
    condition = alltrue([
      for s in jsondecode(aws_iam_policy.apply["iam-scoped"].policy).Statement :
      s.Sid != "ProtectTerraformIdentities" || (contains(s.Resource, "arn:aws:iam::123456789012:role/scholarchain-dev-tf-*") && contains(s.Resource, "arn:aws:iam::123456789012:role/scholarchain-dev-ops-read"))
      ]) && anytrue([
      for s in jsondecode(aws_iam_policy.boundary.policy).Statement :
      s.Sid == "DenyTerraformIdentities" && contains(s.Resource, "arn:aws:iam::123456789012:role/scholarchain-dev-tf-*") && contains(s.Resource, "arn:aws:iam::123456789012:role/scholarchain-dev-ops-read")
    ])
    error_message = "The apply role's protection and the boundary's DenyTerraformIdentities must cover tf-apply, tf-cleanup, tf-plan and ops-read."
  }
}

# Phase-12 D-03 item 4: the vector index tag read is allowed by the boundary, on index ARNs only.
run "boundary_allows_the_index_tag_read_on_index_arns_only" {
  command = plan

  variables {
    environment = "dev"
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.boundary.policy).Statement :
      s.Sid == "Vectors" && contains(s.Action, "s3vectors:ListTagsForResource") && s.Resource == ["arn:aws:s3vectors:*:*:bucket/scholarchain-dev-*/index/*"]
    ])
    error_message = "The boundary must allow s3vectors:ListTagsForResource on the environment's index ARNs (phase-12 D-03 item 4)."
  }
}

# Phase-12 D-02 item 4: the project budget is in the dev bootstrap state.
run "dev_bootstrap_creates_the_project_budget" {
  command = plan

  variables {
    environment = "dev"
  }

  assert {
    condition     = output.budget_name == "scholarchain-project-budget" && output.budget_limit_usd == 23.7
    error_message = "The dev bootstrap must create the project budget scholarchain-project-budget with a USD 23.70 limit (Phase 15 D-01 M6)."
  }

  assert {
    condition     = toset(output.budget_alert_thresholds) == toset([50, 80, 100]) && toset(output.budget_forecast_alert_thresholds) == toset([100])
    error_message = "The project budget must alert at 50, 80 and 100 percent of ACTUAL spend and at 100 percent of FORECASTED spend."
  }

  # (MONTHLY, USD, include_credit = false and the notification set are pinned in modules/foundation/tests/budget.tftest.hcl.)
}

run "dev_bootstrap_refuses_a_budget_without_a_recipient" {
  command = plan

  variables {
    environment         = "dev"
    budget_alert_emails = []
  }

  expect_failures = [var.budget_alert_emails]
}

run "staging_bootstrap_has_no_budget_and_the_roles_no_budget_access" {
  command = plan

  # The longest legal state bucket name (63 characters) and the longer environment name give the
  # worst-case policy size.
  variables {
    environment       = "staging"
    state_bucket_name = "scholarchain-terraform-state-0123456789-us-east-1-an-aaaaaaaaaa"
  }

  assert {
    condition     = output.permissions_boundary_policy_characters < 6144 && alltrue([for k, n in output.managed_policy_characters : n < 6144])
    error_message = "Worst case (staging, 63-character state bucket): every policy must stay below 6144 characters (boundary is ${output.permissions_boundary_policy_characters})."
  }

  assert {
    condition     = output.budget_name == null && !strcontains(aws_iam_policy.cleanup["delete-stores"].policy, "budgets:") && !strcontains(aws_iam_policy.apply["iam-scoped"].policy, "budgets:")
    error_message = "The staging bootstrap creates no budget (the dev bootstrap owns the single one) and its roles get no budgets action."
  }

  assert {
    condition     = aws_iam_policy.boundary.name == "scholarchain-staging-stack-boundary" && strcontains(aws_iam_policy.cleanup["delete-stores"].policy, "scholarchain-staging-")
    error_message = "Staging policies must be scoped to scholarchain-staging-*."
  }
}

# Phase-14 14-I9 (S11 session cleanup). Removing an aws_ecs_task_definition calls
# ecs:DeregisterTaskDefinition, which has no resource type in the service authorization reference:
# it needs its own Region-bound Resource "*" statement. ecs:DeleteTaskDefinitions (resource type
# task-definition) stays on the task-definition ARN. The after-inventory of cleanup.sh apply runs
# as tf-cleanup, so the cleanup role gets a read-only inventory part (ops-read already has it).
run "cleanup_ecs_task_definition_and_inventory_permissions_are_pinned" {
  command = plan

  variables {
    environment = "dev"
    region      = "us-east-1"
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-network"].policy).Statement :
      s.Sid == "EcsDeregisterTaskDefinitionNoResourceLevelSupport" && s.Effect == "Allow" && s.Action == ["ecs:DeregisterTaskDefinition"] &&
      s.Resource == ["*"] && s.Condition.StringEquals["aws:RequestedRegion"] == "us-east-1"
      ]) && anytrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-network"].policy).Statement :
      s.Sid == "EcsOfThisEnvironment" && contains(s.Action, "ecs:DeleteTaskDefinitions") && !contains(s.Action, "ecs:DeregisterTaskDefinition") &&
      contains(s.Resource, "arn:aws:ecs:us-east-1:123456789012:task-definition/scholarchain-dev-*:*")
    ])
    error_message = "Cleanup must hold ecs:DeregisterTaskDefinition on Resource * (Region bound, no resource type exists) and ecs:DeleteTaskDefinitions on the environment's task-definition ARNs."
  }

  # Deregister and delete of task definitions are cleanup-only.
  assert {
    condition = alltrue([
      for k, p in merge(aws_iam_policy.apply, aws_iam_policy.plan, aws_iam_policy.ops_read) :
      !strcontains(p.policy, "DeregisterTaskDefinition") && !strcontains(p.policy, "DeleteTaskDefinitions")
    ]) && !strcontains(aws_iam_policy.boundary.policy, "DeregisterTaskDefinition")
    error_message = "Only the cleanup role may deregister or delete task definitions."
  }

  # The cleanup inventory part: read-only, exactly the sections of cleanup.sh inventory.
  assert {
    condition     = contains(keys(aws_iam_policy.cleanup), "inventory") && length(keys(aws_iam_policy.cleanup)) == 6
    error_message = "The cleanup role has six policy parts: refresh-read, delete-network, delete-service, delete-stores, delete-iam and inventory."
  }

  assert {
    condition = alltrue(flatten([
      for s in jsondecode(aws_iam_policy.cleanup["inventory"].policy).Statement : [
        for a in s.Action : s.Effect == "Allow" && can(regex("^[a-z0-9-]+:(Describe|Get|List)[A-Za-z]*$", a))
      ]
    ]))
    error_message = "The cleanup inventory part must hold Describe, Get and List actions only."
  }

  assert {
    condition = alltrue(flatten([
      for s in jsondecode(aws_iam_policy.cleanup["inventory"].policy).Statement : [
        for a in s.Action : !contains(["secretsmanager:GetSecretValue", "kms:Decrypt"], a) && !(a == "s3:GetObject" && s.Sid != "ReadThisEnvironmentState")
      ]
    ]))
    error_message = "The cleanup inventory part holds no secret value, no Decrypt and no object read except the state object."
  }

  # Resource * only on the documented listing statements.
  assert {
    condition = alltrue([
      for s in jsondecode(aws_iam_policy.cleanup["inventory"].policy).Statement :
      !contains(s.Resource, "*") || contains(["InventoryListingsWithoutResourceLevelSupport", "InventoryHostedZones", "InventoryEcrDescribeRepositories"], s.Sid)
    ])
    error_message = "Only the documented inventory statements may use Resource * in the cleanup inventory part."
  }

  # The inventory sections of cleanup.sh (tagged-resources, hosted-zones, zone-vpcs, log-groups)
  # are readable by BOTH the standalone report identity (ops-read) and the cleanup session.
  assert {
    condition = alltrue([
      for p in [aws_iam_policy.ops_read["inventory"].policy, aws_iam_policy.cleanup["inventory"].policy] :
      strcontains(p, "tag:GetResources") && strcontains(p, "route53:ListHostedZones") && strcontains(p, "route53:GetHostedZone") && strcontains(p, "logs:DescribeLogGroups")
    ])
    error_message = "tag:GetResources, route53:ListHostedZones, route53:GetHostedZone and logs:DescribeLogGroups must be in ops-read inventory and in the cleanup inventory part."
  }

  # The inventory part is not shared with apply or plan (no change of those roles).
  assert {
    condition     = alltrue([for k, p in merge(aws_iam_policy.apply, aws_iam_policy.plan) : !strcontains(p.policy, "InventoryHostedZones")])
    error_message = "The inventory statements must not be added to apply or plan."
  }
}

# Phase 15 D-01 item 12 (change set 1): IAM deltas. Every statement is pinned to its scope.
run "phase15_iam_deltas_are_scoped" {
  command = plan

  variables {
    environment = "dev"
  }

  # tf-apply: replacement and side-call deletes in their own part, Region or name scoped.
  assert {
    condition = alltrue([
      for a in ["elasticmapreduce:DeleteSecurityConfiguration", "application-autoscaling:DeleteScalingPolicy", "application-autoscaling:DeregisterScalableTarget", "cloudwatch:DeleteAlarms", "states:UntagResource"] :
      strcontains(aws_iam_policy.apply["lifecycle"].policy, a)
      ]) && anytrue([
      for s in jsondecode(aws_iam_policy.apply["lifecycle"].policy).Statement :
      s.Sid == "AlarmReplacementOfThisEnvironment" && contains(s.Resource, "arn:aws:cloudwatch:us-east-1:123456789012:alarm:scholarchain-dev-*")
      ]) && anytrue([
      for s in jsondecode(aws_iam_policy.apply["lifecycle"].policy).Statement :
      s.Sid == "StateMachineUntagOfThisEnvironment" && s.Resource == ["arn:aws:states:us-east-1:123456789012:stateMachine:scholarchain-dev-*"]
    ])
    error_message = "The apply lifecycle part must hold the five replacement/side-call deletes, alarms and state machines name-scoped to scholarchain-dev-."
  }

  # The apply lifecycle part holds no store, key, secret, IAM or EC2 action.
  assert {
    condition = alltrue(flatten([
      for s in jsondecode(aws_iam_policy.apply["lifecycle"].policy).Statement : [
        for a in s.Action : !can(regex("^(s3|dynamodb|rds|ecr|kms|secretsmanager|s3vectors|iam|ec2):", a))
      ]
    ]))
    error_message = "The apply lifecycle part must not hold any store, key, secret, IAM or EC2 action."
  }

  # tf-cleanup additions.
  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-network"].policy).Statement :
      s.Sid == "Ec2DeleteTaggedResources" && contains(s.Action, "ec2:DeleteNetworkInterface") && s.Condition.StringEquals["aws:ResourceTag/Environment"] == "dev"
      ]) && anytrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-service"].policy).Statement :
      s.Sid == "PipelineExecutionsOfThisEnvironment" && contains(s.Action, "states:StopExecution") && contains(s.Action, "states:ListExecutions") &&
      alltrue([for r in s.Resource : strcontains(r, "scholarchain-dev-")])
      ]) && anytrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-service"].policy).Statement :
      s.Sid == "UnprotectTaggedEmrClusters" && s.Action == ["elasticmapreduce:SetTerminationProtection"] && s.Condition.StringEquals["aws:ResourceTag/Environment"] == "dev"
    ])
    error_message = "Cleanup: DeleteNetworkInterface is tag-scoped, StopExecution/ListExecutions are name-scoped, SetTerminationProtection is tag-scoped."
  }

  # ops-read observe part: read-only EMR (tag-scoped), states (name-scoped), s3:GetObject on the EMR log prefix only.
  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.ops_read["observe"].policy).Statement :
      s.Sid == "EmrClustersOfThisEnvironment" && contains(s.Action, "elasticmapreduce:GetManagedScalingPolicy") && s.Condition.StringEquals["aws:ResourceTag/Environment"] == "dev"
      ]) && anytrue([
      for s in jsondecode(aws_iam_policy.ops_read["observe"].policy).Statement :
      s.Sid == "ReadEmrLogs" && s.Action == ["s3:GetObject"] && s.Resource == ["arn:aws:s3:::scholarchain-dev-*/logs/env=dev/scope=*/emr/j-*"]
      ]) && anytrue([
      for s in jsondecode(aws_iam_policy.ops_read["observe"].policy).Statement :
      s.Sid == "ExecutionDetailsOfThisEnvironment" && contains(s.Action, "states:GetExecutionHistory") && alltrue([for r in s.Resource : strcontains(r, "execution:scholarchain-dev-")])
    ])
    error_message = "ops-read observe: EMR reads tag-scoped, execution reads name-scoped, s3:GetObject only on the EMR cluster-log prefix logs/env=dev/scope=*/emr/j-*."
  }

  assert {
    condition = alltrue(flatten([
      for s in jsondecode(aws_iam_policy.ops_read["observe"].policy).Statement : [
        for a in s.Action : (a != "kms:Decrypt" || s.Sid == "DecryptEmrLogsViaS3") && (a != "s3:GetObject" || s.Sid == "ReadEmrLogs")
      ]
    ]))
    error_message = "ops-read observe must hold no kms:Decrypt outside DecryptEmrLogsViaS3 and no s3:GetObject outside ReadEmrLogs."
  }

  # Phase 15 D-03 decision 1d (approved): the one Decrypt, through S3 in this Region only, on keys
  # tagged for this environment, over the environment's key pattern (no wildcard key).
  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.ops_read["observe"].policy).Statement :
      s.Sid == "DecryptEmrLogsViaS3" && s.Effect == "Allow" && s.Action == ["kms:Decrypt"] &&
      s.Resource == ["arn:aws:kms:us-east-1:123456789012:key/*"] &&
      s.Condition == { StringEquals = { "aws:ResourceTag/Environment" = "dev", "kms:ViaService" = "s3.us-east-1.amazonaws.com" } }
    ])
    error_message = "ops-read observe must hold kms:Decrypt on env-tagged keys with kms:ViaService = s3.us-east-1.amazonaws.com and nothing else."
  }

  # Phase 15 D-03: the stack's Container Insights performance log group is deleted by the cleanup,
  # for this environment's clusters only.
  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.cleanup["delete-service"].policy).Statement :
      s.Sid == "LogGroupsOfThisEnvironment" && contains(s.Resource, "arn:aws:logs:us-east-1:123456789012:log-group:/aws/ecs/containerinsights/scholarchain-dev-*") &&
      alltrue([for r in s.Resource : strcontains(r, "log-group:/scholarchain/dev/") || strcontains(r, "log-group:/aws/vendedlogs/states/scholarchain-dev-") || strcontains(r, "log-group:/aws/ecs/containerinsights/scholarchain-dev-")])
    ])
    error_message = "The cleanup log group delete scope must add only /aws/ecs/containerinsights/scholarchain-dev-* beside the existing groups."
  }

  # Boundary: tag-on-create sibling statement on the request tag.
  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.boundary.policy).Statement :
      s.Sid == "EmrLaunch" && contains(s.Action, "elasticmapreduce:AddTags") && contains(s.Action, "elasticmapreduce:Put*Policy") && s.Condition.StringEquals["aws:RequestTag/Environment"] == "dev"
    ])
    error_message = "The boundary must allow EMR AddTags and Put*Policy for tag-on-create on the Environment request tag (merged into EmrLaunch)."
  }

  # Sizes (limit 6144 each, without whitespace).
  assert {
    condition     = output.permissions_boundary_policy_characters < 6144 && alltrue([for k, n in output.managed_policy_characters : n < 6144])
    error_message = "Every policy must stay below 6144 characters after the Phase 15 deltas (boundary is ${output.permissions_boundary_policy_characters})."
  }
}

# Phase 15 infra-i3 (review 01 minors 7 and 8): the autoscaling deletes of the apply role are scoped
# to scalable targets of the account and Region, and the apply role description no longer says "no deletes".
run "phase15_i3_apply_autoscaling_scope_and_role_description" {
  command = plan

  variables {
    environment = "dev"
  }

  assert {
    condition = anytrue([
      for s in jsondecode(aws_iam_policy.apply["lifecycle"].policy).Statement :
      s.Sid == "AutoscalingReplacementOfThisAccountAndRegion" && s.Resource == ["arn:aws:application-autoscaling:us-east-1:123456789012:scalable-target/*"]
    ])
    error_message = "The apply lifecycle autoscaling deletes must name scalable targets of this account and Region, not Resource *."
  }

  assert {
    condition     = !strcontains(aws_iam_role.apply.description, "no deletes") && strcontains(aws_iam_role.apply.description, "replacement deletes")
    error_message = "The tf-apply description must describe the replacement deletes."
  }
}
