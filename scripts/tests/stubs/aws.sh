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
    printf 'arn:aws:ecs:us-east-1:111122223333:task-definition/%s:7\t%s\t%s\tCOMPLETED\n' "$service_name" "$desired" "$desired"
    ;;
  "ecs describe-task-definition")
    if [ "${STUB_TD_WRONG_IMAGE:-0}" = 1 ]; then
      echo "$repo:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
    else
      echo "$repo:$sha"
    fi
    ;;
  "ecs list-tasks")
    echo "arn:aws:ecs:us-east-1:111122223333:task/scholarchain-dev-bounded/0123456789abcdef"
    ;;
  "ecs describe-tasks")
    echo "$digest"
    ;;
  "cloudwatch describe-alarms")
    printf '%s\n' "${STUB_ALARMS:-}"
    ;;
  "secretsmanager get-secret-value")
    printf '%s\n' "${STUB_TOKEN:?}"
    ;;
  "s3api head-object")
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
  "s3 cp") ;;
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
  "emr list-clusters") if [ -n "${STUB_EMR:-}" ]; then printf '%b\n' "$STUB_EMR"; fi ;;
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
