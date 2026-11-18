#!/usr/bin/env bash
# cleanup-lib.sh -- inventory, classification, diff and bucket emptying for scripts/cleanup.sh.
# Owner: infra-engineer (scripts/**). Sourced after scripts/lib/common.sh; never run on its own.
# Every AWS call here is a read, except cl_empty_bucket (delete-objects), which only cleanup.sh
# calls, behind its terminal, token and role gates. The fixture suite also calls it directly
# against a stub aws.

# shellcheck shell=bash
# shellcheck disable=SC2086,SC2046,SC2034
# (word splitting of the small, validated id lists is intended in this file)

CL_ITEMS=""
CL_SECTIONS=""
CL_ERR=""
CL_ENV_VPCS=""
CL_ACCEPT=()
CL_ZONE_ACK=()
# The hourly modules (infra/terraform/README.md "Session teardown").
CL_SESSION_MODULES=(
  module.stack.module.demo_access module.stack.module.ecs module.stack.module.alb
  module.stack.module.pipeline module.stack.module.monitoring module.stack.module.neptune
  module.stack.module.network
)
# Types a session teardown must never destroy: the data tier stays (README "Session teardown").
CL_DATA_TYPES='aws_s3_bucket|aws_dynamodb_table|aws_s3vectors_vector_bucket|aws_s3vectors_index|aws_kms_key|aws_ecr_repository|aws_secretsmanager_secret|aws_sqs_queue'
CL_MANDATORY_SECTIONS="state tagged-resources hosted-zones"

cl_init() {
  CL_ERR="$(mktemp)"
  sc_on_cleanup "rm -f '$CL_ERR'"
}

cl_in_list() { # cl_in_list <needle> <list...>
  local n="$1" x
  shift
  for x in "$@"; do
    [ "$x" != "$n" ] || return 0
  done
  return 1
}

cl_mark() { CL_SECTIONS+="$1"$'\t'"$2"$'\t'"$3"$'\n'; }
cl_add() { CL_ITEMS+="$1"$'\t'"$2"$'\t'"${3:-}"$'\n'; }

# cl_try <section> <var> <read-only command...>: one section call. A failure marks the section
# UNKNOWN (never silently empty) and the output variable stays empty.
cl_try() {
  local sec="$1" var="$2"
  shift 2
  if [ "$SC_DRY_RUN" = 1 ]; then
    sc_dry_print "$@"
    printf -v "$var" '%s' ""
    return 0
  fi
  # Local names carry a prefix: printf -v must write the CALLER's variable, not a shadow.
  local __cl_out="" __cl_rc=0 __cl_n=1 __cl_why
  while :; do
    __cl_rc=0
    __cl_out="$(sc_timeout "$SC_AWS_TIMEOUT_S" "$@" 2>"$CL_ERR" </dev/null)" || __cl_rc=$?
    [ "$__cl_rc" -ne 0 ] || break
    if [ "$__cl_rc" -eq 124 ] || [ "$__cl_rc" -eq 137 ] || [ "$__cl_n" -ge 2 ]; then
      break
    fi
    __cl_n=$((__cl_n + 1))
    sleep 2
  done
  if [ "$__cl_rc" -ne 0 ]; then
    __cl_why="$(head -n 1 "$CL_ERR" | tr '\t\r' '  ' | cut -c1-160)"
    cl_mark "$sec" UNKNOWN "exit $__cl_rc: ${__cl_why:-no message}"
    sc_warn "inventory section '$sec' is UNKNOWN (exit $__cl_rc): ${__cl_why:-no message}"
    printf -v "$var" '%s' ""
    return 0
  fi
  cl_mark "$sec" OK ""
  printf -v "$var" '%s' "$__cl_out"
}

# cl_words <text>: split whitespace separated text (tabs from --output text) into lines.
cl_words() { printf '%s\n' "$1" | tr '\t ' '\n\n' | sed '/^$/d;/^None$/d'; }

