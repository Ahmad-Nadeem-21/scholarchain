#!/usr/bin/env bash
# fixture-load-lib.sh -- the smoke-fixture load of scripts/run-bounded-pipeline.sh (sourced, never run).
# Owner: infra-engineer (scripts/**). Phase 13 (13-I2 item 5, decisions D-02 item 7 scope (b),
# D-03 item 4). Defines fx_prepare and fx_start; the caller (run-bounded-pipeline.sh) owns the
# argument parsing and sets these variables first: SC_ENV SCOPE APPROVAL_REF FIXTURE_DIR_ARG
# OUTPUTS_FILE_ARG PREPARED_ARG APPROVED_BUNDLE LOADER_TIMEOUT_S POLL_S OPS.
#
# What the load does (two steps joined by an approval checksum, the same pattern as the pipeline):
#   load-fixture-prepare  local checks and read-only AWS (sts). Verifies the RETARGETED fixture copy
#                         against the committed fixture and writes an approval bundle.
#   load-fixture-start    (i) uploads the fixture run directory to exactly
#                         s3://<curated bucket>/graph/env=dev/scope=bounded/run=<run dir>/ with a
#                         SHA-256 recorded as object metadata, refusing any overwrite of different
#                         content; (ii) runs the three loader ECS one-off tasks in the order run,
#                         graph, vector, one at a time, refusing to start while another loader task
#                         of this environment is running, with a bounded wait for each.
#
# THE AWS WRITES of this part are s3:PutObject (conditional: If-None-Match) and ecs:RunTask. Nothing
# is ever deleted or stopped. Everything else is a read.

# shellcheck shell=bash
# shellcheck disable=SC2034
# (the FX_* variables are set here and read through indirect expansion or by the caller)

readonly FX_PLACEHOLDER_ROOT="s3://scholarchain-smoke-fixture/smoke"
readonly FX_SCHEMA="scholarchain-fixture-load-bundle/v1"
readonly FX_ROLES="run graph vector"
FX_COMMITTED_REL="modules/spark/src/test/resources/smoke-fixture"

# fx_sed_escape <text>: escape a literal for the left side of a sed s||| command.
fx_sed_escape() { printf '%s' "$1" | sed -e 's/[][\.*^$|/&]/\\&/g'; }

# fx_exit_meaning <code>: the loader exit-code table (modules/storage README, "Loader entry points").
fx_exit_meaning() {
  case "$1" in
    0) printf 'ok (or an unchanged rerun)' ;;
    2) printf 'configuration error (keys only)' ;;
    3) printf 'usage error' ;;
    4) printf 'adapters could not be built' ;;
    5) printf 'refused' ;;
    6) printf 'transient failure outlasted its bound (a rerun is safe)' ;;
    7) printf 'stale: another load moved the pointer (one load per scope at a time)' ;;
    8) printf 'no Parquet table reader linked in this build (13-S1 blocker 1)' ;;
    9) printf 'unexpected failure' ;;
    10) printf 'loaded, but the RunLedger record was not written (a rerun is safe)' ;;
    *) printf 'unknown exit code' ;;
  esac
}

# fx_clean <text>: one printable line, at most 500 characters (evidence text).
fx_clean() { printf '%s' "$1" | tr '\r\n\t' '   ' | tr -cd '[:print:]' | cut -c1-500; }

# fx_td_family <task definition ARN>: the family name (what list-tasks --family takes).
fx_td_family() {
  local a="${1#*:task-definition/}"
  printf '%s' "${a%%:*}"
}

