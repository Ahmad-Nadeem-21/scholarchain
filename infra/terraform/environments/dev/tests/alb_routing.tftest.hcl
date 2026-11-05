# Pins the internal-ALB routing policy (phase-11 D-03 item 1): /metrics is NEVER routed.
#
# Mock providers only: no credentials, no AWS call, no cost. Run from environments/dev:
#   terraform init -backend=false && terraform test
#
# The first run plans the whole dev stack against mocks and asserts on the built routing policy.
# The remaining runs test the alb module on its own and prove that its variable validation
# refuses any forwarded pattern that could match /metrics.

variables {
  permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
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

  # The provider validates policy JSON even against mocks, so give the policy documents a valid body.
  mock_data "aws_iam_policy_document" {
    defaults = {
      json = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"sts:AssumeRole\",\"Principal\":{\"Service\":\"ec2.amazonaws.com\"}}]}"
    }
  }
}

run "dev_stack_alb_is_internal_and_never_routes_metrics" {
  command = plan

  variables {
    image_tag      = "abcdef1"
    snapshot_label = "2026-09-01"
  }

  assert {
    condition     = output.alb_routing_policy.internal == true
    error_message = "The API load balancer must be internal (no public ingress)."
  }

  assert {
    condition     = output.alb_routing_policy.default_action_type == "fixed-response" && output.alb_routing_policy.default_status_code == "404"
    error_message = "The listener default action must be a fixed 404, never a forward."
  }

  assert {
    condition     = output.alb_routing_policy.deny_action_type == "fixed-response" && output.alb_routing_policy.deny_priority == 1
    error_message = "The explicit deny rule (priority 1) must be a fixed-response."
  }

  assert {
    condition     = contains(output.alb_routing_policy.deny_patterns, "*metrics*")
    error_message = "The deny rule must block every path containing metrics."
  }

  assert {
    condition     = output.alb_routing_policy.forward_rule_count == 3 && alltrue([for t in output.alb_routing_policy.forward_action_types : t == "forward"])
    error_message = "Exactly three rules (the API routes and the health paths) may forward."
  }

  assert {
    condition     = toset(output.alb_routing_policy.forward_patterns) == toset(["/v1/*", "/healthz", "/readyz"])
    error_message = "Only /v1/*, /healthz and /readyz may be forwarded."
  }

  assert {
    condition = alltrue([
      for p in output.alb_routing_policy.forward_patterns :
      !can(regex("^${replace(replace(replace(p, ".", "\\."), "*", ".*"), "?", ".")}$", "/metrics"))
    ])
    error_message = "A forwarding rule could match /metrics."
  }

  assert {
    condition     = alltrue([for p in output.alb_routing_policy.forward_priorities : p > output.alb_routing_policy.deny_priority])
    error_message = "Every forwarding rule must be evaluated after the deny rule."
  }
}

run "alb_module_accepts_the_default_patterns" {
  command = plan

  module {
    source = "../../modules/alb"
  }

  variables {
    name_prefix            = "scholarchain-dev-bounded"
    vpc_id                 = "vpc-0123456789abcdef0"
    subnet_ids             = ["subnet-0123456789abcdef0", "subnet-0123456789abcdef1"]
    security_group_id      = "sg-0123456789abcdef0"
    access_log_bucket_name = "scholarchain-dev-access-logs-test"
    deletion_protection    = false
  }

  assert {
    condition     = aws_lb.this.internal == true && aws_lb_listener.this.default_action[0].type == "fixed-response"
    error_message = "The alb module must build an internal load balancer with a fixed-response default action."
  }
}

run "alb_module_refuses_the_metrics_path" {
  command = plan

  module {
    source = "../../modules/alb"
  }

  variables {
    name_prefix             = "scholarchain-dev-bounded"
    vpc_id                  = "vpc-0123456789abcdef0"
    subnet_ids              = ["subnet-0123456789abcdef0", "subnet-0123456789abcdef1"]
    security_group_id       = "sg-0123456789abcdef0"
    access_log_bucket_name  = "scholarchain-dev-access-logs-test"
    deletion_protection     = false
    forwarded_path_patterns = ["/v1/*", "/metrics"]
  }

  expect_failures = [var.forwarded_path_patterns]
}

run "alb_module_refuses_a_catch_all_pattern" {
  command = plan

  module {
    source = "../../modules/alb"
  }

  variables {
    name_prefix             = "scholarchain-dev-bounded"
    vpc_id                  = "vpc-0123456789abcdef0"
    subnet_ids              = ["subnet-0123456789abcdef0", "subnet-0123456789abcdef1"]
    security_group_id       = "sg-0123456789abcdef0"
    access_log_bucket_name  = "scholarchain-dev-access-logs-test"
    deletion_protection     = false
    forwarded_path_patterns = ["/*"]
  }

  expect_failures = [var.forwarded_path_patterns]
}