# cl_inventory <outdir> <label> <env-dir>: writes <outdir>/<label>-inventory.tsv and
# <label>-sections.tsv. Read-only. Dry-run prints the commands and writes nothing.
cl_inventory() {
  local outdir="$1" label="$2" envdir="$3"
  CL_ITEMS="" CL_SECTIONS="" CL_ENV_VPCS=""
  local out="" a b c d name key line

  sc_step "inventory-$label"
  sc_backend_args
  cl_try state-init out terraform -chdir="$envdir" init -input=false -no-color -lockfile=readonly "${SC_BACKEND_ARGS[@]}"
  cl_try state out terraform -chdir="$envdir" state list
  while IFS= read -r line; do
    case "$line" in "" | data.* | *.data.*) continue ;; esac
    cl_add state "$line"
  done <<<"$out"

  cl_try tagged-resources out aws resourcegroupstaggingapi get-resources \
    --tag-filters "Key=Project,Values=scholarchain" "Key=Environment,Values=$SC_ENV" \
    --query 'ResourceTagMappingList[].ResourceARN' --output text
  local arns
  arns="$(cl_words "$out" | grep '^arn:' | sort -u || true)"
  while IFS= read -r line; do
    [ -n "$line" ] || continue
    cl_add tagged "$line"
    case "$line" in
      arn:aws:s3:::*)
        name="${line#arn:aws:s3:::}"
        cl_try bucket-stats out aws s3 ls "s3://$name" --recursive --summarize
        a="$(printf '%s\n' "$out" | sed -n -E 's/^[[:space:]]*Total Objects:[[:space:]]*([0-9]+).*$/\1/p' | head -n 1)"
        b="$(printf '%s\n' "$out" | sed -n -E 's/^[[:space:]]*Total Size:[[:space:]]*([0-9]+).*$/\1/p' | head -n 1)"
        cl_add bucket "$name" "objects=${a:-unknown} bytes=${b:-unknown}"
        ;;
      arn:aws:elasticmapreduce:*:cluster/*)
        # Phase 15 backlog 8d: a terminated cluster stays in the tagging listing for weeks, so the
        # listing proves nothing. The state comes from describe-cluster (TERMINATED = expected).
        key="${line##*/}"
        cl_try emr-describe out aws emr describe-cluster --cluster-id "$key" --query 'Cluster.Status.State' --output text
        cl_add emrcluster "$key" "state=$(cl_words "$out" | head -n 1 | sed 's/^$/unknown/')"
        ;;
      arn:aws:kms:*:key/*)
        key="${line##*/}"
        cl_try kms-keys out aws kms describe-key --key-id "$key" --query 'KeyMetadata.[KeyState,DeletionDate]' --output text
        read -r a b <<<"$out" || true
        cl_add kms "$key" "state=${a:-unknown} deletion=${b:-None}"
        ;;
    esac
  done <<<"$arns"

  cl_try env-vpcs out aws ec2 describe-vpcs \
    --filters "Name=tag:Project,Values=scholarchain" "Name=tag:Environment,Values=$SC_ENV" \
    --query 'Vpcs[].VpcId' --output text
  CL_ENV_VPCS="$(cl_words "$out" | tr '\n' ' ')"
  for a in $CL_ENV_VPCS; do cl_add vpc "$a"; done

  cl_try hosted-zones out aws route53 list-hosted-zones --query 'HostedZones[].[Id,Name,Config.PrivateZone]' --output text
  while IFS=$'\t' read -r a b c; do
    [ -n "$a" ] || continue
    a="${a##*/}"
    cl_try zone-vpcs d aws route53 get-hosted-zone --id "$a" --query 'VPCs[].VPCId' --output text
    local assoc=foreign v
    for v in $(cl_words "$d"); do
      case " $CL_ENV_VPCS " in *" $v "*) assoc=env-vpc ;; esac
    done
    cl_add zone "$a" "name=$b private=$c vpcs=$(cl_words "$d" | tr '\n' ',' | sed 's/,$//') assoc=$assoc"
  done <<<"$out"

  local p
  for p in "/scholarchain/$SC_ENV/" "/aws/vendedlogs/states/scholarchain-$SC_ENV-" "/aws/neptune/scholarchain-$SC_ENV-"; do
    cl_try log-groups out aws logs describe-log-groups --log-group-name-prefix "$p" --query 'logGroups[].logGroupName' --output text
    for a in $(cl_words "$out"); do cl_add loggroup "$a"; done
  done

  cl_try ecr-repository out aws ecr describe-repositories \
    --query "repositories[?repositoryName=='scholarchain-${SC_ENV}-services'].repositoryName" --output text
  if [ -n "$(cl_words "$out")" ]; then
    cl_try ecr-images a aws ecr list-images --repository-name "scholarchain-${SC_ENV}-services" --query 'length(imageIds)' --output text
    cl_add ecr "scholarchain-${SC_ENV}-services" "images=${a:-unknown}"
  fi

  cl_try neptune-clusters out aws rds describe-db-clusters \
    --query "DBClusters[?starts_with(DBClusterIdentifier,'scholarchain-${SC_ENV}-')].[DBClusterIdentifier,Status]" --output text
  while IFS=$'\t' read -r a b; do [ -z "$a" ] || cl_add neptune "$a" "status=$b"; done <<<"$out"
  cl_try neptune-snapshots out aws rds describe-db-cluster-snapshots \
    --query "DBClusterSnapshots[?starts_with(DBClusterSnapshotIdentifier,'scholarchain-${SC_ENV}-')].[DBClusterSnapshotIdentifier,SnapshotType,Status]" --output text
  while IFS=$'\t' read -r a b c; do [ -z "$a" ] || cl_add snapshot "$a" "type=$b status=$c"; done <<<"$out"
  cl_try emr-clusters out aws emr list-clusters --active \
    --query "Clusters[?starts_with(Name,'scholarchain-${SC_ENV}-')].[Id,Name,Status.State]" --output text
  while IFS=$'\t' read -r a b c; do [ -z "$a" ] || cl_add emr "$a" "name=$b state=$c"; done <<<"$out"
  cl_try secrets out aws secretsmanager list-secrets --include-planned-deletion \
    --filters "Key=name,Values=scholarchain/${SC_ENV}/" --query 'SecretList[].[Name,DeletedDate]' --output text
  while IFS=$'\t' read -r a b; do [ -z "$a" ] || cl_add secret "$a" "deleted=${b:-None}"; done <<<"$out"

  if [ "$SC_DRY_RUN" = 1 ]; then
    sc_info "dry-run: would write $outdir/$label-inventory.tsv and $outdir/$label-sections.tsv"
    return 0
  fi
  printf '%s' "$CL_ITEMS" | sort -u | sed '/^$/d' >"$outdir/$label-inventory.tsv"
  printf '%s' "$CL_SECTIONS" | sort -u | sed '/^$/d' >"$outdir/$label-sections.tsv"
  sc_info "wrote $outdir/$label-inventory.tsv ($(wc -l <"$outdir/$label-inventory.tsv" | tr -d '[:space:]') items) and $label-sections.tsv"
}

