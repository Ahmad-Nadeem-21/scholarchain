# Phase-13 13-I2 items 7 and 8 (m2). Mock providers only: no credentials, no AWS call.
#
#   loader entry points  each loader task definition overrides the image ENTRYPOINT so that the jar
#                        is on the class path and the loader main class (scholarchain.storage.cli)
#                        runs; the command is supplied per run-task override, never in the task
#                        definition
#   adjudication switch  the four EMR adjudication variables are exposed by the stack and the root,
#                        so the Nova 2 Lite default and the Haiku switch-back are config only

variables {
  permissions_boundary_arn      = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
  image_tag                     = "abcdef1"
  snapshot_label                = "2026-09-01"
  deploy_trusted_principal_arns = ["arn:aws:iam::123456789012:role/deployer"]
}

mock_provider "aws" {
  mock_data "aws_availability_zones" {
    defaults = {
      names = ["us-east-1a", "us-east-1b"]
    }
  }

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

run "each_loader_entry_point_names_its_main_class" {
  command = plan

  assert {
    condition     = toset(keys(output.loader_entry_points)) == toset(["graph", "run", "vector"])
    error_message = "There must be exactly three loader entry points: graph, run and vector."
  }

  assert {
    condition     = output.loader_entry_points["graph"][length(output.loader_entry_points["graph"]) - 1] == "scholarchain.storage.cli.GraphLoaderMain"
    error_message = "The graph loader must run scholarchain.storage.cli.GraphLoaderMain."
  }

  assert {
    condition     = output.loader_entry_points["run"][length(output.loader_entry_points["run"]) - 1] == "scholarchain.storage.cli.RunLoaderMain"
    error_message = "The run loader must run scholarchain.storage.cli.RunLoaderMain."
  }

  assert {
    condition     = output.loader_entry_points["vector"][length(output.loader_entry_points["vector"]) - 1] == "scholarchain.storage.cli.VectorLoaderMain"
    error_message = "The vector loader must run scholarchain.storage.cli.VectorLoaderMain."
  }

  assert {
    condition = alltrue([
      for k, e in output.loader_entry_points :
      e[0] == "java" && contains(e, "-cp") && e[index(e, "-cp") + 1] == "/app/app.jar" && !contains(e, "-jar") &&
      contains(e, "-XX:MaxRAMPercentage=75.0") && contains(e, "-XX:+ExitOnOutOfMemoryError")
    ])
    error_message = "Each loader entry point is java, the JVM flags of the image, -cp /app/app.jar and the main class (never -jar)."
  }
}

run "contract_outputs_carry_what_the_fixture_load_script_needs" {
  command = plan

  assert {
    condition = alltrue([
      for k in ["loader_task_definition_arns", "loader_subnet_ids", "loader_security_group_id", "ecs_cluster_name", "curated_bucket_name", "smoke_token_secret_arn"] :
      contains(keys(output.contract_outputs), k)
    ])
    error_message = "contract_outputs must carry the loader task definitions, subnets, security group, cluster, curated bucket and smoke token secret ARN (scripts/run-bounded-pipeline.sh load-fixture-start, scripts/smoke-test.sh)."
  }
}

run "adjudication_defaults_to_nova_2_lite_and_is_off" {
  command = plan

  assert {
    condition     = !output.emr_adjudication_config.enabled
    error_message = "allow_adjudication_bedrock must default to false."
  }

  assert {
    condition     = output.emr_adjudication_config.inference_profile_id == "us.amazon.nova-2-lite-v1:0" && output.emr_adjudication_config.foundation_model_id == "amazon.nova-2-lite-v1:0"
    error_message = "The adjudication defaults must be the Nova 2 Lite profile and foundation model."
  }

  assert {
    condition     = toset(output.emr_adjudication_config.destination_regions) == toset(["us-east-1", "us-east-2", "us-west-2"])
    error_message = "The adjudication destination Regions must be the three Nova 2 Lite Regions."
  }
}

run "adjudication_switch_back_to_haiku_is_config_only_at_the_root" {
  command = plan

  variables {
    allow_adjudication_bedrock        = true
    adjudication_inference_profile_id = "us.anthropic.claude-haiku-5-5"
    adjudication_foundation_model_id  = "anthropic.claude-haiku-5-5"
  }

  assert {
    condition     = output.emr_adjudication_config.enabled && output.emr_adjudication_config.inference_profile_id == "us.anthropic.claude-haiku-5-5" && output.emr_adjudication_config.foundation_model_id == "anthropic.claude-haiku-5-5"
    error_message = "The root variables must reach the EMR module (config-only switch-back)."
  }
}
