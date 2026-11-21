#!/usr/bin/env bash
# Stub aws CLI for scripts/tests/run-fixtures.sh. Makes no call to anything. Logs its arguments.
printf 'aws %s\n' "$*" >>"${STUB_LOG:?}"

svc="${1:-}"
op="${2:-}"
sha="${STUB_IMAGE_TAG:-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa}"
repo="111122223333.dkr.ecr.us-east-1.amazonaws.com/scholarchain-dev-services"
digest="sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

# STUB_FAIL="route53 kms" makes those services answer AccessDenied (never sts).
case " ${STUB_FAIL:-} " in
  *" $svc "*)
    echo "An error occurred (AccessDenied) when calling the $op operation" >&2
    exit 254
    ;;
esac

service_name=""
prev=""
for a in "$@"; do
  if [ "$prev" = "--services" ]; then service_name="$a"; fi
  prev="$a"
done

case "$svc $op" in
  "sts get-caller-identity")
    printf '%s\t%s\n' "${STUB_ACCOUNT:-111122223333}" "${STUB_CALLER_ARN:-arn:aws:sts::111122223333:assumed-role/scholarchain-dev-tf-apply/stub-session}"
    ;;
  "iam get-policy")
    if [ "${STUB_IAM_MISSING:-0}" = 1 ]; then
      echo "An error occurred (NoSuchEntity)" >&2
      exit 254
    fi
    echo "scholarchain-dev-stack-boundary"
    ;;
  "ecr describe-images")
    if [ "${STUB_ECR_EXISTS:-0}" = 1 ] || [ -f "${STUB_STATE_DIR:?}/pushed" ]; then
      echo "$digest"
    else
      echo "An error occurred (ImageNotFoundException)" >&2
      exit 254
    fi
    ;;
  "ecr get-login-password")
    echo "STUB-ECR-PASSWORD"
    ;;
  "ecs wait")
    ;;
  "ecs describe-services")
    desired="${STUB_DESIRED:-2}"
    running="$desired"
    # The embedder scales from zero by design (Phase 15 D-03): desired 0 unless the test says otherwise.
    case "$service_name" in
      *embedder*)
        desired="${STUB_EMBEDDER_DESIRED:-0}"
        running="${STUB_EMBEDDER_RUNNING:-$desired}"
        ;;
    esac
    printf 'arn:aws:ecs:us-east-1:111122223333:task-definition/%s:7\t%s\t%s\tCOMPLETED\n' "$service_name" "$desired" "$running"
    ;;
  "ecs describe-task-definition")
    if [ "${STUB_TD_WRONG_IMAGE:-0}" = 1 ]; then
      echo "$repo:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
    else
      echo "$repo:$sha"
    fi
    ;;
  "ecs list-tasks")
    case "$*" in
      *--family*)
        # Loader idle check (fixture load): a task is "running" only when the test says so.
        if [ -n "${STUB_LOADER_RUNNING:-}" ]; then echo "arn:aws:ecs:us-east-1:111122223333:task/scholarchain-dev-bounded/running0001"; else echo "None"; fi
        ;;
      *) echo "arn:aws:ecs:us-east-1:111122223333:task/scholarchain-dev-bounded/0123456789abcdef" ;;
    esac
    ;;
  "ecs run-task")
    # Records the overrides file content (the loader command) and answers with a task ARN that
    # carries the loader role, so describe-tasks can answer per role.
    ovr=""
    prev=""
    for a in "$@"; do
      [ "$prev" = "--overrides" ] && ovr="${a#file://}"
      prev="$a"
    done
    role="$(grep -o '"name":"[a-z]*-loader"' "$ovr" 2>/dev/null | sed -e 's/"name":"//; s/-loader"//' | head -n 1)"
    if [ -z "$role" ] && grep -q '"name":"enqueue"' "$ovr" 2>/dev/null; then role=enqueue; fi
    if [ -z "$role" ] && grep -q '"name":"graph-count"' "$ovr" 2>/dev/null; then role=count; fi
    cat "$ovr" >>"${STUB_STATE_DIR:?}/runtask-overrides.txt" 2>/dev/null || true
    if [ "${STUB_RUNTASK_FAIL:-0}" = 1 ]; then
      printf 'None\tRESOURCE:FARGATE\n'
    else
      printf 'arn:aws:ecs:us-east-1:111122223333:task/scholarchain-dev-bounded/%s0001\tNone\n' "$role"
    fi
    ;;
  "ecs describe-tasks")
    case "$*" in
      *lastStatus*) echo "${STUB_LOADER_STATUS:-STOPPED}" ;;
      *containers\[0\].exitCode*)
        trole="$(printf '%s' "$*" | grep -o 'task/scholarchain-dev-bounded/[a-z]*0001' | sed -e 's|.*/||; s/0001$//')"
        case "$trole" in
          run) echo "${STUB_EXIT_RUN:-0}" ;;
          graph) echo "${STUB_EXIT_GRAPH:-0}" ;;
          vector) echo "${STUB_EXIT_VECTOR:-0}" ;;
          enqueue) echo "${STUB_EXIT_ENQUEUE:-0}" ;;
          count) echo "${STUB_EXIT_COUNT:-0}" ;;
          *) echo "None" ;;
        esac
        ;;
      *stoppedReason*) echo "Essential container in task exited" ;;
      *startedAt*) echo "2026-11-06T10:00:00+00:00" ;;
      *stoppedAt*) echo "2026-11-06T10:01:00+00:00" ;;
      *) echo "$digest" ;;
    esac
    ;;
  "s3api put-object")
    key=""
    prev=""
    for a in "$@"; do
      [ "$prev" = "--key" ] && key="$a"
      prev="$a"
    done
    printf '%s\n' "$key" >>"${STUB_STATE_DIR:?}/puts.txt"
    echo '"stub-etag"'
    ;;
  "s3api list-objects-v2")
    echo "${STUB_LISTED_KEYS:-None}"
    ;;
  "cloudwatch get-metric-data")
    echo '{"MetricDataResults": []}'
    ;;
  "cloudwatch describe-alarms")
    printf '%s\n' "${STUB_ALARMS:-}"
    ;;
  "secretsmanager get-secret-value")
    printf '%s\n' "${STUB_TOKEN:?}"
    ;;
  "s3api head-object")
    # Test hook (13-I2-R2 M1): STUB_AWS_HOOK names a script run on every head-object call. The jar
    # check sits between the template checksum and the substitution of prepare, so the hook models
    # a concurrent writer swapping the template between the two.
    if [ -n "${STUB_AWS_HOOK:-}" ] && [ -f "$STUB_AWS_HOOK" ]; then
      bash "$STUB_AWS_HOOK" >/dev/null 2>&1 || true
    fi
    if [ -n "${STUB_PKG_MANIFEST:-}" ]; then
      # Answer with the sha256 recorded for the key's file name in a package manifest.
      key=""
      prev=""
      for a in "$@"; do
        [ "$prev" = "--key" ] && key="$a"
        prev="$a"
      done
      line="$(grep -F "/${key##*/}" "$STUB_PKG_MANIFEST" | head -n 1 || true)"
      if [ -n "$line" ]; then
        line="${line#*=}"
        echo "${line%% *}"
        exit 0
      fi
    fi
    if [ -n "${STUB_S3_EXISTS_SHA:-}" ]; then
      echo "$STUB_S3_EXISTS_SHA"
    else
      echo "An error occurred (404) when calling the HeadObject operation: Not Found" >&2
      exit 254
    fi
    ;;
  "stepfunctions validate-state-machine-definition")
    # infra-a12: the read-only definition check. STUB_VALIDATE_FAIL=1 answers a diagnostic.
    [ -z "${STUB_VALIDATE_RC:-}" ] || exit "$STUB_VALIDATE_RC"
    if [ "${STUB_VALIDATE_FAIL:-0}" = 1 ]; then
      case "$*" in
        *"diagnostics[]"*) printf "ERROR	SCHEMA_VALIDATION_FAILED	Field 'TimeoutSeconds' is not supported	at /States/RunHadoopSizes