# cl_unknown_sections <sections-file> [mandatory-only]: names of UNKNOWN sections.
cl_unknown_sections() {
  local f="$1" only="${2:-}" name st
  [ -f "$f" ] || return 0
  while IFS=$'\t' read -r name st _; do
    [ "$st" = UNKNOWN ] || continue
    if [ -n "$only" ]; then
      case " $CL_MANDATORY_SECTIONS " in *" $name "*) ;; *) continue ;; esac
    fi
    printf '%s\n' "$name"
  done <"$f" | sort -u
}

# cl_kind_sections <kind>: the inventory sections whose success decides whether items of that kind
# are listed. If any of them is UNKNOWN in the AFTER listing, a missing item is UNVERIFIED, never
# REMOVED (review 02, M3).
cl_kind_sections() {
  case "$1" in
    state) printf '%s' "state-init state" ;;
    tagged) printf '%s' "tagged-resources" ;;
    bucket) printf '%s' "tagged-resources bucket-stats" ;;
    kms) printf '%s' "tagged-resources kms-keys" ;;
    emrcluster) printf '%s' "tagged-resources emr-describe" ;;
    vpc) printf '%s' "env-vpcs" ;;
    zone) printf '%s' "hosted-zones zone-vpcs" ;;
    loggroup) printf '%s' "log-groups" ;;
    ecr) printf '%s' "ecr-repository ecr-images" ;;
    neptune) printf '%s' "neptune-clusters" ;;
    snapshot) printf '%s' "neptune-snapshots" ;;
    emr) printf '%s' "emr-clusters" ;;
    secret) printf '%s' "secrets" ;;
    *) printf '%s' "" ;;
  esac
}

