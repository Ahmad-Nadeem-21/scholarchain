#!/usr/bin/env bash
# run-experiment.sh -- run ONE approved, committed experiment manifest (Phase 13 reproduction script).
# Owner: infra-engineer (scripts/**; human-approved). Operator: experiment-engineer (Phase 15), after
# the human approved the manifest AND its cost estimate. The manifests belong to experiment-engineer
# (experiments/**); this script only runs them, and refuses anything it cannot verify.
#
# WHAT IT DOES NOT DO. It makes no AWS call of its own except one read (sts get-caller-identity, to
# record the account). Every AWS write happens inside a step, and a step can only be one of three
# approved scripts (below). It never runs terraform, never applies, cleans up or rolls back, never
# deletes or stops anything, and never runs a script path or command taken from the manifest.
#
# USAGE
#   bash scripts/run-experiment.sh --manifest experiments/<id>/<name>.manifest
#        --approved-manifest-sha256 SHA256 [--env dev] [--outputs-file FILE] [--dry-run]
#   bash scripts/run-experiment.sh --help
#
# APPROVAL AND GATES (each is checked before any step runs; exit 3 or 4)
#   - The human reads the manifest and its cost estimate and approves the manifest checksum, which the
#     dry-run prints (manifest_sha256=...). That checksum is the approval of the steps, the scale and
#     the cost: the pipeline bundle that a pipeline step needs is derived from the same inputs, so this
#     script chains `prepare` and `start` of run-bounded-pipeline.sh itself and records the derived
#     bundle checksum. (Without --dry-run, --approved-manifest-sha256 is required.)
#   - The manifest path is experiments/<id>/<file>.manifest inside the repository, a regular file, no
#     symbolic link, no '..'; <id> equals experiment_id in the file.
#   - The working tree is clean (so the manifest is neither modified nor untracked), the manifest is
#     tracked by Git and equal to HEAD. The commit SHA is recorded.
#   - The manifest is copied ONCE into a private directory and the COPY is hashed, parsed and run.
#   - Escalation rule 6 bounds, read from the manifest and enforced here: estimated_cost_usd at most
#     5.00, the Phase 15 D-01 run cost guard (and the sum of the --approved-cost-usd of the steps at
#     most the estimate); EMR instances
#     at most 5 (and at most SCHOLARCHAIN_EMR_MAX_INSTANCES when set; every --approved-instances at
#     most max_emr_instances); concurrent clients at most 100. A larger value is exit 3: it needs a
#     human decision and a different approved threshold, not a flag.
#   - Environment dev only for a real run (staging is code only, README residual R2); Region
#     us-east-1; scope bounded.
#
# MANIFEST SCHEMA (key=value lines; blank lines and lines starting with # are ignored; unknown or
# duplicate keys are refused, except step and metric_location which repeat)
#   schema=scholarchain-experiment-manifest/v1
#   experiment_id=<[a-z0-9][a-z0-9-]{2,60}>            equals the directory name under experiments/
#   description=<1 to 200 characters of [A-Za-z0-9 .,:;()_/+-]>
#   environment=dev                                    dev or staging
#   region=us-east-1
#   scope=bounded
#   dataset_snapshot=<[A-Za-z0-9._-]{1,64}>
#   config_version=<[A-Za-z0-9._-]{1,64}>
#   approval_ref=<[A-Za-z0-9._/#:-]{3,200}>            where the human's approval is written down
#   estimated_cost_usd=<0.01 to 5.00>                  the human's estimate for the whole run
#   max_emr_instances=<0 to 5>                         primary included; 0 means no EMR
#   max_concurrent_clients=<0 to 100>
#   metric_location=<s3://bucket/prefix/ or experiments/<path>>      one or more; recorded, not read
#   step=<kind> [arguments...]                         one or more, run in order, stop at the first failure
# Step kinds (the only ones; the argument tokens use [A-Za-z0-9._/:=,+@"#[]-], no spaces inside a token).
# The arguments are a POSITIVE allowlist; every other token is refused (exit 3):
#   pipeline  scripts/run-bounded-pipeline.sh prepare then start. Allowed: --snapshot, --config-version
#             (both must equal the manifest's dataset_snapshot and config_version), --input-template,
#             --approved-instances, --approved-cost-usd, --approval-ref (all six required),
#             --param NAME=VALUE, --output-prefix and --size LABEL=RUN_ID (repeatable; 1 to 5 sizes), --loader-size LABEL, --phase emr|all (REQUIRED, no default; all = one execution;
#             emr stops after the two EMR clusters and the human runs run-bounded-pipeline.sh start-loaders), and the runner's token
#             template_sha256=<64 hex> (required). --input-template must be a repository-relative path
#             of a file that is tracked by Git and equal to HEAD, and the sha256 of that file must equal
#             template_sha256 (the template feeds the EMR step arguments, so it is approved content);
#             after prepare the bundle's template_sha256, dataset_snapshot and config_version are
#             compared again. The runner adds the subcommand, --env and (in a dry-run) --dry-run.
#             Refused: --outputs-file, --timeout-s, --env, --dry-run, --prepared-dir,
#             --approved-bundle-sha256, --scope and every other flag.
#   smoke     scripts/smoke-test.sh. Allowed: --poll-attempts N only (--base-url is refused: it would
#             send the smoke token to another host).
#   scaling-evidence  scripts/collect-scaling-evidence.sh: read-only samples of `aws ecs describe-services`
#             (api, worker, embedder) and `aws application-autoscaling describe-scaling-activities`, saved as raw
#             evidence in <evidence dir>/scaling-evidence-<n>/. Allowed: --duration-s N and --interval-s N only
#             (the script bounds them: 15 to 14400 s, 15 to 300 s, at most 500 samples). Put it in its own
#             manifest and run it next to the load or backlog step (a step blocks until it ends).
#   verify    scripts/deploy.sh verify with no arguments (every --allow-*, --skip-*, --reports-dir,
#             --plan-dir and --outputs-file override is refused).
# Print the template checksum for the manifest with: sha256sum scripts/pipeline-input-template.json
# Example (documentation only; no manifest is committed yet):
#   schema=scholarchain-experiment-manifest/v1
#   experiment_id=elasticity-bounded-1
#   description=Bounded pipeline run at the approved scale
#   environment=dev
#   region=us-east-1
#   scope=bounded
#   dataset_snapshot=dblp-2026-10
#   config_version=cfg-v1
#   approval_ref=docs/agent-runs/phase-15/human-gate.md#elasticity-bounded-1
#   estimated_cost_usd=5.00
#   max_emr_instances=5
#   max_concurrent_clients=0
#   metric_location=s3://scholarchain-dev-bounded-artifact-ACCOUNT/experiments/elasticity-bounded-1/
#   step=pipeline template_sha256=<64 hex> --snapshot dblp-2026-10 --config-version cfg-v1 --input-template scripts/pipeline-input-template.json --approved-instances 5 --approved-cost-usd 5.00 --approval-ref docs/agent-runs/phase-15/human-gate.md#elasticity-bounded-1
#   step=smoke --poll-attempts 30
#
# EVIDENCE (never committed): $SCHOLARCHAIN_OPS_DIR/<env>/experiments/<id>-<sha12>-<UTC>/
#   manifest-copy.manifest   the exact manifest that ran (its sha256 equals the approved one)
#   run-record.env           commit SHA, manifest sha256, approval ref, resource limits (cost, EMR
#                            instances, clients), start and end UTC, Region, account, caller, metric
#                            locations, per-step command, exit code and log, the pipeline bundle
#                            checksums derived by the runner, and the final status
#   step-<n>-<kind>.log      the full output of each step (also shown live)
#   Raw results written by the steps stay where the steps write them (immutable raw results belong to
#   experiment-engineer's collectors; this script never edits or deletes any).
# ROLLBACK: none to perform: the script deletes nothing. A failed step stops the run (status FAILED,
#   never discarded) and the later steps do not run; recovery is a human or incident-responder matter.
#
# ENVIRONMENT VARIABLES (names only; none holds a secret)
#   AWS_PROFILE                       the identity the steps need (pipeline: states:StartExecution on
#                                     the pipeline; smoke: secret read and SSM session). Not read here.
#   SCHOLARCHAIN_OPS_DIR              default .ops.
#   SCHOLARCHAIN_EMR_MAX_INSTANCES    optional lower EMR ceiling (the human sets it when launching).
#   SCHOLARCHAIN_EXPERIMENT_STEP_TIMEOUT_S   per step (default 14400).
#   SCHOLARCHAIN_ALLOWED_ACCOUNT_ID, SCHOLARCHAIN_AWS_TIMEOUT_S
#
# EXIT CODES
#   0 every step succeeded (or the dry-run validated)   2 usage error
#   3 precondition refused (manifest invalid or untracked/modified, dirty tree, a bound exceeded,
#     staging real run)   4 approval gate failed (checksum, account)
#   5 a step failed (the record says which)   6 a step timed out   1 unexpected failure