run "alb_module_refuses_a_prefix_wildcard_that_covers_metrics" {
  command = plan

  module {
    source = "../../modules/alb"
  }

  variables {
    name_prefix             = "scholarchain-dev-bounded"
    vpc_id                  = "vpc-0123456789abcdef0"
    subnet_ids              = ["subnet-0123456789abcdef0", "subnet-0123456789abcdef1"]
    security_group_id       = "sg-0123456789abcdef0"
    access_log_bucket_name  = "scholarchain-dev-access-logs-test"
    deletion_protection     = false
    forwarded_path_patterns = ["/m*"]
  }

  expect_failures = [var.forwarded_path_patterns]
}

run "alb_module_refuses_a_single_character_wildcard_that_covers_metrics" {
  command = plan

  module {
    source = "../../modules/alb"
  }

  variables {
    name_prefix             = "scholarchain-dev-bounded"
    vpc_id                  = "vpc-0123456789abcdef0"
    subnet_ids              = ["subnet-0123456789abcdef0", "subnet-0123456789abcdef1"]
    security_group_id       = "sg-0123456789abcdef0"
    access_log_bucket_name  = "scholarchain-dev-access-logs-test"
    deletion_protection     = false
    forwarded_path_patterns = ["/metric?"]
  }

  expect_failures = [var.forwarded_path_patterns]
}

run "alb_module_refuses_public_subnets_count_below_two" {
  command = plan

  module {
    source = "../../modules/alb"
  }

  variables {
    name_prefix            = "scholarchain-dev-bounded"
    vpc_id                 = "vpc-0123456789abcdef0"
    subnet_ids             = ["subnet-0123456789abcdef0"]
    security_group_id      = "sg-0123456789abcdef0"
    access_log_bucket_name = "scholarchain-dev-access-logs-test"
    deletion_protection    = false
  }

  expect_failures = [var.subnet_ids]
}

# ---- 12b review m2: /metrics/, /metrics/x and case variants are refused as forwarded patterns,
# ---- and the metrics block cannot be overridden away. Q2: '%' is not a legal path-pattern character.

run "alb_module_refuses_metrics_with_a_trailing_slash" {
  command = plan

  module {
    source = "../../modules/alb"
  }

  variables {
    name_prefix             = "scholarchain-dev-bounded"
    vpc_id                  = "vpc-0123456789abcdef0"
    subnet_ids              = ["subnet-0123456789abcdef0", "subnet-0123456789abcdef1"]
    security_group_id       = "sg-0123456789abcdef0"
    access_log_bucket_name  = "scholarchain-dev-access-logs-test"
    deletion_protection     = false
    forwarded_path_patterns = ["/v1/*", "/metrics/"]
  }

  expect_failures = [var.forwarded_path_patterns]
}

run "alb_module_refuses_a_metrics_subtree_pattern" {
  command = plan

  module {
    source = "../../modules/alb"
  }

  variables {
    name_prefix             = "scholarchain-dev-bounded"
    vpc_id                  = "vpc-0123456789abcdef0"
    subnet_ids              = ["subnet-0123456789abcdef0", "subnet-0123456789abcdef1"]
    security_group_id       = "sg-0123456789abcdef0"
    access_log_bucket_name  = "scholarchain-dev-access-logs-test"
    deletion_protection     = false
    forwarded_path_patterns = ["/v1/*", "/metrics/*"]
  }

  expect_failures = [var.forwarded_path_patterns]
}

run "alb_module_refuses_a_metrics_subpath_pattern" {
  command = plan

  module {
    source = "../../modules/alb"
  }

  variables {
    name_prefix             = "scholarchain-dev-bounded"
    vpc_id                  = "vpc-0123456789abcdef0"
    subnet_ids              = ["subnet-0123456789abcdef0", "subnet-0123456789abcdef1"]
    security_group_id       = "sg-0123456789abcdef0"
    access_log_bucket_name  = "scholarchain-dev-access-logs-test"
    deletion_protection     = false
    forwarded_path_patterns = ["/v1/*", "/metrics/x"]
  }

  expect_failures = [var.forwarded_path_patterns]
}