# cl_unknown_feeding <kind> <space separated unknown section names>: prints the UNKNOWN sections
# that feed this kind (empty when the kind is fully verified).
cl_unknown_feeding() {
  local kind="$1" unknown=" $2 " s out=""
  for s in $(cl_kind_sections "$kind"); do
    case "$unknown" in *" $s "*) out+="$s " ;; esac
  done
  printf '%s' "${out% }"
}

# cl_foreign_zones <inventory-file>: hosted zones not associated with the environment's VPC and not
# acknowledged by --acknowledge-zone (README R9).
cl_foreign_zones() {
  local kind id detail
  while IFS=$'\t' read -r kind id detail; do
    [ "$kind" = zone ] || continue
    case "$detail" in *"assoc=env-vpc"*) continue ;; esac
    cl_in_list "$id" ${CL_ZONE_ACK[@]+"${CL_ZONE_ACK[@]}"} && continue
    printf '%s %s\n' "$id" "$detail"
  done <"$1"
}

cl_session_target() { # is this state address inside a session teardown module?
  local m
  for m in "${CL_SESSION_MODULES[@]}"; do
    case "$1" in "$m" | "$m".* | "$m"\[*) return 0 ;; esac
  done
  return 1
}

# cl_is_final_snapshot <id> <detail>: the final Neptune snapshot kept by an S1 session teardown (modules/neptune names it
# <cluster identifier>-final-<UTC time>, the cluster identifier being scholarchain-<env>-<scope>-graph; type manual).
cl_is_final_snapshot() {
  case "$1" in
    "scholarchain-$SC_ENV-"*"-graph-final-"[0-9]*) ;;
    *) return 1 ;;
  esac
  case "$2" in
    "type=manual "*) return 0 ;;
    *) return 1 ;;
  esac
}

# cl_final_snapshots <inventory file>: "<id><TAB><detail>" of every final Neptune snapshot in an inventory.
cl_final_snapshots() {
  local kind id detail
  while IFS=$'\t' read -r kind id detail; do
    [ "$kind" = snapshot ] || continue
    if cl_is_final_snapshot "$id" "$detail"; then printf '%s\t%s\n' "$id" "$detail"; fi
  done <"$1"
}

CL_CLASS=""
CL_REASON=""
declare -A CL_AFTER=()