set -Eeuo pipefail
# shellcheck source=lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
sc_init run-experiment.sh "${BASH_SOURCE[0]}"

MANIFEST_ARG=""
APPROVED_SHA=""
SC_ENV="dev"
OUTPUTS_FILE_ARG=""
STEP_TIMEOUT_S="${SCHOLARCHAIN_EXPERIMENT_STEP_TIMEOUT_S:-14400}"

while [ $# -gt 0 ]; do
  case "$1" in
    --help | -h)
      sc_help "$SC_SELF"
      trap - EXIT ERR
      exit 0
      ;;
    --dry-run)
      SC_DRY_RUN=1
      shift
      ;;
    --manifest | --approved-manifest-sha256 | --env | --outputs-file)
      [ $# -ge 2 ] || sc_usage_error "$1 needs a value"
      case "$1" in
        --manifest) MANIFEST_ARG="$2" ;;
        --approved-manifest-sha256) APPROVED_SHA="$2" ;;
        --env) SC_ENV="$2" ;;
        --outputs-file) OUTPUTS_FILE_ARG="$2" ;;
      esac
      shift 2
      ;;
    *) sc_usage_error "unknown argument '$1'" ;;
  esac
done

sc_step args
[ -n "$MANIFEST_ARG" ] || sc_usage_error "--manifest is required"
sc_require_env "$SC_ENV"
sc_refuse_staging "run-experiment"
printf '%s' "$STEP_TIMEOUT_S" | grep -Eq '^[1-9][0-9]{0,6}$' || sc_usage_error "SCHOLARCHAIN_EXPERIMENT_STEP_TIMEOUT_S must be a whole number of seconds"
if [ "$SC_DRY_RUN" != 1 ]; then
  [ -n "$APPROVED_SHA" ] || sc_usage_error "--approved-manifest-sha256 is required (a --dry-run prints the checksum to approve)"