# fx_read_outputs: sets FX_CURATED FX_CLUSTER FX_SUBNETS (space separated) FX_SG FX_TD_<ROLE>.
fx_read_outputs() {
  local outputs="${OUTPUTS_FILE_ARG:-$OPS/$SC_ENV/outputs.json}"
  FX_OUTPUTS="$outputs"
  FX_CURATED="<curated-bucket>"
  FX_CLUSTER="scholarchain-${SC_ENV}-bounded"
  FX_SUBNETS="<subnet-a> <subnet-b>"
  FX_SG="<loader-security-group>"
  FX_TD_run="arn:aws:ecs:${SC_REGION}:<account-id>:task-definition/scholarchain-${SC_ENV}-bounded-run-loader:1"
  FX_TD_graph="arn:aws:ecs:${SC_REGION}:<account-id>:task-definition/scholarchain-${SC_ENV}-bounded-graph-loader:1"
  FX_TD_vector="arn:aws:ecs:${SC_REGION}:<account-id>:task-definition/scholarchain-${SC_ENV}-bounded-vector-loader:1"
  if [ -f "$outputs" ]; then
    local role v subnets
    FX_CURATED="$(sc_json_get "$outputs" curated_bucket_name)"
    FX_CLUSTER="$(sc_json_get "$outputs" ecs_cluster_name)"
    FX_SG="$(sc_json_get "$outputs" loader_security_group_id)"
    subnets="$(sc_json_list_get "$outputs" loader_subnet_ids | tr '\n' ' ')"
    FX_SUBNETS="${subnets% }"
    [ -n "$FX_CURATED" ] && [ -n "$FX_CLUSTER" ] && [ -n "$FX_SG" ] && [ -n "$FX_SUBNETS" ] ||
      sc_die "$SC_E_REFUSED" "the outputs file $outputs lacks curated_bucket_name, ecs_cluster_name, loader_security_group_id or loader_subnet_ids (apply a Terraform version that outputs them)"
    for role in $FX_ROLES; do
      v="$(sc_json_nested_get "$outputs" loader_task_definition_arns "$role")"
      [ -n "$v" ] || sc_die "$SC_E_REFUSED" "the outputs file $outputs has no loader_task_definition_arns.$role"
      printf -v "FX_TD_$role" '%s' "$v"
    done
    sc_safe_token curated_bucket_name "$FX_CURATED"
    sc_safe_token ecs_cluster_name "$FX_CLUSTER"
    sc_safe_token loader_security_group_id "$FX_SG"
    sc_safe_token loader_subnet_ids "${FX_SUBNETS// /+}"
  elif [ "$SC_DRY_RUN" = 1 ]; then
    sc_warn "dry-run: outputs file $outputs not found; using placeholders"
  else
    sc_die "$SC_E_REFUSED" "outputs file $outputs not found (written by deploy.sh apply)"
  fi
  printf '%s' "$FX_CURATED" | grep -Eq "^scholarchain-${SC_ENV}-[a-z0-9.-]+$|^<curated-bucket>$" ||
    sc_die "$SC_E_REFUSED" "curated_bucket_name is not a scholarchain-${SC_ENV} bucket"
  for role in $FX_ROLES; do
    local td_var="FX_TD_$role"
    printf '%s' "${!td_var}" | grep -Eq "^arn:aws:ecs:${SC_REGION}:([0-9]{12}|<account-id>):task-definition/scholarchain-${SC_ENV}-[A-Za-z0-9_-]+:[0-9]+$" ||
      sc_die "$SC_E_REFUSED" "loader task definition for '$role' is not a scholarchain-${SC_ENV} task definition in ${SC_REGION}"
  done
  FX_TARGET_ROOT="s3://${FX_CURATED}/graph/env=${SC_ENV}/scope=${SCOPE}"
}

# fx_committed: sets FX_COMMITTED (dir), FX_RUN_DIR (name), FX_SUMS (file); validates SHA256SUMS.
fx_committed() {
  FX_COMMITTED="$SC_ROOT/$FX_COMMITTED_REL"
  FX_SUMS="$FX_COMMITTED/SHA256SUMS"
  [ -f "$FX_SUMS" ] || sc_die "$SC_E_REFUSED" "the committed fixture is missing: $FX_COMMITTED_REL/SHA256SUMS"
  local dirs n
  dirs="$(find "$FX_COMMITTED" -maxdepth 1 -type d -name 'run=*' | sed -e 's|.*/||')"
  n="$(printf '%s\n' "$dirs" | grep -c . || true)"
  [ "$n" = 1 ] || sc_die "$SC_E_REFUSED" "the committed fixture must hold exactly one run=... directory (found $n)"
  FX_RUN_DIR="$dirs"
  printf '%s' "$FX_RUN_DIR" | grep -Eq '^run=run_v1_[0-9a-f]{32}$' || sc_die "$SC_E_REFUSED" "unexpected fixture run directory name '$FX_RUN_DIR'"
  local line
  while IFS= read -r line; do
    printf '%s' "$line" | grep -Eq "^[0-9a-f]{64}  ${FX_RUN_DIR}/[A-Za-z0-9._=/-]+\$" ||
      sc_die "$SC_E_REFUSED" "SHA256SUMS holds a line that is not '<sha256>  ${FX_RUN_DIR}/<path>': ${line:0:80}"
    case "$line" in *..*) sc_die "$SC_E_REFUSED" "SHA256SUMS holds a path with '..'" ;; esac
  done <"$FX_SUMS"
}

