# tflint configuration for infra/terraform. Run from this directory: tflint --recursive
#
# The bundled terraform ruleset needs no download. The AWS ruleset plugin needs a version pin and
# a network download (tflint --init); add it after the human or orchestrator has installed tflint
# and chosen a pinned release of terraform-linters/tflint-ruleset-aws:
#
# plugin "aws" {
#   enabled = true
#   version = "<pinned release>"
#   source  = "github.com/terraform-linters/tflint-ruleset-aws"
# }

config {
  call_module_type = "local"
}

plugin "terraform" {
  enabled = true
  preset  = "recommended"
}