# cl_classify <mode> <kind> <id> <detail>: sets CL_CLASS (EXPECTED|UNEXPECTED) and CL_REASON.
cl_classify() {
  local mode="$1" kind="$2" id="$3" detail="$4" svc d
  CL_CLASS=UNEXPECTED
  CL_REASON="not expected to remain"
  if cl_in_list "$id" ${CL_ACCEPT[@]+"${CL_ACCEPT[@]}"}; then
    CL_CLASS=EXPECTED CL_REASON="accepted by the operator (--accept-remaining)"
    return 0
  fi
  case "$kind" in
    state)
      if [ "$mode" = session ]; then
        if cl_session_target "$id"; then
          CL_REASON="a resource of a session-teardown module is still in state"
        else
          CL_CLASS=EXPECTED CL_REASON="retained by design: session teardown keeps the data tier"
        fi
      else
        CL_REASON="still in the Terraform state after a full destroy"
      fi
      ;;
    tagged)
      case "$id" in
        arn:aws:iam::*:role/scholarchain-"$SC_ENV"-tf-apply | arn:aws:iam::*:role/scholarchain-"$SC_ENV"-tf-cleanup)
          CL_CLASS=EXPECTED CL_REASON="bootstrap-owned identity (bootstrap/ is never touched by cleanup)"
          return 0
          ;;
        arn:aws:iam::*:policy/scholarchain-"$SC_ENV"-stack-boundary)
          CL_CLASS=EXPECTED CL_REASON="bootstrap-owned permissions boundary"
          return 0
          ;;
        arn:aws:budgets::*)
          CL_CLASS=EXPECTED CL_REASON="bootstrap-owned project budget"
          return 0
          ;;
        arn:aws:elasticmapreduce:*:cluster/*)
          d="${CL_AFTER["emrcluster|${id##*/}"]:-}"
          case "$d" in "state=TERMINATED" | "state=TERMINATED_WITH_ERRORS")
            CL_CLASS=EXPECTED CL_REASON="EMR cluster confirmed ${d#state=} by describe-cluster (tagging keeps terminated clusters listed)"
            return 0
            ;;
          esac
          CL_REASON="EMR cluster state is ${d:-unread}, not TERMINATED: stop or terminate it first"
          return 0
          ;;
        arn:aws:kms:*:key/*)
          d="${CL_AFTER["kms|${id##*/}"]:-}"
          case "$d" in *"state=PendingDeletion"*)
            CL_CLASS=EXPECTED CL_REASON="KMS key pending deletion (${d#*deletion=})"
            return 0
            ;;
          esac
          ;;
        arn:aws:secretsmanager:*)
          if [ "${CL_SECRETS_ALL_PENDING:-0}" = 1 ]; then
            CL_CLASS=EXPECTED CL_REASON="secret scheduled for deletion"
            return 0
          fi
          ;;
        arn:aws:rds:*:cluster-snapshot:*)
          # The final snapshot carries the cluster's tags (copy_tags_to_snapshot), so the tag index lists it too.
          d="${CL_AFTER["snapshot|${id##*:}"]:-}"
          if cl_is_final_snapshot "${id##*:}" "$d"; then
            if [ "$mode" = session ]; then
              CL_CLASS=EXPECTED CL_REASON="retained by design: the final Neptune snapshot of a session teardown, kept for the next session to restore (Phase 15 D-08 item 1)"
            else
              CL_REASON="the final Neptune snapshot is not in the Terraform state, so the full teardown does not delete it: delete it with the human command printed by 'plan --mode full', or name it with --accept-remaining"
            fi
            return 0
          fi
          ;;
      esac
      svc="$(printf '%s' "$id" | cut -d: -f3)"
      if [ "$mode" = session ]; then
        case "$svc" in
          s3 | dynamodb | s3vectors | kms | ecr | secretsmanager | sqs | sns | logs | iam | cloudwatch)
            CL_CLASS=EXPECTED CL_REASON="retained by design: session teardown keeps the data tier and its roles"
            ;;
          *) CL_REASON="a $svc resource of the environment still exists after a session teardown" ;;
        esac
      else
        CL_REASON="a $svc resource of the environment still exists (the tag index is eventually consistent: re-run report later)"
      fi
      ;;
    zone)
      if cl_in_list "$id" ${CL_ZONE_ACK[@]+"${CL_ZONE_ACK[@]}"}; then
        CL_CLASS=EXPECTED CL_REASON="hosted zone acknowledged by the operator (README R9)"
      else
        CL_REASON="hosted zone remains (README R9)"
      fi
      ;;
    kms)
      case "$detail" in
        *"state=PendingDeletion"*) CL_CLASS=EXPECTED CL_REASON="KMS key pending deletion (${detail#*deletion=})" ;;
        *)
          if [ "$mode" = session ]; then
            CL_CLASS=EXPECTED CL_REASON="retained by design: session teardown keeps the data tier"
          else
            CL_REASON="KMS key is not pending deletion"
          fi
          ;;
      esac
      ;;
    bucket | ecr)
      if [ "$mode" = session ]; then
        CL_CLASS=EXPECTED CL_REASON="retained by design: session teardown keeps the data tier ($detail)"
      else
        CL_REASON="data tier resource remains after a full destroy ($detail)"
      fi
      ;;
    loggroup)
      case "$id" in
        "/scholarchain/$SC_ENV/"* | "/aws/vendedlogs/states/scholarchain-$SC_ENV-"*)
          if [ "$mode" = session ]; then
            CL_CLASS=EXPECTED CL_REASON="retained by design: observability log groups stay in a session teardown"
          else
            CL_REASON="log group remains after a full destroy"
          fi
          ;;
        *) CL_REASON="log group not managed by this stack (created by a service); review it, then --accept-remaining" ;;
      esac
      ;;
    secret)
      case "$detail" in
        *"deleted=None"*)
          if [ "$mode" = session ]; then
            CL_CLASS=EXPECTED CL_REASON="retained by design: session teardown keeps the data tier"
          else
            CL_REASON="secret is not scheduled for deletion"
          fi
          ;;
        *) CL_CLASS=EXPECTED CL_REASON="secret scheduled for deletion (${detail#*deleted=})" ;;
      esac
      ;;
    emrcluster)
      case "$detail" in
        "state=TERMINATED" | "state=TERMINATED_WITH_ERRORS") CL_CLASS=EXPECTED CL_REASON="EMR cluster confirmed ${detail#state=} by describe-cluster" ;;
        *) CL_REASON="EMR cluster is not terminated ($detail)" ;;
      esac
      ;;
    snapshot)
      # Phase 15 D-08 item 1: the final Neptune snapshot that an S1 session teardown takes (the cluster was created with
      # keep_final_snapshot = true), kept for the next session to restore. It is not in the Terraform state, so no
      # teardown of any mode deletes it. Only a MANUAL snapshot named <cluster identifier>-final-<UTC time> is expected.
      if cl_is_final_snapshot "$id" "$detail"; then
        if [ "$mode" = session ]; then
          CL_CLASS=EXPECTED
          CL_REASON="retained by design: the final Neptune snapshot of a session teardown, kept for the next session to restore (Phase 15 D-08 item 1); a session teardown never deletes it and a full cleanup lists it for deletion ($detail)"
        else
          CL_REASON="the final Neptune snapshot is not in the Terraform state, so the full teardown does not delete it: delete it with the human command printed by 'plan --mode full', or name it with --accept-remaining ($detail)"
        fi
      else
        CL_REASON="a Neptune snapshot that is not a manual final snapshot of this environment's graph is still present ($detail)"
      fi
      ;;
    neptune | emr | vpc) CL_REASON="a billing or network resource ($kind) is still present" ;;
  esac
  return 0
}

