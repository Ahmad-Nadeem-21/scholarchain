#!/usr/bin/env bash
# Stub terraform for scripts/tests/run-fixtures.sh. Makes no call to anything. Logs its arguments.
printf 'terraform %s\n' "$*" >>"${STUB_LOG:?}"

chdir=""
sub=""
for a in "$@"; do
  case "$a" in
    -chdir=*) chdir="${a#-chdir=}" ;;
    -*) ;;
    *)
      if [ -z "$sub" ]; then sub="$a"; fi
      ;;
  esac
done
if [ -n "$chdir" ]; then
  cd "$chdir" || exit 1
fi

is_destroy=0
n_targets=0
for a in "$@"; do
  case "$a" in
    -destroy) is_destroy=1 ;;
    -target=*) n_targets=$((n_targets + 1)) ;;
  esac
done

destroy_text() {
  local v="${STUB_DESTROY_VARIANT:-}"
  if [ -z "$v" ]; then
    if [ "$n_targets" -gt 0 ]; then v=session; else v=full; fi
  fi
  printf 'Terraform will perform the following actions:\n\n'
  local addrs=(
    'module.stack.module.ecs.aws_ecs_service.api'
    'module.stack.module.alb.aws_lb.this'
    'module.stack.module.neptune.aws_neptune_cluster.this'
    'module.stack.module.network.aws_vpc_endpoint.interface["ssm"]'
  )
  case "$v" in
    session-with-data) addrs+=('module.stack.module.dynamodb.aws_dynamodb_table.durable_unprotected["run-ledger"]') ;;
    full)
      addrs+=('module.stack.module.data_lake.aws_s3_bucket.unprotected["raw"]' 'module.stack.module.data_lake.aws_s3_bucket.unprotected["curated"]'
        'module.stack.module.data_lake.aws_s3_bucket.unprotected["artifact"]' 'module.stack.module.kms.aws_kms_key.unprotected[0]')
      ;;
    full-missing-bucket)
      # the plan does not destroy the curated bucket
      addrs+=('module.stack.module.data_lake.aws_s3_bucket.unprotected["raw"]' 'module.stack.module.data_lake.aws_s3_bucket.unprotected["artifact"]'
        'module.stack.module.kms.aws_kms_key.unprotected[0]')
      ;;
    full-trailing-outputs)
      # the curated bucket is NOT destroyed, and the plan ends with a destroyed bucket followed by an
      # outputs section that has a key named bucket (review 03 nit)
      addrs+=('module.stack.module.kms.aws_kms_key.unprotected[0]' 'module.stack.module.data_lake.aws_s3_bucket.unprotected["raw"]'
        'module.stack.module.data_lake.aws_s3_bucket.unprotected["artifact"]')
      ;;
    outside) addrs+=('aws_budgets_budget.stray') ;;
  esac
  local x b
  for x in "${addrs[@]}"; do
    b=""
    case "$x" in
      *'aws_s3_bucket.unprotected["raw"]') b="scholarchain-dev-raw-111122223333" ;;
      *'aws_s3_bucket.unprotected["curated"]') b="scholarchain-dev-bounded-curated-111122223333" ;;
      *'aws_s3_bucket.unprotected["artifact"]') b="scholarchain-dev-bounded-artifact-111122223333" ;;
    esac
    printf '  # %s will be destroyed\n  - resource "x" "y" {\n' "$x"
    if [ -n "$b" ]; then
      printf '      - bucket                      = "%s" -> null\n      - bucket_domain_name          = "%s.s3.amazonaws.com" -> null\n' "$b" "$b"
    fi
    printf '    }\n\n'
  done
  if [ "$v" = create ]; then
    printf '  # module.stack.module.ecs.aws_ecs_service.worker will be created\n  + resource "x" "y" {\n    }\n\n'
  fi
  printf 'Plan: 0 to add, 0 to change, %s to destroy.\n' "${#addrs[@]}"
  if [ "$v" = full-trailing-outputs ]; then
    printf '\nChanges to Outputs:\n  - bucket = "scholarchain-dev-bounded-curated-111122223333" -> null\n'
  fi
}

plan_text() {
  if [ "$is_destroy" = 1 ]; then
    destroy_text
    return 0
  fi
  case "${STUB_PLAN_VARIANT:-changes}" in
    none)
      printf 'No changes. Your infrastructure matches the configuration.\n'
      ;;
    stateful-destroy)
      cat <<'EOF'
