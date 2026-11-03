# Demo-access host (phase-11 D-03 item 1): a tiny private instance that is the SSM port-forwarding
# target for reaching the internal ALB from an operator's machine. No public IP, no key pair, no
# inbound rule at all: access is only through AWS Systems Manager Session Manager, which needs the
# ssm, ssmmessages and ec2messages interface endpoints (modules/network, enable_demo_access).
#
#   aws ssm start-session --target <instance_id> \
#     --document-name AWS-StartPortForwardingSessionToRemoteHost \
#     --parameters '{"host":["<alb dns name>"],"portNumber":["80"],"localPortNumber":["8080"]}'
#
# The instance uses the "client" security group, so it can reach only the ALB, the api task port
# and the interface endpoints. Session Manager access itself is an IAM permission of the human.
# Tear it down with the rest of the session stack; it is a billed instance while it exists.

terraform {
  required_version = ">= 1.10.0, < 2.0.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "6.71.0"
    }
  }
}

data "aws_partition" "current" {}

data "aws_ssm_parameter" "ami" {
  name = var.ami_ssm_parameter
}

data "aws_iam_policy_document" "assume" {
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

resource "aws_iam_role" "this" {
  name                 = "${var.name_prefix}-demo-access"
  description          = "SSM-managed demo-access host: Session Manager only, no data-plane access"
  assume_role_policy   = data.aws_iam_policy_document.assume.json
  permissions_boundary = var.permissions_boundary_arn
}

resource "aws_iam_role_policy_attachment" "ssm" {
  role       = aws_iam_role.this.name
  policy_arn = "arn:${data.aws_partition.current.partition}:iam::aws:policy/AmazonSSMManagedInstanceCore"
}

resource "aws_iam_instance_profile" "this" {
  name = "${var.name_prefix}-demo-access"
  role = aws_iam_role.this.name
}

resource "aws_instance" "this" {
  #checkov:skip=CKV_AWS_126: detailed (1-minute) monitoring is an extra charge and adds nothing for a port-forwarding host
  ami                         = data.aws_ssm_parameter.ami.insecure_value
  instance_type               = var.instance_type
  subnet_id                   = var.subnet_id
  vpc_security_group_ids      = [var.security_group_id]
  iam_instance_profile        = aws_iam_instance_profile.this.name
  associate_public_ip_address = false
  ebs_optimized               = true
  monitoring                  = false

  metadata_options {
    http_endpoint               = "enabled"
    http_tokens                 = "required"
    http_put_response_hop_limit = 1
  }

  root_block_device {
    encrypted   = true
    kms_key_id  = var.kms_key_arn
    volume_type = "gp3"
    volume_size = 8
  }

  tags = {
    Name = "${var.name_prefix}-demo-access"
  }

  # A newer AMI must not replace the host during a session; the host is recreated per session.
  lifecycle {
    ignore_changes = [ami]
  }
}