# cl_diff <mode> <before.tsv> <after.tsv> <report-file> [after-sections.tsv]: prints REMOVED /
# REMAINS / UNEXPECTED / UNVERIFIED. Sets CL_N_REMOVED, CL_N_REMAINS, CL_N_UNEXPECTED and
# CL_N_UNVERIFIED. Everything not on the allowlist is UNEXPECTED. A before-item that is missing from
# the after listing is REMOVED only when every after-section that feeds its kind was read; otherwise
# it is UNVERIFIED (the absence could be a failed or denied call).
cl_diff() {
  local mode="$1" before="$2" after="$3" report="$4" sections="${5:-}" kind id detail k line unk unknown_all=""
  declare -A B=()
  CL_AFTER=()
  CL_N_REMOVED=0 CL_N_REMAINS=0 CL_N_UNEXPECTED=0 CL_N_UNVERIFIED=0
  if [ -n "$sections" ]; then
    unknown_all="$(cl_unknown_sections "$sections" | tr '\n' ' ')"
  fi
  CL_SECRETS_ALL_PENDING=0
  local secrets=0 pending=0
  while IFS=$'\t' read -r kind id detail; do
    [ -n "$kind" ] || continue
    B["$kind|$id"]="$detail"
  done <"$before"
  while IFS=$'\t' read -r kind id detail; do
    [ -n "$kind" ] || continue
    CL_AFTER["$kind|$id"]="$detail"
    if [ "$kind" = secret ]; then
      secrets=$((secrets + 1))
      case "$detail" in *"deleted=None"*) ;; *) pending=$((pending + 1)) ;; esac
    fi
  done <"$after"
  if [ "$secrets" -gt 0 ] && [ "$secrets" = "$pending" ]; then CL_SECRETS_ALL_PENDING=1; fi
  : >"$report"
  while IFS= read -r k; do
    [ -n "$k" ] || continue
    kind="${k%%|*}"
    id="${k#*|}"
    if [ -z "${CL_AFTER[$k]+x}" ]; then
      unk="$(cl_unknown_feeding "$kind" "$unknown_all")"
      if [ -n "$unk" ]; then
        CL_N_UNVERIFIED=$((CL_N_UNVERIFIED + 1))
        line="UNVERIFIED $kind $id | not in the after listing, but section(s) $unk could not be read: removal is not proven"
      else
        CL_N_REMOVED=$((CL_N_REMOVED + 1))
        line="REMOVED    $kind $id"
      fi
    else
      cl_classify "$mode" "$kind" "$id" "${CL_AFTER[$k]}"
      if [ "$CL_CLASS" = EXPECTED ]; then
        CL_N_REMAINS=$((CL_N_REMAINS + 1))
        line="REMAINS    $kind $id | $CL_REASON"
      else
        CL_N_UNEXPECTED=$((CL_N_UNEXPECTED + 1))
        line="UNEXPECTED $kind $id | $CL_REASON"
      fi
    fi
    printf '%s\n' "$line" >>"$report"
    printf '::diff:: %s\n' "$line"
  done < <(printf '%s\n' "${!B[@]}" | sort)
  while IFS= read -r k; do
    [ -n "$k" ] || continue
    [ -z "${B[$k]+x}" ] || continue
    kind="${k%%|*}"
    id="${k#*|}"
    cl_classify "$mode" "$kind" "$id" "${CL_AFTER[$k]}"
    if cl_in_list "$id" ${CL_ACCEPT[@]+"${CL_ACCEPT[@]}"}; then
      CL_N_REMAINS=$((CL_N_REMAINS + 1))
      line="REMAINS    $kind $id | new since the before inventory, $CL_REASON"
    else
      CL_N_UNEXPECTED=$((CL_N_UNEXPECTED + 1))
      line="UNEXPECTED $kind $id | appeared after the before inventory ($CL_REASON)"
    fi
    printf '%s\n' "$line" >>"$report"
    printf '::diff:: %s\n' "$line"
  done < <(printf '%s\n' "${!CL_AFTER[@]}" | sort)
  printf 'counts removed=%s remains=%s unexpected=%s unverified=%s\n' "$CL_N_REMOVED" "$CL_N_REMAINS" "$CL_N_UNEXPECTED" "$CL_N_UNVERIFIED" >>"$report"
}