run "alb_module_refuses_a_capitalised_metrics_pattern" {
  command = plan

  module {
    source = "../../modules/alb"
  }

  variables {
    name_prefix             = "scholarchain-dev-bounded"
    vpc_id                  = "vpc-0123456789abcdef0"
    subnet_ids              = ["subnet-0123456789abcdef0", "subnet-0123456789abcdef1"]
    security_group_id       = "sg-0123456789abcdef0"
    access_log_bucket_name  = "scholarchain-dev-access-logs-test"
    deletion_protection     = false
    forwarded_path_patterns = ["/v1/*", "/Metrics"]
  }

  expect_failures = [var.forwarded_path_patterns]
}

run "alb_module_refuses_an_upper_case_metrics_pattern" {
  command = plan

  module {
    source = "../../modules/alb"
  }

  variables {
    name_prefix             = "scholarchain-dev-bounded"
    vpc_id                  = "vpc-0123456789abcdef0"
    subnet_ids              = ["subnet-0123456789abcdef0", "subnet-0123456789abcdef1"]
    security_group_id       = "sg-0123456789abcdef0"
    access_log_bucket_name  = "scholarchain-dev-access-logs-test"
    deletion_protection     = false
    forwarded_path_patterns = ["/v1/*", "/METRICS"]
  }

  expect_failures = [var.forwarded_path_patterns]
}

run "alb_module_refuses_an_upper_case_prefix_wildcard_that_covers_metrics" {
  command = plan

  module {
    source = "../../modules/alb"
  }

  variables {
    name_prefix             = "scholarchain-dev-bounded"
    vpc_id                  = "vpc-0123456789abcdef0"
    subnet_ids              = ["subnet-0123456789abcdef0", "subnet-0123456789abcdef1"]
    security_group_id       = "sg-0123456789abcdef0"
    access_log_bucket_name  = "scholarchain-dev-access-logs-test"
    deletion_protection     = false
    forwarded_path_patterns = ["/v1/*", "/M*"]
  }

  expect_failures = [var.forwarded_path_patterns]
}

run "alb_module_refuses_a_blocked_list_without_the_metrics_pattern" {
  command = plan

  module {
    source = "../../modules/alb"
  }

  variables {
    name_prefix            = "scholarchain-dev-bounded"
    vpc_id                 = "vpc-0123456789abcdef0"
    subnet_ids             = ["subnet-0123456789abcdef0", "subnet-0123456789abcdef1"]
    security_group_id      = "sg-0123456789abcdef0"
    access_log_bucket_name = "scholarchain-dev-access-logs-test"
    deletion_protection    = false
    blocked_path_patterns  = ["*..*"]
  }

  expect_failures = [var.blocked_path_patterns]
}

run "alb_module_refuses_a_percent_character_in_a_blocked_pattern" {
  command = plan

  module {
    source = "../../modules/alb"
  }

  variables {
    name_prefix            = "scholarchain-dev-bounded"
    vpc_id                 = "vpc-0123456789abcdef0"
    subnet_ids             = ["subnet-0123456789abcdef0", "subnet-0123456789abcdef1"]
    security_group_id      = "sg-0123456789abcdef0"
    access_log_bucket_name = "scholarchain-dev-access-logs-test"
    deletion_protection    = false
    blocked_path_patterns  = ["*..*", "*metrics*", "*%2e*"]
  }

  expect_failures = [var.blocked_path_patterns]
}

run "alb_module_refuses_more_than_five_wildcards_in_the_blocked_rule" {
  command = plan

  module {
    source = "../../modules/alb"
  }

  variables {
    name_prefix            = "scholarchain-dev-bounded"
    vpc_id                 = "vpc-0123456789abcdef0"
    subnet_ids             = ["subnet-0123456789abcdef0", "subnet-0123456789abcdef1"]
    security_group_id      = "sg-0123456789abcdef0"
    access_log_bucket_name = "scholarchain-dev-access-logs-test"
    deletion_protection    = false
    blocked_path_patterns  = ["*..*", "*metrics*", "*etrics*"]
  }

  expect_failures = [var.blocked_path_patterns]
}

run "alb_module_default_blocked_patterns_are_legal_and_keep_metrics" {
  command = plan

  module {
    source = "../../modules/alb"
  }

  variables {
    name_prefix            = "scholarchain-dev-bounded"
    vpc_id                 = "vpc-0123456789abcdef0"
    subnet_ids             = ["subnet-0123456789abcdef0", "subnet-0123456789abcdef1"]
    security_group_id      = "sg-0123456789abcdef0"
    access_log_bucket_name = "scholarchain-dev-access-logs-test"
    deletion_protection    = false
  }

  assert {
    condition     = contains(output.routing_policy.deny_patterns, "*metrics*") && !anytrue([for p in output.routing_policy.deny_patterns : strcontains(p, "%")])
    error_message = "The default deny rule must contain *metrics* and no percent-encoded pattern (not a legal ALB path-pattern character)."
  }
}
