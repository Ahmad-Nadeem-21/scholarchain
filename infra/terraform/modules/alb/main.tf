# Internal Application Load Balancer for the api service (phase-11 D-03 item 1).
#
# INTERNAL ONLY: internal = true, in the private application subnets, no public IP, no internet
# gateway anywhere in the VPC. Demo access is SSM port forwarding into the VPC; Phase 15 load
# generators run as ECS tasks in the VPC.
#
# Routing policy (pinned by environments/*/tests/alb_routing.tftest.hcl):
#   - the DEFAULT action is a fixed 404;
#   - priority 1 is an explicit fixed 404 for ".." and anything containing "metrics" (belt and
#     braces; the listener rules below never match /metrics anyway). The ALB normalises the URI
#     before it evaluates rules, and '%' is not a legal path-pattern character, so no percent-
#     encoded pattern exists (12b review Q2). Pattern matching is case-sensitive: /Metrics is not
#     blocked at priority 1, but no forwarding rule matches it either, so it ends in the default 404;
#   - priority 10 and up forward exactly var.forwarded_path_patterns (the API routes and the
#     health paths: /v1/*, /healthz, /readyz);
#   - /metrics is NEVER routed. It is reachable only inside the VPC, directly on the task port
#     (security group client -> api), and is itself protected by a bearer key with the metrics
#     permission. var.forwarded_path_patterns refuses any pattern that could match /metrics.
#
# TLS: HUMAN-RATIFIED EXCEPTION (phase-11 D-04 item 4). Without var.certificate_arn the listener is
# plain HTTP on 80 inside the private network. Access is through SSM port forwarding, an encrypted
# tunnel between the operator and the VPC. The only plaintext hops (client -> ALB -> task, and the
# /metrics scrape) are inside the VPC. There is no end-to-end TLS. Supplying an ACM certificate
# switches the listener to HTTPS on 443 with a TLS 1.3 policy (the ALB-to-task hop stays HTTP).

terraform {
  required_version = ">= 1.10.0, < 2.0.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "6.71.0"
    }
  }
}

locals {
  https = var.certificate_arn != null
}

resource "aws_lb" "this" {
  #checkov:skip=CKV_AWS_150: deletion protection follows var.deletion_protection (staging true); dev tears the load balancer down after every session
  name               = "${var.name_prefix}-alb"
  internal           = true
  load_balancer_type = "application"
  security_groups    = [var.security_group_id]
  subnets            = var.subnet_ids

  drop_invalid_header_fields = true
  enable_deletion_protection = var.deletion_protection
  idle_timeout               = var.idle_timeout_seconds

  access_logs {
    bucket  = var.access_log_bucket_name
    prefix  = "alb"
    enabled = true
  }
}

resource "aws_lb_target_group" "api" {
  #checkov:skip=CKV_AWS_378: human-ratified exception, phase-11 D-04 item 4: the api container serves plain HTTP on 8080; ALB-to-task traffic stays inside the VPC on a security-group-chained path (ALB group to api group only); no end-to-end TLS
  name        = "${var.name_prefix}-api"
  port        = var.api_port
  protocol    = "HTTP"
  target_type = "ip"
  vpc_id      = var.vpc_id

  deregistration_delay = 30

  # Traffic readiness: /readyz (200 ready, 503 not ready). Liveness (/healthz) is the container check.
  health_check {
    enabled             = true
    path                = var.health_check_path
    matcher             = "200"
    interval            = 30
    timeout             = 5
    healthy_threshold   = 2
    unhealthy_threshold = 3
  }
}

resource "aws_lb_listener" "this" {
  #checkov:skip=CKV_AWS_2: human-ratified exception, phase-11 D-04 item 4: the load balancer is INTERNAL only and reached through SSM port forwarding (an encrypted tunnel); the plaintext hops (client to ALB to task, and the /metrics scrape) stay inside the VPC; no end-to-end TLS. Supplying certificate_arn switches the listener to HTTPS.
  #checkov:skip=CKV_AWS_103: human-ratified exception, phase-11 D-04 item 4: the TLS 1.2 minimum applies to the HTTPS listener (ssl_policy is TLS 1.3 when certificate_arn is set); the internal HTTP listener has no TLS to configure
  load_balancer_arn = aws_lb.this.arn
  port              = local.https ? 443 : 80
  protocol          = local.https ? "HTTPS" : "HTTP"
  ssl_policy        = local.https ? var.ssl_policy : null
  certificate_arn   = var.certificate_arn

  # Every path not matched by a rule below, including /metrics: a fixed 404.
  default_action {
    type = "fixed-response"

    fixed_response {
      content_type = "text/plain"
      message_body = "not found"
      status_code  = "404"
    }
  }
}

resource "aws_lb_listener_rule" "deny" {
  listener_arn = aws_lb_listener.this.arn
  priority     = 1

  action {
    type = "fixed-response"

    fixed_response {
      content_type = "text/plain"
      message_body = "not found"
      status_code  = "404"
    }
  }

  condition {
    path_pattern {
      values = var.blocked_path_patterns
    }
  }
}

resource "aws_lb_listener_rule" "forward" {
  for_each = { for i, p in var.forwarded_path_patterns : p => 10 + i }

  listener_arn = aws_lb_listener.this.arn
  priority     = each.value

  action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.api.arn
  }

  condition {
    path_pattern {
      values = [each.key]
    }
  }
}