fi
[ -z "$APPROVED_SHA" ] || sc_require_hex "$APPROVED_SHA" "--approved-manifest-sha256" 64 64
OPS="$(sc_ops_dir)"
sc_info "environment=$SC_ENV dry_run=$SC_DRY_RUN"

# ---- manifest path, git state, private copy ------------------------------------------------------
sc_step manifest-path
MANIFEST_REL="${MANIFEST_ARG#./}"
case "$MANIFEST_REL" in
  /* | [A-Za-z]:*) sc_die "$SC_E_REFUSED" "--manifest must be a repository-relative path under experiments/" ;;
  *..*) sc_die "$SC_E_REFUSED" "--manifest may not contain '..'" ;;
esac
[[ "$MANIFEST_REL" =~ ^experiments/([a-z0-9][a-z0-9-]{2,60})/[A-Za-z0-9._-]+\.manifest$ ]] ||
  sc_die "$SC_E_REFUSED" "--manifest must look like experiments/<id>/<name>.manifest"
DIR_ID="${BASH_REMATCH[1]}"
MANIFEST_FILE="$SC_ROOT/$MANIFEST_REL"
[ -f "$MANIFEST_FILE" ] || sc_die "$SC_E_REFUSED" "manifest not found: $MANIFEST_REL"
[ ! -L "$MANIFEST_FILE" ] && [ ! -L "$SC_ROOT/experiments/$DIR_ID" ] && [ ! -L "$SC_ROOT/experiments" ] ||
  sc_die "$SC_E_REFUSED" "the manifest path holds a symbolic link (refused)"

sc_step git
sc_require_tools git timeout
sc_require_clean_tree
COMMIT="$(sc_git_sha)"
SHA12="${COMMIT:0:12}"
git -C "$SC_ROOT" ls-files --error-unmatch -- "$MANIFEST_REL" >/dev/null 2>&1 ||
  sc_die "$SC_E_REFUSED" "the manifest is not tracked by Git: commit it first ($MANIFEST_REL)"
git -C "$SC_ROOT" diff --quiet HEAD -- "$MANIFEST_REL" ||
  sc_die "$SC_E_REFUSED" "the manifest differs from HEAD: commit it first ($MANIFEST_REL)"
printf '::check:: manifest-committed-and-unmodified PASS commit=%s\n' "$COMMIT"

sc_step snapshot
sc_private_dir
COPY="$SC_PRIV/manifest.copy"
sc_snapshot_file "$MANIFEST_FILE" "$COPY"
MANIFEST_SHA="$(sc_sha256 "$COPY")"
sc_info "manifest_sha256=$MANIFEST_SHA"
if [ -n "$APPROVED_SHA" ]; then
  [ "$MANIFEST_SHA" = "$APPROVED_SHA" ] || sc_die "$SC_E_APPROVAL" "the manifest checksum is not the one the human approved"
  printf '::check:: manifest-checksum-approved PASS\n'
else
  sc_warn "dry-run without --approved-manifest-sha256: the checksum above is what the human approves"
fi

# ---- parse and validate ----------------------------------------------------------------------------
sc_step parse
declare -A M=()
STEPS=()
METRICS=()
REQUIRED_KEYS="schema experiment_id description environment region scope dataset_snapshot config_version approval_ref estimated_cost_usd max_emr_instances max_concurrent_clients"
TOKEN_RE='^[]A-Za-z0-9._/:=,+@"#[-]+$'

manifest_fail() { sc_die "$SC_E_REFUSED" "manifest $MANIFEST_REL: $*"; }

lineno=0
while IFS= read -r line || [ -n "$line" ]; do
  lineno=$((lineno + 1))
  case "$line" in "" | "#"*) continue ;; esac
  [[ "$line" =~ ^([a-z_]+)=(.*)$ ]] || manifest_fail "line $lineno is not key=value"
  key="${BASH_REMATCH[1]}"
  val="${BASH_REMATCH[2]}"
  case "$key" in
    step) STEPS+=("$val") ;;
    metric_location) METRICS+=("$val") ;;
    *)
      case " $REQUIRED_KEYS " in *" $key "*) ;; *) manifest_fail "line $lineno: unknown key '$key'" ;; esac
      [ -z "${M[$key]+set}" ] || manifest_fail "line $lineno: duplicate key '$key'"
      M[$key]="$val"
      ;;
  esac
done <"$COPY"
for key in $REQUIRED_KEYS; do
  [ -n "${M[$key]:-}" ] || manifest_fail "missing key '$key'"
done
[ "${#STEPS[@]}" -gt 0 ] || manifest_fail "at least one step= line is required"
[ "${#METRICS[@]}" -gt 0 ] || manifest_fail "at least one metric_location= line is required"

[ "${M[schema]}" = "scholarchain-experiment-manifest/v1" ] || manifest_fail "unsupported schema '${M[schema]}'"
[[ "${M[experiment_id]}" =~ ^[a-z0-9][a-z0-9-]{2,60}$ ]] || manifest_fail "bad experiment_id"
[ "${M[experiment_id]}" = "$DIR_ID" ] || manifest_fail "experiment_id '${M[experiment_id]}' is not the directory name '$DIR_ID'"
[[ "${M[description]}" =~ ^[A-Za-z0-9\ .,:\;\(\)_/+-]{1,200}$ ]] || manifest_fail "bad description"
[ "${M[environment]}" = "$SC_ENV" ] || manifest_fail "environment '${M[environment]}' is not --env $SC_ENV"
[ "${M[region]}" = "$SC_REGION" ] || manifest_fail "region must be $SC_REGION"
[ "${M[scope]}" = "bounded" ] || manifest_fail "scope must be bounded"
[[ "${M[dataset_snapshot]}" =~ ^[A-Za-z0-9._-]{1,64}$ ]] || manifest_fail "bad dataset_snapshot"
[[ "${M[config_version]}" =~ ^[A-Za-z0-9._-]{1,64}$ ]] || manifest_fail "bad config_version"
[[ "${M[approval_ref]}" =~ ^[A-Za-z0-9._/#:-]{3,200}$ ]] || manifest_fail "bad approval_ref"
[[ "${M[estimated_cost_usd]}" =~ ^[0-9]{1,4}(\.[0-9]{1,2})?$ ]] || manifest_fail "bad estimated_cost_usd"
[[ "${M[max_emr_instances]}" =~ ^[0-9]{1,3}$ ]] || manifest_fail "bad max_emr_instances"
[[ "${M[max_concurrent_clients]}" =~ ^[0-9]{1,4}$ ]] || manifest_fail "bad max_concurrent_clients"
for loc in "${METRICS[@]}"; do
  [[ "$loc" =~ ^(s3://[a-z0-9][a-z0-9.-]{2,62}/[A-Za-z0-9._=/-]*|experiments/[A-Za-z0-9._=/-]+)$ ]] || manifest_fail "bad metric_location '${loc:0:80}'"
  case "$loc" in *..*) manifest_fail "metric_location may not contain '..'" ;; esac
done

# Escalation rule 6 bounds (Phase 15 D-01 run cost guard): USD 5 per run, 5 EMR instances, 100 concurrent clients.
sc_step bounds
awk -v c="${M[estimated_cost_usd]}" 'BEGIN { exit !(c > 0 && c <= 5.00) }' ||
  sc_die "$SC_E_REFUSED" "estimated_cost_usd ${M[estimated_cost_usd]} is outside 0 to 5.00 (escalation rule 6, USD 5 run cost guard: a higher cost needs a human decision and a different approved threshold, not a flag)"
EMR_CEIL=5
if [[ "${SCHOLARCHAIN_EMR_MAX_INSTANCES:-}" =~ ^[1-9][0-9]*$ ]] && [ "$SCHOLARCHAIN_EMR_MAX_INSTANCES" -lt "$EMR_CEIL" ]; then
  EMR_CEIL="$SCHOLARCHAIN_EMR_MAX_INSTANCES"
fi
[ "${M[max_emr_instances]}" -le "$EMR_CEIL" ] ||
  sc_die "$SC_E_REFUSED" "max_emr_instances ${M[max_emr_instances]} is above the ceiling of $EMR_CEIL (escalation rule 6)"
[ "${M[max_concurrent_clients]}" -le 100 ] ||
  sc_die "$SC_E_REFUSED" "max_concurrent_clients ${M[max_concurrent_clients]} is above 100 (escalation rule 6)"

# Steps: kind, token charset, forbidden tokens, and the scale and cost they declare.
#
# Step arguments are a POSITIVE allowlist per kind (13-I2-R1 M2): anything not listed is refused, so
# no flag can redirect a credential (--base-url), another environment (--outputs-file), the pipeline
# wait (--timeout-s) or a verification override (--allow-*, --skip-*, --reports-dir, --plan-dir).
#   smoke     --poll-attempts N
#   verify    no arguments
#   pipeline  --snapshot V --config-version V --input-template P --approved-instances N
#             --approved-cost-usd X --approval-ref R [--param NAME=VALUE]... [--output-prefix S]...
#             and the runner's own token template_sha256=<64 hex> (required; never passed on)
STEP_KINDS=()
STEP_ARGS=()
STEP_TPL_SHA=()
STEP_TPL_REL=()
COST_SUM="0"
EMR_PHASE_SEEN=0
step_fail() { manifest_fail "step '$1': $2"; }
for s in "${STEPS[@]}"; do
  kind="${s%% *}"
  rest=""
  [ "$s" = "$kind" ] || rest="${s#* }"
  case "$kind" in pipeline | smoke | verify | scaling-evidence) ;; *) manifest_fail "unknown step kind '${kind:0:40}' (pipeline, smoke, verify or scaling-evidence)" ;; esac
  args=()
  if [ -n "$rest" ]; then
    read -r -a args <<<"$rest"
  fi
  for t in ${args[@]+"${args[@]}"}; do
    [[ "$t" =~ $TOKEN_RE ]] || step_fail "$kind" "token '${t:0:40}' has characters outside the allowed set"
  done
  pass_args=()
  tpl_rel=""
  tpl_sha=""
  case "$kind" in
    verify)
      [ "${#args[@]}" -eq 0 ] || step_fail verify "takes no arguments ('${args[0]:0:40}' is not allowed: the allow-*, skip-*, reports-dir, plan-dir and outputs-file overrides are not available to a manifest)"
      ;;
    scaling-evidence)
      # Read-only sampler (scripts/collect-scaling-evidence.sh): only a bounded duration and interval.
      declare -A sev_seen=()
      i=0
      while [ "$i" -lt "${#args[@]}" ]; do
        t="${args[$i]}"
        case "$t" in
          --duration-s | --interval-s) ;;
          *) step_fail scaling-evidence "'${t:0:40}' is not allowed (allowed: --duration-s N, --interval-s N)" ;;
        esac
        [ $((i + 1)) -lt "${#args[@]}" ] || step_fail scaling-evidence "$t needs a value"
        v="${args[$((i + 1))]}"
        [[ "$v" =~ ^[1-9][0-9]{1,4}$ ]] || step_fail scaling-evidence "$t needs a whole number (got '${v:0:20}')"
        [ -z "${sev_seen[$t]+set}" ] || step_fail scaling-evidence "$t is given twice"
        sev_seen[$t]=1
        pass_args+=("$t" "$v")
        i=$((i + 2))
      done
      unset sev_seen
      ;;
    smoke)
      # A smoke step needs the loaded data; after a `--phase emr` pipeline step of the same manifest the loaders
      # have not run (the human starts them with start-loaders), so the combination is refused (review 03 M1).
      [ "${EMR_PHASE_SEEN:-0}" != 1 ] ||
        step_fail smoke "follows a pipeline step with --phase emr: the loaders have not run. Put the smoke step in a second manifest after the human ran start-loaders"
      if [ "${#args[@]}" -gt 0 ]; then
        { [ "${#args[@]}" -eq 2 ] && [ "${args[0]}" = "--poll-attempts" ] && [[ "${args[1]}" =~ ^[1-9][0-9]{0,2}$ ]]; } ||
          step_fail smoke "the only argument allowed is '--poll-attempts N' (N 1 to 999); '${args[0]:0:40}' is refused (--base-url would send the smoke token to another host)"
        pass_args=("${args[@]}")
      fi
      ;;
    pipeline)
      declare -A seen=()
      i=0
      while [ "$i" -lt "${#args[@]}" ]; do
        t="${args[$i]}"
        case "$t" in
          template_sha256=*)
            [ -z "$tpl_sha" ] || step_fail pipeline "template_sha256 is given twice"
            tpl_sha="${t#template_sha256=}"
            [[ "$tpl_sha" =~ ^[0-9a-f]{64}$ ]] || step_fail pipeline "template_sha256 must be 64 lowercase hex characters"
            i=$((i + 1))
            continue
            ;;
          --snapshot | --config-version | --input-template | --approved-instances | --approved-cost-usd | --approval-ref | --param | --output-prefix | --size | --loader-size | --phase) ;;
          *) step_fail pipeline "'${t:0:40}' is not allowed (allowed: --snapshot --config-version --input-template --approved-instances --approved-cost-usd --approval-ref --param --output-prefix --size --loader-size --phase and template_sha256=; the runner owns the subcommand, the environment, the outputs file, the timeout and the approvals)" ;;
        esac
        [ $((i + 1)) -lt "${#args[@]}" ] || step_fail pipeline "$t needs a value"
        v="${args[$((i + 1))]}"
        case "$v" in -*) step_fail pipeline "$t needs a value (got '${v:0:40}')" ;; esac
        case "$t" in
          --param | --output-prefix | --size) ;;
          *) [ -z "${seen[$t]+set}" ] || step_fail pipeline "$t is given twice" ;;
        esac
        seen[$t]=1
        case "$t" in
          --snapshot)
            [ "$v" = "${M[dataset_snapshot]}" ] || step_fail pipeline "--snapshot '$v' is not the manifest dataset_snapshot '${M[dataset_snapshot]}'"
            ;;
          --config-version)
            [ "$v" = "${M[config_version]}" ] || step_fail pipeline "--config-version '$v' is not the manifest config_version '${M[config_version]}'"
            ;;
          --approval-ref)
            [ "$v" = "${M[approval_ref]}" ] || step_fail pipeline "--approval-ref '${v:0:60}' is not the manifest approval_ref '${M[approval_ref]}'"
            ;;
          --input-template)
            [[ "$v" =~ ^[A-Za-z0-9][A-Za-z0-9._-]*(/[A-Za-z0-9][A-Za-z0-9._-]*)*$ ]] && [[ "$v" != *..* ]] ||
              step_fail pipeline "--input-template must be a repository-relative path of [A-Za-z0-9._-] segments (no leading slash, no '..'); got '${v:0:60}'"
            tpl_rel="$v"
            ;;
          --phase)
            [[ "$v" =~ ^(emr|all)$ ]] || step_fail pipeline "--phase must be emr or all (got '${v:0:20}')"
            ;;
          --approved-instances)
            [[ "$v" =~ ^[0-9]+$ ]] && [ "$v" -le "${M[max_emr_instances]}" ] ||
              sc_die "$SC_E_REFUSED" "step 'pipeline': --approved-instances $v exceeds max_emr_instances ${M[max_emr_instances]} (or is not a number)"
            ;;
          --approved-cost-usd)
            [[ "$v" =~ ^[0-9]{1,4}(\.[0-9]{1,2})?$ ]] || sc_die "$SC_E_REFUSED" "step 'pipeline': --approved-cost-usd '$v' is not an amount"
            COST_SUM="$(awk -v a="$COST_SUM" -v b="$v" 'BEGIN { printf "%.2f", a + b }')"
            ;;
        esac
        pass_args+=("$t" "$v")
        i=$((i + 2))
      done
      for need in --snapshot --config-version --input-template --approved-instances --approved-cost-usd --approval-ref --phase; do
        [ -n "${seen[$need]+set}" ] || step_fail pipeline "needs $need"
      done
      # --phase is REQUIRED (review 03 M1): there is no silent default. emr runs clusters H and S and stops; the
      # human then runs `run-bounded-pipeline.sh start-loaders` (the prepared directory is in the run record) after
      # reading the EMR-phase cost. all runs the loaders in the same execution (no stop-rule decision).
      case " ${pass_args[*]} " in *" --phase emr "*) EMR_PHASE_SEEN=1 ;; esac
      [ -n "$tpl_sha" ] || step_fail pipeline "needs template_sha256=<sha256 of the --input-template file> (the human approves the template content with the manifest)"
      unset seen
      # The template feeds the EMR step arguments, so it is approved content: tracked, unmodified,
      # a regular file, and its checksum is the one written in the manifest (13-I2-R1 M1).
      [ -f "$SC_ROOT/$tpl_rel" ] && [ ! -L "$SC_ROOT/$tpl_rel" ] ||
        sc_die "$SC_E_REFUSED" "step 'pipeline': template $tpl_rel is not a regular file inside the repository"
      git -C "$SC_ROOT" ls-files --error-unmatch -- "$tpl_rel" >/dev/null 2>&1 ||
        sc_die "$SC_E_REFUSED" "step 'pipeline': template $tpl_rel is not tracked by Git (an ignored or untracked file is not approved content)"
      git -C "$SC_ROOT" diff --quiet HEAD -- "$tpl_rel" ||
        sc_die "$SC_E_REFUSED" "step 'pipeline': template $tpl_rel differs from HEAD: commit it first"
      tpl_copy="$SC_PRIV/template.$((${#STEP_KINDS[@]} + 1))"
      sc_snapshot_file "$SC_ROOT/$tpl_rel" "$tpl_copy"
      [ "$(sc_sha256 "$tpl_copy")" = "$tpl_sha" ] ||
        sc_die "$SC_E_APPROVAL" "step 'pipeline': the sha256 of $tpl_rel is not the template_sha256 written in the manifest"
      printf '::check:: pipeline-template-tracked-unmodified-and-approved PASS template=%s sha256=%s\n' "$tpl_rel" "$tpl_sha"
      ;;
  esac
  STEP_KINDS+=("$kind")
  STEP_ARGS+=("${pass_args[*]:-}")
  STEP_TPL_SHA+=("$tpl_sha")
  STEP_TPL_REL+=("$tpl_rel")
done
awk -v s="$COST_SUM" -v e="${M[estimated_cost_usd]}" 'BEGIN { exit !(s <= e) }' ||
  sc_die "$SC_E_REFUSED" "the steps approve USD $COST_SUM in total, above estimated_cost_usd ${M[estimated_cost_usd]}"
printf '::check:: bounds-within-escalation-rule-6 PASS cost_usd=%s emr_instances=%s clients=%s steps=%s\n' \
  "${M[estimated_cost_usd]}" "${M[max_emr_instances]}" "${M[max_concurrent_clients]}" "${#STEPS[@]}"

# ---- identity -------------------------------------------------------------------------------------
sc_step identity
sc_require_tools aws
sc_aws_identity

START_UTC="$(sc_utc_iso)"
STAMP="$(sc_utc_stamp)"
EVID="$OPS/$SC_ENV/experiments/${M[experiment_id]}-${SHA12}-${STAMP}"
RECORD_LINES=()
STATUS="RUNNING"
FAILED_STEP=""

add_record() { RECORD_LINES+=("$1"); }

write_record() { # write_record <status>
  [ "$SC_DRY_RUN" != 1 ] || return 0
  STATUS="$1"
  {
    printf 'schema=scholarchain-experiment-record/v1\n'
    printf 'experiment_id=%s\ncommit=%s\nmanifest=%s\nmanifest_sha256=%s\napproved_manifest_sha256=%s\n' "${M[experiment_id]}" "$COMMIT" "$MANIFEST_REL" "$MANIFEST_SHA" "$APPROVED_SHA"
    printf 'approval_ref=%s\nenvironment=%s\nregion=%s\nscope=%s\n' "${M[approval_ref]}" "$SC_ENV" "$SC_REGION" "${M[scope]}"
    printf 'dataset_snapshot=%s\nconfig_version=%s\n' "${M[dataset_snapshot]}" "${M[config_version]}"
    printf 'limit_estimated_cost_usd=%s\nlimit_emr_instances=%s\nlimit_concurrent_clients=%s\nlimit_steps_approved_cost_usd=%s\n' "${M[estimated_cost_usd]}" "${M[max_emr_instances]}" "${M[max_concurrent_clients]}" "$COST_SUM"
    printf 'account=%s\ncaller_arn=%s\nstart_utc=%s\nend_utc=%s\n' "$SC_ACCOUNT" "$SC_CALLER_ARN" "$START_UTC" "$(sc_utc_iso)"
    local loc
    for loc in "${METRICS[@]}"; do printf 'metric_location=%s\n' "$loc"; done
    printf '%s\n' "${RECORD_LINES[@]}"
    printf 'failed_step=%s\nstatus=%s\n' "$FAILED_STEP" "$STATUS"
  } >"$EVID/run-record.env"
}

# run_step_cmd <n> <kind> <label> <command...>: runs one script, tees the log, returns its exit code.
run_step_cmd() {
  local n="$1" kind="$2" label="$3" rc=0
  shift 3
  local log="$EVID/step-${n}-${kind}.log"
  if [ "$SC_DRY_RUN" = 1 ]; then log="$SC_PRIV/step-${n}-${kind}.log"; fi
  local rcf="$SC_PRIV/rc.${n}.${label}"
  rm -f "$rcf"
  printf '::exec:: %s\n' "$(sc_quote "$@")"
  # The exit code of the step travels through a file, because the pipe into tee hides it.
  { sc_timeout "$STEP_TIMEOUT_S" "$@" 2>&1 || echo "$?" >"$rcf"; } | tee -a "$log"
  if [ -f "$rcf" ]; then rc="$(cat "$rcf")"; fi
  add_record "step_${n}_${label}_command=$(sc_quote "$@")"
  add_record "step_${n}_${label}_exit=$rc"
  add_record "step_${n}_${label}_log=step-${n}-${kind}.log"
  return "$rc"
}

# ---- run ------------------------------------------------------------------------------------------
sc_step run
if [ "$SC_DRY_RUN" != 1 ]; then
  mkdir -p "$EVID"
  sc_require_plain_dir "$(sc_ops_base)" "$EVID" "evidence directory"
  cp "$COPY" "$EVID/manifest-copy.manifest"
fi
common_extra=()
[ "$SC_DRY_RUN" != 1 ] || common_extra=(--dry-run)
outputs_extra=()
[ -z "$OUTPUTS_FILE_ARG" ] || outputs_extra=(--outputs-file "$OUTPUTS_FILE_ARG")

n=0
for i in "${!STEP_KINDS[@]}"; do
  n=$((n + 1))
  kind="${STEP_KINDS[$i]}"
  args=()
  if [ -n "${STEP_ARGS[$i]}" ]; then read -r -a args <<<"${STEP_ARGS[$i]}"; fi
  sc_step "experiment-step $n $kind"
  rc=0
  case "$kind" in
    smoke)
      run_step_cmd "$n" smoke main bash scripts/smoke-test.sh --env "$SC_ENV" ${outputs_extra[@]+"${outputs_extra[@]}"} ${args[@]+"${args[@]}"} ${common_extra[@]+"${common_extra[@]}"} || rc=$?
      ;;
    scaling-evidence)
      run_step_cmd "$n" scaling-evidence main bash scripts/collect-scaling-evidence.sh --env "$SC_ENV" ${outputs_extra[@]+"${outputs_extra[@]}"} --out-dir "$EVID/scaling-evidence-$n" ${args[@]+"${args[@]}"} ${common_extra[@]+"${common_extra[@]}"} || rc=$?
      ;;
    verify)
      run_step_cmd "$n" verify main bash scripts/deploy.sh verify --env "$SC_ENV" ${outputs_extra[@]+"${outputs_extra[@]}"} ${args[@]+"${args[@]}"} ${common_extra[@]+"${common_extra[@]}"} || rc=$?
      ;;
    pipeline)
      run_step_cmd "$n" pipeline prepare bash scripts/run-bounded-pipeline.sh prepare --env "$SC_ENV" ${outputs_extra[@]+"${outputs_extra[@]}"} ${args[@]+"${args[@]}"} ${common_extra[@]+"${common_extra[@]}"} || rc=$?
      if [ "$rc" -eq 0 ] && [ "$SC_DRY_RUN" != 1 ]; then
        plog="$EVID/step-${n}-pipeline.log"
        pline="$(grep -E 'prepared_dir=[^ ]+ bundle_sha256=[0-9a-f]{64}' "$plog" | tail -n 1 || true)"
        pdir="$(printf '%s' "$pline" | sed -n -E 's/.*prepared_dir=([^ ]+) bundle_sha256=[0-9a-f]{64}.*/\1/p')"
        psha="$(printf '%s' "$pline" | sed -n -E 's/.*bundle_sha256=([0-9a-f]{64}).*/\1/p')"
        if [ -z "$pdir" ] || [ -z "$psha" ]; then
          add_record "step_${n}_pipeline_error=prepare printed no prepared_dir and bundle_sha256"
          rc=1
        else
          # Read the bundle through a private copy whose hash is the one prepare printed, then
          # compare what the human approved in the manifest with what prepare derived.
          case "$pdir" in
            *..*) sc_die "$SC_E_REFUSED" "prepare printed a prepared directory with '..': $pdir" ;;
            "$OPS/$SC_ENV/pipeline-"*) ;;
            *) sc_die "$SC_E_REFUSED" "prepare printed a prepared directory outside $OPS/$SC_ENV/: $pdir" ;;
          esac
          sc_require_plain_dir "$(sc_ops_base)" "$pdir" "prepared directory"
          bcopy="$SC_PRIV/bundle.$n"
          sc_snapshot_file "$pdir/approved-bundle.txt" "$bcopy"
          [ "$(sc_sha256 "$bcopy")" = "$psha" ] || sc_die "$SC_E_APPROVAL" "the bundle in $pdir is not the one prepare printed"
          # The bundle's input_sha256 is verifiable here: it must be the hash of the input.json
          # that sits in the prepared directory now (prepare hashed and substituted one private
          # copy of the template, whose sha256 is the approved template_sha256).
          icopy="$SC_PRIV/input.$n"
          sc_snapshot_file "$pdir/input.json" "$icopy"
          [ "$(sc_sha256 "$icopy")" = "$(sc_kv_get "$bcopy" input_sha256)" ] ||
            sc_die "$SC_E_APPROVAL" "the input.json in $pdir is not the one the bundle's input_sha256 binds"
          [ "$(sc_kv_get "$bcopy" template_sha256)" = "${STEP_TPL_SHA[$i]}" ] ||
            sc_die "$SC_E_APPROVAL" "the bundle template_sha256 is not the template_sha256 approved in the manifest (the template changed after approval)"
          [ "$(sc_kv_get "$bcopy" dataset_snapshot)" = "${M[dataset_snapshot]}" ] && [ "$(sc_kv_get "$bcopy" config_version)" = "${M[config_version]}" ] ||
            sc_die "$SC_E_APPROVAL" "the bundle dataset_snapshot or config_version differs from the manifest"
          printf '::check:: bundle-template-and-provenance-equal-manifest PASS\n'
          add_record "step_${n}_pipeline_prepared_dir=$pdir"
          add_record "step_${n}_pipeline_bundle_sha256_derived=$psha"
          add_record "step_${n}_pipeline_template=${STEP_TPL_REL[$i]}"
          add_record "step_${n}_pipeline_template_sha256=${STEP_TPL_SHA[$i]}"
          run_step_cmd "$n" pipeline start bash scripts/run-bounded-pipeline.sh start --env "$SC_ENV" ${outputs_extra[@]+"${outputs_extra[@]}"} --prepared-dir "$pdir" --approved-bundle-sha256 "$psha" || rc=$?
        fi
      elif [ "$SC_DRY_RUN" = 1 ]; then
        sc_info "dry-run: the real run then starts the pipeline with the prepared directory and bundle checksum that prepare prints"
      fi
      ;;
  esac
  if [ "$rc" -ne 0 ]; then
    FAILED_STEP="$n:$kind"
    local_status=FAILED
    [ "$rc" -ne 124 ] && [ "$rc" -ne 137 ] || local_status=TIMED_OUT
    write_record "$local_status"
    if [ "$SC_DRY_RUN" != 1 ]; then sc_info "wrote $EVID/run-record.env"; fi
    if [ "$local_status" = TIMED_OUT ]; then
      sc_die "$SC_E_TIMEOUT" "step $n ($kind) timed out after ${STEP_TIMEOUT_S}s (it was killed by timeout(1); check the cloud side by hand)"
    fi
    sc_die "$SC_E_VERIFY" "step $n ($kind) failed with exit $rc; later steps were NOT run (record: $EVID/run-record.env)"
  fi
  printf '::check:: experiment-step-%s-%s PASS\n' "$n" "$kind"
done

sc_step record
write_record SUCCEEDED
if [ "$SC_DRY_RUN" = 1 ]; then
  sc_info "dry-run: $n step(s) validated; nothing was run and nothing was written"
else
  sc_info "wrote $EVID/run-record.env (status SUCCEEDED, commit $COMMIT)"
fi