Terraform will perform the following actions:

  # module.stack.module.dynamodb.aws_dynamodb_table.durable_unprotected["run-ledger"] must be replaced
-/+ resource "aws_dynamodb_table" "durable_unprotected" {
    }

  # module.stack.module.iam.aws_iam_role.api will be created
  + resource "aws_iam_role" "api" {
    }

  # module.stack.module.messaging.aws_sqs_queue.embedding will be created
  + resource "aws_sqs_queue" "embedding" {
    }

  # module.stack.module.ecs.aws_ecs_service.api will be created
  + resource "aws_ecs_service" "api" {
    }

Plan: 4 to add, 0 to change, 1 to destroy.
EOF
      ;;
    *)
      cat <<'EOF'
Terraform will perform the following actions:

  # module.stack.module.iam.aws_iam_role.api will be created
  + resource "aws_iam_role" "api" {
    }

  # module.stack.module.dynamodb.aws_dynamodb_table.durable_unprotected["run-ledger"] will be created
  + resource "aws_dynamodb_table" "durable_unprotected" {
    }

  # module.stack.module.neptune.aws_neptune_cluster.this will be created
  + resource "aws_neptune_cluster" "this" {
    }

  # module.stack.module.alb.aws_lb_listener_rule.forward["/v1/*"] will be updated in-place
  ~ resource "aws_lb_listener_rule" "forward" {
    }

Plan: 3 to add, 1 to change, 0 to destroy.
EOF
      ;;
  esac
}

case "$sub" in
  version)
    printf 'Terraform v1.10.5\non stub_amd64\n'
    ;;
  init | validate)
    printf 'stub terraform %s ok\n' "$sub"
    ;;
  plan)
    out=""
    for a in "$@"; do
      case "$a" in -out=*) out="${a#-out=}" ;; esac
    done
    [ -n "$out" ] || {
      echo "stub: plan needs -out" >&2
      exit 1
    }
    mkdir -p "$(dirname "$out")"
    plan_text >"$out"
    plan_text
    if [ "${STUB_PLAN_VARIANT:-changes}" = none ]; then
      exit 0
    fi
    exit 2
    ;;
  state)
    # Only the read-only form `state list` is answered.
    if [ "${2:-}" = list ] || [ "${3:-}" = list ]; then
      if [ "${STUB_STATE_SESSION_AFTER:-0}" = 1 ]; then
        printf '%s\n' 'module.stack.module.data_lake.aws_s3_bucket.unprotected["raw"]' 'module.stack.module.kms.aws_kms_key.unprotected[0]'
      elif [ "${STUB_STATE_EMPTY:-0}" != 1 ]; then
        printf '%s\n' \
          'module.stack.module.ecs.aws_ecs_cluster.this' \
          'module.stack.module.neptune.aws_neptune_cluster.this' \
          'module.stack.module.network.aws_vpc.this' \
          'module.stack.module.data_lake.aws_s3_bucket.unprotected["raw"]' \
          'module.stack.module.kms.aws_kms_key.unprotected[0]' \
          'module.stack.data.aws_caller_identity.current'
      fi
    else
      echo "stub: only state list is supported" >&2
      exit 1
    fi
    ;;
  show)
    # The last argument is the plan file (path relative to the -chdir directory).
    file="${*: -1}"
    case " $* " in
      *" -json "*)
        # infra-a12: the JSON plan. Default: the real definition is UNKNOWN until apply (as on every session create plan)
        # and the dev root output pipeline_definition_render holds the placeholder render. Variants:
        # STUB_SM_KNOWN, STUB_SM_TWO (known definitions), STUB_SM_NONE (no state machine), STUB_SM_NORENDER (no render).
        DEFA='{\"StartAt\":\"A\",\"States\":{\"A\":{\"Type\":\"Succeed\"}}}'
        DEFB='{\"StartAt\":\"B\",\"States\":{\"B\":{\"Type\":\"Succeed\"}}}'
        RENDER="\"$DEFA\""
        [ "${STUB_SM_NORENDER:-0}" != 1 ] || RENDER=null
        if [ "${STUB_SM_NONE:-0}" = 1 ]; then
          RC='{"type":"aws_s3_bucket","change":{"actions":["create"],"after":{}}}'
        elif [ "${STUB_SM_TWO:-0}" = 1 ]; then
          RC="{\"type\":\"aws_sfn_state_machine\",\"change\":{\"actions\":[\"create\"],\"after\":{\"definition\":\"$DEFA\"}}},{\"type\":\"aws_sfn_state_machine\",\"change\":{\"actions\":[\"delete\"],\"after\":null}},{\"type\":\"aws_sfn_state_machine\",\"change\":{\"actions\":[\"update\"],\"after\":{\"definition\":\"$DEFB\"}}}"
        elif [ "${STUB_SM_KNOWN:-0}" = 1 ]; then
          RC="{\"type\":\"aws_sfn_state_machine\",\"change\":{\"actions\":[\"create\"],\"after\":{\"definition\":\"$DEFA\"}}}"
        else
          RC='{"type":"aws_sfn_state_machine","change":{"actions":["create"],"after":{"definition":null}}}'
        fi
        if [ "${STUB_SM_NORENDER:-0}" = 1 ]; then
          printf '{"resource_changes":[%s],"output_changes":{}}