# cl_bucket_is_empty <bucket>: read-only. 0 when no object version and no delete marker exists.
cl_bucket_is_empty() {
  local r
  r="$(sc_timeout "$SC_AWS_TIMEOUT_S" aws s3api list-object-versions --bucket "$1" --max-items 1 \
    --query '[Versions[0].Key, DeleteMarkers[0].Key]' --output text </dev/null)" || return 2
  printf '%s' "$r" | grep -Eq '^None[[:space:]]+None$'
}

# cl_empty_bucket <bucket>: DESTRUCTIVE. Deletes every object version and delete marker of one
# bucket in batches of 1000 (the buckets are versioned). Called only by cleanup.sh after its gates.
cl_empty_bucket() {
  local b="$1" kind out n=0 max=20000 errs
  for kind in Versions DeleteMarkers; do
    while :; do
      n=$((n + 1))
      [ "$n" -le "$max" ] || sc_die "$SC_E_FAIL" "more than $max delete batches for $b: stopping (bounded)"
      out="$(sc_timeout "$SC_AWS_TIMEOUT_S" aws s3api list-object-versions --bucket "$b" --max-items 1000 \
        --query "{Objects: ${kind}[].{Key: Key, VersionId: VersionId}, Quiet: \`true\`}" --output json </dev/null)" ||
        sc_die "$SC_E_FAIL" "list-object-versions failed for $b"
      printf '%s' "$out" | grep -q '"Key"' || break
      printf '::exec:: aws s3api delete-objects --bucket %s --delete <batch %s of %s>\n' "$b" "$n" "$kind"
      errs="$(sc_timeout "$SC_AWS_TIMEOUT_S" aws s3api delete-objects --bucket "$b" --delete "$out" --output json </dev/null)" ||
        sc_die "$SC_E_FAIL" "delete-objects failed for $b"
      if printf '%s' "$errs" | grep -q '"Code"'; then
        sc_die "$SC_E_FAIL" "delete-objects reported errors for $b (first lines: $(printf '%s' "$errs" | head -n 6 | tr '\n' ' '))"
      fi
    done
  done
  if cl_bucket_is_empty "$b"; then
    printf '::check:: bucket-empty %s PASS\n' "$b"
  else
    sc_die "$SC_E_VERIFY" "bucket $b is not empty after emptying"
  fi
}
