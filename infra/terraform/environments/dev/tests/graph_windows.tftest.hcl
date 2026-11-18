# Phase 15 change set 2 (FIXTURE: mock providers, no credentials, no AWS call).
# The served graph windows (core graph.windows, env SCHOLARCHAIN_GRAPH_WINDOWS) are one validated variable that
# feeds the api, worker, embedder and loaders; the pipeline's Spark job gets the same string from the input
# (scripts/run-bounded-pipeline.sh compares it with the output graph_windows).
#
#   terraform -chdir=infra/terraform/environments/dev init -backend=false && terraform -chdir=infra/terraform/environments/dev test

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

  mock_data "aws_caller_identity" {
    defaults = {
      account_id = "123456789012"
    }
  }

  mock_data "aws_iam_policy_document" {
    defaults = {
      json = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"sts:AssumeRole\",\"Principal\":{\"Service\":\"ec2.amazonaws.com\"}}]}"
    }
  }
}

variables {
  permissions_boundary_arn      = "arn:aws:iam::123456789012:policy/scholarchain-dev-stack-boundary"
  image_tag                     = "abcdef1"
  snapshot_label                = "2026-09-01"
  deploy_trusted_principal_arns = ["arn:aws:iam::123456789012:role/deployer"]
}

run "overlapping_windows_are_accepted_and_published_as_an_output" {
  command = plan

  variables {
    graph_windows = "2015-2018,2019-2023,2015-2023"
  }

  assert {
    condition     = output.contract_outputs.graph_windows == "2015-2018,2019-2023,2015-2023"
    error_message = "The served windows (two consecutive windows and the full span, overlapping) reach the contract outputs."
  }
}

run "empty_windows_mean_not_set_here" {
  command = plan

  variables {
    graph_windows = ""
  }

  assert {
    condition     = output.contract_outputs.graph_windows == ""
    error_message = "An empty value means not set here: the windows may still come from extra_environment."
  }
}

run "a_reversed_window_is_refused" {
  command = plan

  variables {
    graph_windows = "2019-2015"
  }

  expect_failures = [var.graph_windows]
}

run "a_duplicate_window_is_refused" {
  command = plan

  variables {
    graph_windows = "2015-2018,2015-2018"
  }

  expect_failures = [var.graph_windows]
}

run "a_malformed_window_is_refused" {
  command = plan

  variables {
    graph_windows = "2015-2018, 2019-2023"
  }

  expect_failures = [var.graph_windows]
}

run "more_than_64_windows_are_refused" {
  command = plan

  variables {
    graph_windows = join(",", [for y in range(1950, 2015) : "${y}-${y}"])
  }

  expect_failures = [var.graph_windows]
}

# Retrieval-evaluation route flag (Phase 15 D-03): false by default, true only on the api task.
run "evaluation_route_is_off_by_default_and_set_on_the_api_only" {
  command = plan

  assert {
    condition     = var.services_evaluation_enabled == false && output.evaluation_flag_by_service.api == "false" && output.evaluation_flag_by_service.worker == null && output.evaluation_flag_by_service.embedder == null && output.evaluation_flag_by_service.loader == null
    error_message = "services_evaluation_enabled defaults to false and the variable reaches the api task only."
  }
}

run "evaluation_route_on_sets_the_api_task_only" {
  command = plan

  variables {
    services_evaluation_enabled = true
  }

  assert {
    condition     = output.evaluation_flag_by_service.api == "true" && output.evaluation_flag_by_service.worker == null && output.evaluation_flag_by_service.embedder == null && output.evaluation_flag_by_service.loader == null
    error_message = "services_evaluation_enabled = true sets SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED=true on the api task and on no other task."
  }
}
