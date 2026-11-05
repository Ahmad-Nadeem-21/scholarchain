# Pins the staging internal-ALB routing policy: /metrics is NEVER routed (phase-11 D-03 item 1).
# Mock providers only; run from environments/staging with `terraform test`. The module-level
# validation tests live in environments/dev/tests/alb_routing.tftest.hcl.

variables {
  permissions_boundary_arn = "arn:aws:iam::123456789012:policy/scholarchain-staging-stack-boundary"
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

run "staging_stack_alb_is_internal_and_never_routes_metrics" {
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
    condition     = output.alb_routing_policy.deny_action_type == "fixed-response" && contains(output.alb_routing_policy.deny_patterns, "*metrics*")
    error_message = "The explicit deny rule must be a fixed-response that blocks every path containing metrics."
  }

  assert {
    condition     = toset(output.alb_routing_policy.forward_patterns) == toset(["/v1/*", "/healthz", "/readyz"]) && alltrue([for t in output.alb_routing_policy.forward_action_types : t == "forward"])
    error_message = "Only /v1/*, /healthz and /readyz may be forwarded."
  }

  assert {
    condition = alltrue([
      for p in output.alb_routing_policy.forward_patterns :
      !can(regex("^${replace(replace(replace(p, ".", "\\."), "*", ".*"), "?", ".")}$", "/metrics"))
    ])
    error_message = "A forwarding rule could match /metrics."
  }
}