" ;;
        *) printf 'FAIL	1
' ;;
      esac
    else
      printf 'OK	0
'
    fi
    ;;
  "s3 cp")
    # Test hook (infra-a6): `aws s3 cp <uri> -` answers with the file STUB_S3_CP_FILE (a load report); any other copy is silent.
    if [ "${!#}" = "-" ] && [ -n "${STUB_S3_CP_FILE:-}" ]; then cat "$STUB_S3_CP_FILE"; fi
    # infra-a7: a download (`aws s3 cp s3://... <local file>`) writes the file STUB_S3_CP_FILE there.
    if [ "${!#}" != "-" ] && [ -n "${STUB_S3_CP_FILE:-}" ] && case "$3" in s3://*) true ;; *) false ;; esac; then cp "$STUB_S3_CP_FILE" "${!#}"; fi
    ;;
  "s3 ls")
    case "$*" in
      *--summarize*)
        printf '2026-11-03 10:00:00        123 a.txt\n\nTotal Objects: %s\n   Total Size: %s\n' "${STUB_BUCKET_OBJECTS:-4}" "${STUB_BUCKET_BYTES:-2048}"
        ;;
      *) printf '                           PRE run=run_v1_abc/\n                           PRE other/\n' ;;
    esac
    ;;
  "resourcegroupstaggingapi get-resources")
    if [ -f "${STUB_STATE_DIR:?}/tagged.txt" ]; then
      cat "$STUB_STATE_DIR/tagged.txt"
    else
      printf '%s\t' arn:aws:s3:::scholarchain-dev-raw-111122223333 arn:aws:s3:::scholarchain-dev-bounded-curated-111122223333 \
        arn:aws:s3:::scholarchain-dev-bounded-artifact-111122223333 arn:aws:kms:us-east-1:111122223333:key/key-1111 \
        arn:aws:dynamodb:us-east-1:111122223333:table/scholarchain-dev-run-ledger \
        arn:aws:iam::111122223333:role/scholarchain-dev-tf-apply arn:aws:iam::111122223333:role/scholarchain-dev-tf-cleanup \
        arn:aws:iam::111122223333:policy/scholarchain-dev-stack-boundary arn:aws:budgets::111122223333:budget/scholarchain-project-budget
      printf '\n'
    fi
    ;;
  "kms describe-key") printf '%s\t%s\n' "${STUB_KMS_STATE:-Enabled}" "${STUB_KMS_DELETION:-None}" ;;
  "ec2 describe-vpcs")
    if [ "${STUB_VPCS_NONE:-0}" != 1 ]; then echo "vpc-0abc"; fi
    ;;
  "route53 list-hosted-zones")
    if [ -n "${STUB_ZONES:-}" ]; then printf '%b\n' "$STUB_ZONES"; fi
    ;;
  "route53 get-hosted-zone")
    if [ "$*" = "${*/Z111AAAAA/}" ]; then echo "vpc-other"; else echo "vpc-0abc"; fi
    ;;
  "logs describe-log-groups")
    prefix=""
    prev=""
    for a in "$@"; do
      if [ "$prev" = "--log-group-name-prefix" ]; then prefix="$a"; fi
      prev="$a"
    done
    for g in ${STUB_LOGGROUPS:-}; do
      case "$g" in "$prefix"*) printf '%s\t' "$g" ;; esac
    done
    printf '\n'
    ;;
  "ecr describe-repositories")
    if [ "${STUB_ECR_REPO:-1}" = 1 ]; then echo "scholarchain-dev-services"; fi
    ;;
  "ecr list-images") echo 3 ;;
  "rds describe-db-clusters") if [ -n "${STUB_NEPTUNE:-}" ]; then printf '%b\n' "$STUB_NEPTUNE"; fi ;;
  "rds describe-db-cluster-snapshots") if [ -n "${STUB_SNAPSHOTS:-}" ]; then printf '%b\n' "$STUB_SNAPSHOTS"; fi ;;
  "emr describe-cluster") printf '%s\n' "${STUB_EMR_STATE:-TERMINATED}" ;;
  "stepfunctions list-executions")
    if [ "${STUB_SFN_GONE:-0}" = 1 ]; then echo "An error occurred (StateMachineDoesNotExist) when calling the ListExecutions operation" >&2; exit 254; fi
    if [ "${STUB_SFN_LIST_FAIL:-0}" = 1 ]; then echo "An error occurred (AccessDeniedException) when calling the ListExecutions operation" >&2; exit 254; fi
    if [ -n "${STUB_SFN_RUNNING:-}" ]; then printf '%s\n' "$STUB_SFN_RUNNING"; fi
    ;;
  "stepfunctions describe-state-machine")
    if [ "${STUB_SFN_GONE:-0}" = 1 ]; then echo "StateMachineDoesNotExist" >&2; exit 254; fi
    echo "arn:aws:states:us-east-1:111122223333:stateMachine:scholarchain-dev-bounded-pipeline"
    ;;
  "emr list-clusters")
    # The running-work gate asks for [Id,Status.State,Name]; the inventory for [Id,Name,Status.State].
    case "$*" in
      *"[Id,Status.State,Name]"*) if [ -n "${STUB_EMR_GATE:-}" ]; then printf '%b\n' "$STUB_EMR_GATE"; fi ;;
      *) if [ -n "${STUB_EMR:-}" ]; then printf '%b\n' "$STUB_EMR"; fi ;;
    esac
    ;;
  "secretsmanager list-secrets") if [ -n "${STUB_SECRETS:-}" ]; then printf '%b\n' "$STUB_SECRETS"; fi ;;
  "s3api list-object-versions")
    bucket=""
    prev=""
    for a in "$@"; do
      if [ "$prev" = "--bucket" ]; then bucket="$a"; fi
      prev="$a"
    done
    emptied=0
    if [ -f "${STUB_STATE_DIR:?}/emptied-$bucket" ] || [ "${STUB_BUCKETS_EMPTY:-0}" = 1 ]; then emptied=1; fi
    case "$*" in
      *"Versions[0].Key"*)
        if [ "$emptied" = 1 ]; then printf 'None\tNone\n'; else printf 'a.txt\tNone\n'; fi
        ;;
      *"Objects: Versions"*)
        if [ "$emptied" = 1 ]; then
          echo '{"Objects": null, "Quiet": true}'
        else
          echo '{"Objects": [{"Key": "a.txt", "VersionId": "v1"}], "Quiet": true}'
        fi
        ;;
      *) echo '{"Objects": null, "Quiet": true}' ;;
    esac
    ;;
  "s3api delete-objects")
    bucket=""
    prev=""
    for a in "$@"; do
      if [ "$prev" = "--bucket" ]; then bucket="$a"; fi
      prev="$a"
    done
    if [ "${STUB_DELETE_ERRORS:-0}" = 1 ]; then
      echo '{"Errors": [{"Code": "AccessDenied"}]}'
    else
      : >"${STUB_STATE_DIR:?}/emptied-$bucket"
      echo '{}'
    fi
    ;;
  "stepfunctions start-execution")
    if [ "${STUB_START_FAIL:-0}" = 1 ]; then
      echo "An error occurred (AccessDeniedException)" >&2
      exit 254
    fi
    name=""
    infile=""
    prev=""
    for a in "$@"; do
      [ "$prev" = "--name" ] && name="$a"
      [ "$prev" = "--input" ] && infile="${a#file://}"
      prev="$a"
    done
    printf 'stub start-execution input-bytes=%s\n' "$(wc -c <"$infile" 2>/dev/null | tr -d '[:space:]')" >>"$STUB_LOG"
    echo "arn:aws:states:us-east-1:111122223333:execution:scholarchain-dev-bounded-pipeline:$name"
    ;;
  "stepfunctions describe-execution")
    case "$*" in
      *"--query status"*) echo "${STUB_SFN_STATUS:-SUCCEEDED}" ;;
      *"--query output"*) echo '{"clusterH":{"ClusterId":"j-HHHH1111AAAA"},"clusterS":{"ClusterId":"j-SSSS2222BBBB"}}' ;;
      *"--query startDate"*) echo "2026-11-03T10:00:00+00:00" ;;
      *"--query stopDate"*) echo "2026-11-03T11:00:00+00:00" ;;
      *"--query error"*) echo "ScholarChainPipelineFailed" ;;
      *"--query cause"*) printf 'A pipeline stage failed; see the execution history.\nSecond line\n' ;;
    esac
    ;;
  "ssm start-session")
    exec sleep 300
    ;;
  *)
    printf 'stub aws: unhandled %s %s\n' "$svc" "$op" >&2
    ;;
esac