# fx_verify_dir <fixture-dir>: the retargeted copy equals the committed fixture except that the
# placeholder root is replaced by the target root. Writes $FX_LIST (sha256  path of every local
# file, sorted). Refuses (exit 3) on any difference.
fx_verify_dir() {
  local fx="$1" run="$FX_RUN_DIR"
  [ -d "$fx" ] || sc_die "$SC_E_REFUSED" "--fixture-dir is not a directory: $fx"
  [ -z "$(find "$fx" -type l | head -n 1)" ] || sc_die "$SC_E_REFUSED" "the fixture directory holds a symbolic link (refused)"
  [ -z "$(find "$fx" ! -type f ! -type d | head -n 1)" ] || sc_die "$SC_E_REFUSED" "the fixture directory holds something that is neither a file nor a directory"
  # The layout SmokeFixtureGenerator.retarget writes: README.md and SHA256SUMS at the top next to
  # the run directory (13-I2-R1 M3). The two documents are verified, never uploaded.
  local top
  top="$(find "$fx" -mindepth 1 -maxdepth 1 | sed -e 's|.*/||' | LC_ALL=C sort | tr '\n' ' ')"
  [ "$top" = "README.md SHA256SUMS $run " ] || sc_die "$SC_E_REFUSED" "the fixture directory must contain exactly 'README.md', 'SHA256SUMS' and '$run' at its top level (found: ${top:-nothing}). Make the copy with SMOKE_FIXTURE_S3_ROOT and SMOKE_FIXTURE_OUT_DIR (see the fixture README)."

  sc_private_dir
  [ -f "$fx/SHA256SUMS" ] && [ -f "$fx/README.md" ] || sc_die "$SC_E_REFUSED" "README.md or SHA256SUMS is not a regular file"
  cmp -s "$fx/SHA256SUMS" "$FX_SUMS" || sc_die "$SC_E_REFUSED" "the SHA256SUMS of the fixture directory differs from the committed one"
  local doc_back="$SC_PRIV/readme.rev"
  sed -e "s|$(fx_sed_escape "$FX_TARGET_ROOT")|${FX_PLACEHOLDER_ROOT}|g" "$fx/README.md" >"$doc_back"
  cmp -s "$doc_back" "$FX_COMMITTED/README.md" || sc_die "$SC_E_REFUSED" "the README.md of the fixture directory differs from the committed one by more than the S3 root"
  printf '::check:: fixture-top-level-documents-equal-committed PASS (README.md, SHA256SUMS; not uploaded)\n'
  local want have
  want="$SC_PRIV/fixture-want.txt"
  have="$SC_PRIV/fixture-have.txt"
  awk '{print $2}' "$FX_SUMS" | LC_ALL=C sort >"$want"
  (cd "$fx" && find "$run" -type f | LC_ALL=C sort) >"$have"
  if ! cmp -s "$want" "$have"; then
    printf '::fail:: the file set of the fixture directory differs from the committed SHA256SUMS. Missing or extra:\n' >&2
    diff "$want" "$have" | head -n 10 >&2 || true
    sc_die "$SC_E_REFUSED" "fixture file set mismatch"
  fi
  printf '::check:: fixture-file-set-equals-committed PASS files=%s\n' "$(grep -c . "$want")"

  local esc_target esc_run_target tmp h_local h_back sums_hash path
  esc_target="$(fx_sed_escape "$FX_TARGET_ROOT")"
  tmp="$SC_PRIV/rev.tmp"
  FX_LIST="$SC_PRIV/fixture-files.sha256"
  : >"$FX_LIST"
  local retargeted=0 parquet=0
  while read -r sums_hash path; do
    h_local="$(sc_sha256 "$fx/$path")"
    if [ "$h_local" = "$sums_hash" ]; then
      :
    else
      case "$path" in
        *.parquet) sc_die "$SC_E_REFUSED" "Parquet file differs from the committed fixture: $path" ;;
      esac
      sed -e "s|${esc_target}|${FX_PLACEHOLDER_ROOT}|g" "$fx/$path" >"$tmp"
      h_back="$(sc_sha256 "$tmp")"
      [ "$h_back" = "$sums_hash" ] ||
        sc_die "$SC_E_REFUSED" "$path differs from the committed fixture by more than the S3 root (expected root $FX_TARGET_ROOT)"
      retargeted=$((retargeted + 1))
    fi
    case "$path" in *.parquet) parquet=$((parquet + 1)) ;; esac
    printf '%s  %s\n' "$h_local" "$path" >>"$FX_LIST"
  done <"$FX_SUMS"
  LC_ALL=C sort -k2 "$FX_LIST" -o "$FX_LIST"
  printf '::check:: fixture-parquet-equals-committed PASS parquet_files=%s\n' "$parquet"
  printf '::check:: fixture-text-differs-only-by-the-s3-root PASS retargeted_files=%s\n' "$retargeted"

  # The loaders require every manifest outputRoot to equal the location they read from.
  esc_run_target="${FX_TARGET_ROOT}/${run}"
  local m roots n_roots
  for m in neptune s3 s3vectors dynamodb; do
    [ -f "$fx/$run/load-manifests/$m.json" ] || sc_die "$SC_E_REFUSED" "missing $run/load-manifests/$m.json"
    roots="$(sed -n -E 's/.*"outputRoot"[[:space:]]*:[[:space:]]*"([^"]*)".*/\1/p' "$fx/$run/load-manifests/$m.json" | LC_ALL=C sort -u)"
    n_roots="$(printf '%s\n' "$roots" | grep -c . || true)"
    [ "$n_roots" = 1 ] && [ "$roots" = "$esc_run_target" ] ||
      sc_die "$SC_E_REFUSED" "$m.json outputRoot is not exactly $esc_run_target (found: $(printf '%s' "$roots" | tr '\n' ' '))"
  done
  printf '::check:: manifests-outputRoot-equals-target PASS root=%s\n' "$esc_run_target"
  # Only the files that are uploaded are scanned: the generator does not rewrite README.md (it keeps
  # the placeholder, and it was verified above by reverse substitution) (13-I2-R2 M3).
  if grep -rlq "scholarchain-smoke-fixture" "$fx/$run" 2>/dev/null; then
    sc_die "$SC_E_REFUSED" "the placeholder root scholarchain-smoke-fixture is still present in the uploaded fixture files ($run)"
  fi
  printf '::check:: placeholder-root-absent PASS\n'
}

# fx_prepare ------------------------------------------------------------------------------------
fx_prepare() {
  sc_step validate-approval
  [ -n "$FIXTURE_DIR_ARG" ] && [ -n "$APPROVAL_REF" ] || sc_usage_error "load-fixture-prepare needs --fixture-dir and --approval-ref"
  printf '%s' "$APPROVAL_REF" | grep -Eq '^[A-Za-z0-9._/#:-]{3,200}$' || sc_usage_error "--approval-ref: [A-Za-z0-9._/#:-], 3 to 200 characters"
  [ "$SC_ENV" = dev ] || sc_die "$SC_E_REFUSED" "the smoke fixture is loaded in dev only"
  [ "$SCOPE" = bounded ] || sc_die "$SC_E_REFUSED" "scope '$SCOPE' is refused: the fixture is loaded under scope=bounded only"

  sc_step git
  sc_require_tools git aws timeout
  sc_require_clean_tree
  local commit sha12
  commit="$(sc_git_sha)"
  sha12="${commit:0:12}"

  sc_step committed-fixture
  fx_committed
  sc_info "committed fixture: $FX_COMMITTED_REL/$FX_RUN_DIR"

  sc_step outputs
  fx_read_outputs

  sc_step verify-fixture-dir
  local fx
  fx="$(sc_abs_path "$FIXTURE_DIR_ARG")"
  fx="$(cd "$fx" 2>/dev/null && pwd)" || sc_die "$SC_E_REFUSED" "--fixture-dir not found: $FIXTURE_DIR_ARG"
  printf '%s' "$fx" | grep -Eq '^[A-Za-z0-9._/:@=+-]+$' || sc_die "$SC_E_REFUSED" "the fixture directory path has characters outside [A-Za-z0-9._/:@=+-] (no spaces): move the copy"
  fx_verify_dir "$fx"

  sc_step identity
  sc_aws_identity

  sc_step build-bundle
  local stamp name
  stamp="$(sc_utc_stamp)"
  name="${SC_ENV}-${sha12}-${stamp}"
  local dir="$OPS/$SC_ENV/fixture-load-$name"
  local role
  if [ "$SC_DRY_RUN" = 1 ]; then
    sc_info "dry-run: would write approved-bundle.txt and fixture-files.sha256 under $dir"
    sc_info "dry-run: target run location would be ${FX_TARGET_ROOT}/${FX_RUN_DIR}/ ; loaders in the order: $FX_ROLES"
    return 0
  fi
  mkdir -p "$dir"
  sc_require_plain_dir "$(sc_ops_base)" "$dir" "prepared directory"
  cp "$FX_LIST" "$dir/fixture-files.sha256"
  local list_sha
  list_sha="$(sc_sha256 "$dir/fixture-files.sha256")"
  {
    printf 'schema=%s\n' "$FX_SCHEMA"
    printf 'environment=%s\ncommit=%s\nexecution_name=%s\n' "$SC_ENV" "$commit" "$name"
    printf 'account=%s\nscope=%s\napproval_ref=%s\ncreated_utc=%s\n' "$SC_ACCOUNT" "$SCOPE" "$APPROVAL_REF" "$(sc_utc_iso)"
    printf 'fixture_dir=%s\nrun_dir=%s\nfixture_files_sha256=%s\nfixture_file_count=%s\n' "$fx" "$FX_RUN_DIR" "$list_sha" "$(grep -c . "$dir/fixture-files.sha256")"
    printf 'curated_bucket=%s\ntarget_root=%s\ntarget_run_uri=%s/%s\n' "$FX_CURATED" "$FX_TARGET_ROOT" "$FX_TARGET_ROOT" "$FX_RUN_DIR"
    printf 'cluster=%s\nsubnets=%s\nsecurity_group=%s\n' "$FX_CLUSTER" "${FX_SUBNETS// /+}" "$FX_SG"
    for role in $FX_ROLES; do
      local td_var="FX_TD_$role"
      printf 'task_definition_%s=%s\n' "$role" "${!td_var}"
    done
    printf 'loader_order=%s\nloader_timeout_s=%s\n' "${FX_ROLES// /,}" "$LOADER_TIMEOUT_S"
    printf 'run_loader_flags=--with-summary-texts\n'
  } >"$dir/approved-bundle.txt"
  local bundle_sha
  bundle_sha="$(sc_sha256 "$dir/approved-bundle.txt")"
  sc_step review
  while IFS= read -r line; do printf '::bundle:: %s\n' "$line"; done <"$dir/approved-bundle.txt"
  sc_info "the upload target is exactly ${FX_TARGET_ROOT}/${FX_RUN_DIR}/ ; the loaders run one at a time: $FX_ROLES"
  sc_info "prepared_dir=$dir bundle_sha256=$bundle_sha"
  sc_info "after the human approves: bash scripts/run-bounded-pipeline.sh load-fixture-start --env $SC_ENV --prepared-dir $dir --approved-bundle-sha256 $bundle_sha"
}

# fx_remote_sha <bucket> <key>: prints the sha256 metadata of an existing object, NONE for an
# object without it, or ABSENT. Any other failure is fatal.
fx_remote_sha() {
  local out="" rc=0 err="$SC_PRIV/head.err"
  out="$(sc_timeout "$SC_AWS_TIMEOUT_S" aws s3api head-object --bucket "$1" --key "$2" --query 'Metadata.sha256' --output text 2>"$err")" || rc=$?
  if [ "$rc" -eq 0 ]; then
    case "$out" in None | "" | null) printf 'NONE' ;; *) printf '%s' "$out" ;; esac
    return 0
  fi
  if [ "$rc" -eq 124 ] || [ "$rc" -eq 137 ]; then sc_die "$SC_E_TIMEOUT" "timed out: head-object $2"; fi
  if grep -Eq '404|Not Found|NoSuchKey' "$err"; then
    printf 'ABSENT'
    return 0
  fi
  sc_die "$SC_E_FAIL" "head-object failed for $2: $(fx_clean "$(cat "$err")")"
}