' "$RC"
        else
          printf '{"resource_changes":[%s],"output_changes":{"pipeline_definition_render":{"actions":["create"],"after":%s}}}
' "$RC" "$RENDER"
        fi
        ;;
      *) cat "$file" ;;
    esac
    ;;
  apply)
    if [ "${STUB_APPLY_FAIL:-0}" = 1 ]; then
      echo "stub: apply failed" >&2
      exit 1
    fi
    printf 'Apply complete! Resources: 3 added, 1 changed, 0 destroyed.\n'
    ;;
  output)
    cat <<EOF
{
  "alb_dns_name": "internal-scholarchain-dev-alb-123.us-east-1.elb.amazonaws.com",
  "alb_listener_port": 80,
  "api_service_name": "scholarchain-dev-bounded-api",
  "artifact_bucket_name": "scholarchain-dev-bounded-artifact-111122223333",
  "curated_bucket_name": "scholarchain-dev-bounded-curated-111122223333",
  "raw_bucket_name": "scholarchain-dev-raw-111122223333",
  "demo_access_instance_id": "i-0123456789abcdef0",
  "ecr_repository_url": "111122223333.dkr.ecr.us-east-1.amazonaws.com/scholarchain-dev-services",
  "ecs_cluster_name": "scholarchain-dev-bounded",
  "emr_code_prefix_uri": "s3://scholarchain-dev-bounded-artifact-111122223333/emr-code/env=dev/scope=bounded/",
  "emr_max_total_instances": ${STUB_EMR_MAX:-5},
  "pipeline_state_machine_arn": "arn:aws:states:us-east-1:111122223333:stateMachine:scholarchain-dev-bounded-pipeline",
  "smoke_token_secret_arn": "arn:aws:secretsmanager:us-east-1:111122223333:secret:scholarchain/dev/smoke-token-AbCdEf",
  "loader_task_definition_arns": {
    "graph": "arn:aws:ecs:us-east-1:111122223333:task-definition/scholarchain-dev-bounded-graph-loader:3",
    "run": "arn:aws:ecs:us-east-1:111122223333:task-definition/scholarchain-dev-bounded-run-loader:3",
    "vector": "arn:aws:ecs:us-east-1:111122223333:task-definition/scholarchain-dev-bounded-vector-loader:3"
  },
  "loader_subnet_ids": [
    "subnet-0aaa1111",
    "subnet-0bbb2222"
  ],
  "loader_security_group_id": "sg-0123456789abcdef0",
  "role_arns": {
    "api": "arn:aws:iam::111122223333:role/scholarchain-dev-bounded-api",
    "deploy": null
  },
  "emr_log_uri": "s3://scholarchain-dev-bounded-artifact-111122223333/logs/env=dev/scope=bounded/emr/",
  "graph_windows": "2015-2018,2019-2023,2015-2023",
  "enqueue_task_definition_family": "scholarchain-dev-bounded-enqueue",
  "enqueue_container_name": "enqueue",
  "graph_count_task_definition_family": "scholarchain-dev-bounded-graph-count",
  "graph_count_container_name": "graph-count",
  "embedder_service_name": "scholarchain-dev-bounded-embedder",
  "worker_service_name": "scholarchain-dev-bounded-embedding-worker"
}
EOF
    ;;
  *)
    printf 'stub terraform: unhandled subcommand %s\n' "$sub" >&2
    ;;
esac
