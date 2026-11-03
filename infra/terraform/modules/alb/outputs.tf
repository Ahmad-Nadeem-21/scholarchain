output "alb_arn" {
  description = "Load balancer ARN."
  value       = aws_lb.this.arn
}

output "alb_arn_suffix" {
  description = "Load balancer ARN suffix (CloudWatch dimension LoadBalancer)."
  value       = aws_lb.this.arn_suffix
}

output "deletion_protection" {
  description = "The load balancer's actual enable_deletion_protection attribute (not the input variable)."
  value       = aws_lb.this.enable_deletion_protection
}

output "dns_name" {
  description = "Internal DNS name of the load balancer (resolves to private addresses only)."
  value       = aws_lb.this.dns_name
}

output "listener_port" {
  description = "Listener port (80 or 443)."
  value       = aws_lb_listener.this.port
}

output "target_group_arn" {
  description = "api target group ARN."
  value       = aws_lb_target_group.api.arn
}

output "target_group_arn_suffix" {
  description = "api target group ARN suffix (CloudWatch dimension TargetGroup)."
  value       = aws_lb_target_group.api.arn_suffix
}

# The routing policy as built, for the terraform test that pins "/metrics is never routed".
output "routing_policy" {
  description = "Facts about the built load balancer routing: internal flag, the default action and every rule with its action type and path patterns."
  value = {
    internal               = aws_lb.this.internal
    default_action_type    = aws_lb_listener.this.default_action[0].type
    default_status_code    = aws_lb_listener.this.default_action[0].fixed_response[0].status_code
    deny_action_type       = aws_lb_listener_rule.deny.action[0].type
    deny_priority          = aws_lb_listener_rule.deny.priority
    deny_patterns          = flatten([for c in aws_lb_listener_rule.deny.condition : [for p in c.path_pattern : p.values]])
    forward_action_types   = [for k, r in aws_lb_listener_rule.forward : r.action[0].type]
    forward_priorities     = [for k, r in aws_lb_listener_rule.forward : r.priority]
    forward_patterns       = flatten([for k, r in aws_lb_listener_rule.forward : [for c in r.condition : [for p in c.path_pattern : p.values]]])
    forward_rule_count     = length(aws_lb_listener_rule.forward)
    listener_protocol_http = aws_lb_listener.this.protocol == "HTTP"
  }
}