# fx_start --------------------------------------------------------------------------------------
fx_start() {
  sc_step prepared-dir
  [ -n "$PREPARED_ARG" ] && [ -n "$APPROVED_BUNDLE" ] || sc_usage_error "load-fixture-start needs --prepared-dir and --approved-bundle-sha256"
  sc_require_hex "$APPROVED_BUNDLE" "--approved-bundle-sha256" 64 64
  local dir="${PREPARED_ARG%/}"
  case "$dir" in
    *..*) sc_die "$SC_E_REFUSED" "--prepared-dir may not contain '..'" ;;
    "$OPS/$SC_ENV/fixture-load-"*) ;;
    *) sc_die "$SC_E_REFUSED" "--prepared-dir must be a directory under $OPS/$SC_ENV/ made by 'load-fixture-prepare'" ;;
  esac
  sc_require_plain_dir "$(sc_ops_base)" "$dir" "prepared directory"
  [ -f "$dir/approved-bundle.txt" ] && [ -f "$dir/fixture-files.sha256" ] || sc_die "$SC_E_REFUSED" "$dir is not a prepared fixture-load directory"

  sc_step snapshot
  sc_private_dir
  local snap="$SC_PRIV" b
  b="$snap/approved-bundle.txt"
  sc_snapshot_file "$dir/approved-bundle.txt" "$b"
  sc_snapshot_file "$dir/fixture-files.sha256" "$snap/fixture-files.sha256"

  sc_step gate-approval
  local bundle_now
  bundle_now="$(sc_sha256 "$b")"
  sc_info "bundle_sha256=$bundle_now approved=$APPROVED_BUNDLE"
  [ "$bundle_now" = "$APPROVED_BUNDLE" ] || sc_die "$SC_E_APPROVAL" "the bundle checksum is not the one the human approved"
  printf '::check:: bundle-checksum-approved PASS\n'
  [ "$(sc_kv_get "$b" schema)" = "$FX_SCHEMA" ] || sc_die "$SC_E_REFUSED" "unsupported bundle schema"
  [ "$(sc_kv_get "$b" environment)" = "$SC_ENV" ] || sc_die "$SC_E_REFUSED" "the prepared directory is for another environment"
  local commit name acct fxdir run_dir list_sha curated target_root target_run cluster subnets sg timeout_s
  commit="$(sc_kv_get "$b" commit)"
  name="$(sc_kv_get "$b" execution_name)"
  acct="$(sc_kv_get "$b" account)"
  fxdir="$(sc_kv_get "$b" fixture_dir)"
  run_dir="$(sc_kv_get "$b" run_dir)"
  list_sha="$(sc_kv_get "$b" fixture_files_sha256)"
  curated="$(sc_kv_get "$b" curated_bucket)"
  target_root="$(sc_kv_get "$b" target_root)"
  target_run="$(sc_kv_get "$b" target_run_uri)"
  cluster="$(sc_kv_get "$b" cluster)"
  subnets="$(sc_kv_get "$b" subnets)"
  sg="$(sc_kv_get "$b" security_group)"
  timeout_s="$(sc_kv_get "$b" loader_timeout_s)"
  printf '%s' "$name" | grep -Eq '^[A-Za-z0-9_-]{1,80}$' || sc_die "$SC_E_REFUSED" "bad name in the bundle"
  printf '%s' "$run_dir" | grep -Eq '^run=run_v1_[0-9a-f]{32}$' || sc_die "$SC_E_REFUSED" "bad run directory in the bundle"
  [ "$target_root" = "s3://${curated}/graph/env=${SC_ENV}/scope=bounded" ] || sc_die "$SC_E_REFUSED" "the target root in the bundle is not s3://<curated>/graph/env=${SC_ENV}/scope=bounded"
  [ "$target_run" = "${target_root}/${run_dir}" ] || sc_die "$SC_E_REFUSED" "the target run location in the bundle is inconsistent"
  printf '%s' "$curated" | grep -Eq "^scholarchain-${SC_ENV}-[a-z0-9.-]+\$" || sc_die "$SC_E_REFUSED" "the curated bucket in the bundle is not a scholarchain-${SC_ENV} bucket"
  printf '%s' "$timeout_s" | grep -Eq '^[1-9][0-9]{0,3}$' && [ "$timeout_s" -le 7200 ] || sc_die "$SC_E_REFUSED" "bad loader timeout in the bundle (1 to 7200 seconds)"
  [ "$(sc_kv_get "$b" run_loader_flags)" = "--with-summary-texts" ] || sc_die "$SC_E_REFUSED" "the bundle does not record run_loader_flags=--with-summary-texts (re-run load-fixture-prepare)"
  sc_safe_token fixture_dir "$fxdir"
  sc_safe_token cluster "$cluster"
  sc_safe_token subnets "$subnets"
  sc_safe_token security_group "$sg"
  [ "$(sc_sha256 "$snap/fixture-files.sha256")" = "$list_sha" ] || sc_die "$SC_E_APPROVAL" "fixture-files.sha256 changed after prepare"
  printf '::check:: file-list-matches-bundle PASS\n'

  sc_step gate-fixture-files
  [ -d "$fxdir" ] || sc_die "$SC_E_REFUSED" "the fixture directory of the bundle is gone: $fxdir"
  local sha path n_files=0
  while read -r sha path; do
    case "$path" in "$run_dir"/*) ;; *) sc_die "$SC_E_REFUSED" "file list holds a path outside $run_dir: $path" ;; esac
    case "$path" in *..*) sc_die "$SC_E_REFUSED" "file list holds a path with '..'" ;; esac
    [ -f "$fxdir/$path" ] && [ ! -L "$fxdir/$path" ] || sc_die "$SC_E_APPROVAL" "fixture file missing or a link since prepare: $path"
    # Copy ONCE into the private directory and hash the COPY: the upload reads the copy (13-I2-R1 n1).
    mkdir -p "$snap/files/${path%/*}"
    cp "$fxdir/$path" "$snap/files/$path"
    [ "$(sc_sha256 "$snap/files/$path")" = "$sha" ] || sc_die "$SC_E_APPROVAL" "fixture file changed since prepare: $path"
    n_files=$((n_files + 1))
  done <"$snap/fixture-files.sha256"
  printf '::check:: fixture-files-unchanged-since-prepare PASS files=%s\n' "$n_files"

  sc_step gate-git
  sc_require_tools git aws timeout
  sc_require_clean_tree
  [ "$(sc_git_sha)" = "$commit" ] || sc_die "$SC_E_APPROVAL" "HEAD is not the commit the load was prepared for ($commit)"
  printf '::check:: head-equals-prepared-commit PASS\n'

  sc_step identity
  sc_aws_identity
  if [ "$SC_DRY_RUN" != 1 ]; then
    [ "$SC_ACCOUNT" = "$acct" ] || sc_die "$SC_E_APPROVAL" "the caller's account is not the prepared account"
  fi

  local key_prefix="${target_run#s3://"$curated"/}"
  local role td_var td family running

  sc_step precheck-remote
  if [ "$SC_DRY_RUN" = 1 ]; then
    sc_dry_print aws s3api list-objects-v2 --bucket "$curated" --prefix "${key_prefix}/" --query 'Contents[].Key' --output text
    sc_dry_print aws s3api head-object --bucket "$curated" --key "${key_prefix}/<file>" --query Metadata.sha256 --output text
  else
    local listing present=0 absent=0 extra=0
    listing="$(sc_retry_read_out aws s3api list-objects-v2 --bucket "$curated" --prefix "${key_prefix}/" --query 'Contents[].Key' --output text)"
    [ "$listing" != "None" ] || listing=""
    # Keys under the run prefix that are not fixture files make the prefix a different run.
    local k
    for k in $listing; do
      if ! awk -v want="${run_dir}/${k#"${key_prefix}"/}" 'BEGIN { f = 1 } $2 == want { f = 0 } END { exit f }' "$snap/fixture-files.sha256"; then
        extra=$((extra + 1))
      fi
    done
    [ "$extra" -eq 0 ] || sc_die "$SC_E_REFUSED" "$extra object(s) already under ${target_run}/ are not files of this fixture: refusing to mix runs"
    : >"$snap/to-upload.txt"
    local rsha
    while read -r sha path; do
      rsha="$(fx_remote_sha "$curated" "${key_prefix}/${path#"$run_dir"/}")"
      case "$rsha" in
        ABSENT)
          absent=$((absent + 1))
          printf '%s  %s\n' "$sha" "$path" >>"$snap/to-upload.txt"
          ;;
        "$sha") present=$((present + 1)) ;;
        *) sc_die "$SC_E_REFUSED" "S3 already holds ${path} with different content (metadata sha256 ${rsha:0:16}...): refusing to overwrite" ;;
      esac
    done <"$snap/fixture-files.sha256"
    printf '::check:: no-overwrite-of-different-content PASS already_identical=%s to_upload=%s\n' "$present" "$absent"
  fi

  sc_step precheck-loaders-idle
  for role in $FX_ROLES; do
    td_var="task_definition_$role"
    td="$(sc_kv_get "$b" "$td_var")"
    printf '%s' "$td" | grep -Eq "^arn:aws:ecs:${SC_REGION}:[0-9]{12}:task-definition/scholarchain-${SC_ENV}-[A-Za-z0-9_-]+:[0-9]+\$" ||
      sc_die "$SC_E_REFUSED" "bad $td_var in the bundle"
    family="$(fx_td_family "$td")"
    if [ "$SC_DRY_RUN" = 1 ]; then
      sc_dry_print aws ecs list-tasks --cluster "$cluster" --family "$family" --desired-status RUNNING --query taskArns --output text
      continue
    fi
    running="$(sc_retry_read_out aws ecs list-tasks --cluster "$cluster" --family "$family" --desired-status RUNNING --query 'taskArns' --output text)"
    case "$running" in
      "" | None) ;;
      *) sc_die "$SC_E_REFUSED" "a $role loader task of this environment is already running ($(fx_clean "$running")): one load per scope at a time" ;;
    esac
  done
  printf '::check:: no-loader-task-running PASS\n'

  sc_step upload
  local uploaded=0 skipped=0
  if [ "$SC_DRY_RUN" = 1 ]; then
    sc_dry_print aws s3api put-object --bucket "$curated" --key "${key_prefix}/<file>" --body "<file>" --metadata "sha256=<sha256>" --checksum-algorithm SHA256 --if-none-match '*'
    sc_info "dry-run: would upload the $n_files fixture files not yet in S3 (identical objects are skipped, different ones refuse)"
  else
    while read -r sha path; do
      # Upload the private COPY, re-hashed right before the put (the copy was made at the gate).
      [ "$(sc_sha256 "$snap/files/$path")" = "$sha" ] || sc_die "$SC_E_APPROVAL" "the private copy of a fixture file changed during the upload: $path"
      sc_timeout "$SC_AWS_TIMEOUT_S" aws s3api put-object --bucket "$curated" --key "${key_prefix}/${path#"$run_dir"/}" \
        --body "$(sc_native_path "$snap/files/$path")" --metadata "sha256=$sha" --checksum-algorithm SHA256 --if-none-match '*' \
        --query ETag --output text >/dev/null </dev/null ||
        sc_die "$SC_E_FAIL" "put-object failed for $path (an object created meanwhile is refused by If-None-Match; rerun load-fixture-prepare)"
      uploaded=$((uploaded + 1))
    done <"$snap/to-upload.txt"
    skipped=$((n_files - uploaded))
    sc_info "uploaded=$uploaded skipped_identical=$skipped target=${target_run}/"
  fi

  sc_step loaders
  local extra_flag extra_text network_file="$snap/network.json" overrides_file cname rc_line task_arn reason status exit_code stopped_reason t_start t_stop
  local subnets_json="" s
  for s in ${subnets//+/ }; do subnets_json+="\"$s\","; done
  subnets_json="[${subnets_json%,}]"
  printf '{"awsvpcConfiguration":{"subnets":%s,"securityGroups":["%s"],"assignPublicIp":"DISABLED"}}\n' "$subnets_json" "$sg" >"$network_file"
  local summary="" failed=""
  for role in $FX_ROLES; do
    td_var="task_definition_$role"
    td="$(sc_kv_get "$b" "$td_var")"
    cname="${role}-loader"
    overrides_file="$snap/overrides-$role.json"
    # The run loader writes the summary texts the vector loader reads (13-I2-R1 M4).
    extra_flag=""
    extra_text=""
    if [ "$role" = run ]; then
      extra_flag=',"--with-summary-texts"'
      extra_text=" --with-summary-texts"
    fi
    printf '{"containerOverrides":[{"name":"%s","command":["--output-root","%s"%s]}]}\n' "$cname" "$target_run" "$extra_flag" >"$overrides_file"
    sc_info "starting the $role loader (one-off Fargate task, command --output-root ${target_run}${extra_text})"
    if [ "$SC_DRY_RUN" = 1 ]; then
      sc_dry_print aws ecs run-task --cluster "$cluster" --task-definition "$td" --launch-type FARGATE --count 1 \
        --network-configuration "file://$network_file" --overrides "file://$overrides_file" \
        --started-by scholarchain-fixture-load --client-token "${name}-${role}" --query '[tasks[0].taskArn,failures[0].reason]' --output text
      sc_dry_print aws ecs describe-tasks --cluster "$cluster" --tasks "<task-arn>" --query 'tasks[0].lastStatus' --output text
      continue
    fi
    rc_line="$(sc_timeout "$SC_AWS_TIMEOUT_S" aws ecs run-task --cluster "$cluster" --task-definition "$td" --launch-type FARGATE --count 1 \
      --network-configuration "$(printf 'file://%s' "$(sc_native_path "$network_file")")" \
      --overrides "$(printf 'file://%s' "$(sc_native_path "$overrides_file")")" \
      --started-by scholarchain-fixture-load --client-token "${name}-${role}" \
      --query '[tasks[0].taskArn,failures[0].reason]' --output text </dev/null)" ||
      sc_die "$SC_E_FAIL" "ecs run-task failed for the $role loader"
    task_arn="${rc_line%%[[:space:]]*}"
    reason="${rc_line#*[[:space:]]}"
    case "$task_arn" in
      arn:aws:ecs:*) ;;
      *) sc_die "$SC_E_VERIFY" "the $role loader task did not start: $(fx_clean "$reason")" ;;
    esac
    sc_info "task_arn=$task_arn"
    local started=$SECONDS
    status="PENDING"
    while :; do
      status="$(sc_retry_read_out aws ecs describe-tasks --cluster "$cluster" --tasks "$task_arn" --query 'tasks[0].lastStatus' --output text)"
      sc_info "role=$role status=$status elapsed=$((SECONDS - started))s"
      [ "$status" != "STOPPED" ] || break
      if [ $((SECONDS - started)) -ge "$timeout_s" ]; then
        summary+="${role}_task_arn=${task_arn}"$'\n'"${role}_status=RUNNING_AT_TIMEOUT"$'\n'
        fx_write_evidence "$dir" "$b" "$bundle_now" "$summary" "$uploaded" "$skipped"
        sc_warn "the $role loader is STILL RUNNING and was NOT stopped: $task_arn (a human decides)"
        sc_die "$SC_E_TIMEOUT" "the $role loader did not stop within ${timeout_s}s (evidence: $dir/fixture-load-evidence.env)"
      fi
      sleep "$POLL_S"
    done
    exit_code="$(sc_retry_read_out aws ecs describe-tasks --cluster "$cluster" --tasks "$task_arn" --query 'tasks[0].containers[0].exitCode' --output text)"
    stopped_reason="$(fx_clean "$(sc_retry_read_out aws ecs describe-tasks --cluster "$cluster" --tasks "$task_arn" --query 'tasks[0].stoppedReason' --output text || true)")"
    t_start="$(sc_retry_read_out aws ecs describe-tasks --cluster "$cluster" --tasks "$task_arn" --query 'tasks[0].startedAt' --output text || true)"
    t_stop="$(sc_retry_read_out aws ecs describe-tasks --cluster "$cluster" --tasks "$task_arn" --query 'tasks[0].stoppedAt' --output text || true)"
    summary+="${role}_task_arn=${task_arn}"$'\n'"${role}_started=${t_start}"$'\n'"${role}_stopped=${t_stop}"$'\n'
    summary+="${role}_exit_code=${exit_code}"$'\n'"${role}_stopped_reason=${stopped_reason}"$'\n'
    case "$exit_code" in
      0)
        printf '::check:: loader-%s PASS exit=0 (%s)\n' "$role" "$(fx_exit_meaning 0)"
        ;;
      *[!0-9]* | "")
        printf '::check:: loader-%s FAIL exit=none (the container did not report an exit code: %s)\n' "$role" "$stopped_reason"
        failed="$role"
        break
        ;;
      *)
        printf '::check:: loader-%s FAIL exit=%s (%s)\n' "$role" "$exit_code" "$(fx_exit_meaning "$exit_code")"
        failed="$role"
        break
        ;;
    esac
  done

  sc_step evidence
  if [ "$SC_DRY_RUN" = 1 ]; then
    sc_info "dry-run: would write $dir/fixture-load-evidence.env"
    return 0
  fi
  fx_write_evidence "$dir" "$b" "$bundle_now" "$summary" "$uploaded" "$skipped"
  sc_info "wrote $dir/fixture-load-evidence.env"
  [ -z "$failed" ] || sc_die "$SC_E_VERIFY" "the $failed loader did not exit 0; the later loaders were NOT started (evidence: $dir/fixture-load-evidence.env). Logs: CloudWatch log group of the loader tasks, stream prefix ${failed}-loader."
  sc_info "all three loaders exited 0"
}

# fx_write_evidence <dir> <bundle-copy> <bundle-sha> <summary-lines> <uploaded> <skipped>
fx_write_evidence() {
  {
    printf 'schema=scholarchain-fixture-load-evidence/v1\n'
    sed -e '/^schema=/d' "$2"
    printf 'bundle_sha256=%s\nuploaded_files=%s\nskipped_identical_files=%s\n' "$3" "$5" "$6"
    printf '%s' "$4"
    printf 'caller_arn=%s\nrecorded_utc=%s\n' "$SC_CALLER_ARN" "$(sc_utc_iso)"
  } >"$1/fixture-load-evidence.env"
}
