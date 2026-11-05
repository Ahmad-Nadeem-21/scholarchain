#!/usr/bin/env bash
# package.sh -- build the Hadoop and Spark job jars and the services image, record checksums,
# tag the image by Git SHA (immutable), push it to ECR and publish the jars to the artifact
# bucket under a SHA-versioned key. Separate from deploy: it never runs Terraform.
# Owner: infra-engineer (scripts/**). Phase-12 decision D-02 item 3. No agent operator: only the
# human or the orchestrator runs this script (docs/agents.md).
#
# USAGE
#   bash scripts/package.sh [--env dev|staging] [--only all|jars|image] [--outputs-file FILE]
#                           [--skip-check-gate] [--dry-run]
#   bash scripts/package.sh --help
#
# OPTIONS
#   --env ENV          dev (default) or staging. Staging is code only (README residual R2):
#                      a real staging run is refused (exit 3); --dry-run prints the commands.
#   --only WHAT        all (default), jars (Hadoop, entity-resolution and Spark jars only) or
#                      image (the services image only).
#   --outputs-file F   the outputs file written by `deploy.sh apply`
#                      (default $SCHOLARCHAIN_OPS_DIR/<env>/outputs.json). It supplies
#                      ecr_repository_url and emr_code_prefix_uri. Without a first apply there is
#                      no repository to push to: apply first (with --skip-image-check).
#   --skip-check-gate  do not require a fresh `sbt check` marker (.claude/.last-test-run).
#   --dry-run          print every command that would run, run none, write nothing.
#
# WHAT IT DOES (step markers, in order)
#   args, preflight, git, check-gate, outputs, identity, build-jars, build-image, publish-jars,
#   push-image, manifest
#   - refuses a dirty tree (exit 3); the image tag is the full Git SHA of HEAD and ECR tags are
#     immutable, so an existing tag is never overwritten (the script reports its digest and skips
#     the push). A jar key that already exists with a different sha256 is refused (exit 3).
#   - builds with `sbt -batch packageJobs` and `sbt -batch dockerLocal` (local image
#     scholarchain-services:local), then `docker tag` and `docker push` <repository>:<Git SHA>.
#   - jars go to <emr_code_prefix_uri>jars/<Git SHA>/<jar name> with the sha256 as object metadata.
#   - the ECR login password travels through a pipe (--password-stdin) and is never an argument.
#     Docker stores the 12-hour ECR token in its normal credential store.
#
# ENVIRONMENT VARIABLES (names only; none holds a secret)
#   AWS_PROFILE                       an identity that may push to the services repository and put
#                                     objects under emr-code/ (the app-deploy role, contract 7.5).
#   SCHOLARCHAIN_ALLOWED_ACCOUNT_ID   optional account guard.
#   SCHOLARCHAIN_OPS_DIR              manifests (default .ops).
#   SCHOLARCHAIN_SBT_TIMEOUT_S (3600), SCHOLARCHAIN_DOCKER_TIMEOUT_S (1800), SCHOLARCHAIN_AWS_TIMEOUT_S (120)
#
# OUTPUTS
#   $SCHOLARCHAIN_OPS_DIR/<env>/package-<sha12>/package-manifest.env and SHA256SUMS
#   (commit, image repository, tag, digest, jar names, sha256 and S3 URIs).
#
# EXIT CODES
#   0 success                      2 usage error
#   3 precondition refused (staging, dirty tree, stale check marker, missing outputs or tool,
#     jar key exists with different content, no jar found)
#   6 a command timed out         1 unexpected failure (build, push or upload failed)
#
# HUMAN APPROVAL POINT
#   Running the script is itself the human's act (no agent operator). Pushing an image does not
#   deploy it: a deployment still needs an approved plan checksum (scripts/deploy.sh apply).

set -Eeuo pipefail
# shellcheck source=lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
sc_init package.sh "${BASH_SOURCE[0]}"

SC_ENV="dev"
ONLY="all"
OUTPUTS_FILE_ARG=""
SKIP_CHECK_GATE=0

while [ $# -gt 0 ]; do
  case "$1" in
    --help | -h)
      sc_help "$SC_SELF"
      trap - EXIT ERR
      exit 0
      ;;
    --env)
      [ $# -ge 2 ] || sc_usage_error "--env needs a value"
      SC_ENV="$2"
      shift 2
      ;;
    --only)
      [ $# -ge 2 ] || sc_usage_error "--only needs a value"
      ONLY="$2"
      shift 2
      ;;
    --outputs-file)
      [ $# -ge 2 ] || sc_usage_error "--outputs-file needs a path"
      OUTPUTS_FILE_ARG="$2"
      shift 2
      ;;
    --skip-check-gate)
      SKIP_CHECK_GATE=1
      shift
      ;;
    --dry-run)
      SC_DRY_RUN=1
      shift
      ;;
    *) sc_usage_error "unknown argument '$1'" ;;
  esac
done

sc_step args
sc_require_env "$SC_ENV"
case "$ONLY" in all | jars | image) ;; *) sc_usage_error "--only must be all, jars or image" ;; esac
sc_refuse_staging package
sc_info "environment=$SC_ENV only=$ONLY dry_run=$SC_DRY_RUN"

sc_step preflight
sc_require_tools git sbt docker aws timeout

sc_step git
sc_require_clean_tree
COMMIT="$(sc_git_sha)"
SHA12="${COMMIT:0:12}"
sc_info "commit=$COMMIT image_tag=$COMMIT"

sc_step check-gate
if [ "$SKIP_CHECK_GATE" = 1 ]; then
  sc_warn "the sbt check marker gate is skipped (--skip-check-gate)"
elif [ -f .claude/hooks/verify-tests-ran.sh ]; then
  # Read-only: exit 0 when the marker is newer than every Scala and sbt source.
  if [ "$SC_DRY_RUN" = 1 ]; then
    sc_dry_print bash .claude/hooks/verify-tests-ran.sh --check
  elif ! bash .claude/hooks/verify-tests-ran.sh --check; then
    sc_die "$SC_E_REFUSED" "the sbt check marker is missing or older than a source file: run 'sbt check' first (or --skip-check-gate)"
  fi
else
  sc_warn ".claude/hooks/verify-tests-ran.sh not found; the check gate cannot run"
fi

sc_step outputs
OPS="$(sc_ops_dir)"
OUTPUTS="${OUTPUTS_FILE_ARG:-$OPS/$SC_ENV/outputs.json}"
REPO_URL="<account-id>.dkr.ecr.${SC_REGION}.amazonaws.com/scholarchain-${SC_ENV}-services"
CODE_PREFIX_URI="s3://<artifact-bucket>/emr-code/env=${SC_ENV}/scope=bounded/"
if [ -f "$OUTPUTS" ]; then
  REPO_URL="$(sc_json_get "$OUTPUTS" ecr_repository_url)"
  CODE_PREFIX_URI="$(sc_json_get "$OUTPUTS" emr_code_prefix_uri)"
  [ -n "$REPO_URL" ] && [ -n "$CODE_PREFIX_URI" ] ||
    sc_die "$SC_E_REFUSED" "$OUTPUTS lacks ecr_repository_url or emr_code_prefix_uri"
elif [ "$SC_DRY_RUN" = 1 ]; then
  sc_warn "dry-run: outputs file $OUTPUTS not found; using placeholders"
else
  sc_die "$SC_E_REFUSED" "outputs file $OUTPUTS not found: apply the infrastructure first (scripts/deploy.sh apply writes it)"
fi
sc_safe_token "ecr_repository_url" "$REPO_URL"
sc_safe_token "emr_code_prefix_uri" "$CODE_PREFIX_URI"
REGISTRY="${REPO_URL%%/*}"
REPO_NAME="${REPO_URL#*/}"
case "$CODE_PREFIX_URI" in s3://*/) ;; *) sc_die "$SC_E_REFUSED" "emr_code_prefix_uri must look like s3://bucket/prefix/" ;; esac
CODE_BUCKET="${CODE_PREFIX_URI#s3://}"
CODE_BUCKET="${CODE_BUCKET%%/*}"
CODE_KEY_PREFIX="${CODE_PREFIX_URI#s3://"$CODE_BUCKET"/}"
sc_info "repository=$REPO_NAME code_bucket=$CODE_BUCKET code_key_prefix=$CODE_KEY_PREFIX"

sc_step identity
sc_aws_identity

JAR_NAMES=()
JAR_SHAS=()
JAR_URIS=()
IMAGE_DIGEST="none"

find_jar() {
  # find_jar <module-dir> -> newest assembly jar of the module
  local dir="$1" newest=""
  # shellcheck disable=SC2012
  newest="$(ls -t "$dir"/target/scala-*/scholarchain-*.jar 2>/dev/null | head -n 1 || true)"
  [ -n "$newest" ] || sc_die "$SC_E_REFUSED" "no assembly jar under $dir/target/scala-*/ after 'sbt packageJobs'"
  printf '%s' "$newest"
}

if [ "$ONLY" = all ] || [ "$ONLY" = jars ]; then
  sc_step build-jars
  sc_run "$SC_SBT_TIMEOUT_S" sbt -batch packageJobs

  sc_step publish-jars
  for module in modules/hadoop modules/entity-resolution modules/spark; do
    if [ "$SC_DRY_RUN" = 1 ]; then
      jar="$module/target/scala-<version>/scholarchain-<name>-<version>.jar"
      sha="<sha256>"
      name="$(basename "$jar")"
    else
      jar="$(find_jar "$module")"
      sha="$(sc_sha256 "$jar")"
      name="$(basename "$jar")"
      sc_safe_token "jar name" "$name"
    fi
    key="${CODE_KEY_PREFIX}jars/${COMMIT}/${name}"
    uri="s3://${CODE_BUCKET}/${key}"
    sc_info "jar=$jar sha256=$sha target=$uri"
    JAR_NAMES+=("$name")
    JAR_SHAS+=("$sha")
    JAR_URIS+=("$uri")
    if [ "$SC_DRY_RUN" = 1 ]; then
      sc_dry_print aws s3api head-object --bucket "$CODE_BUCKET" --key "$key" --query 'Metadata.sha256' --output text
      sc_dry_print aws s3 cp "$jar" "$uri" --metadata "sha256=$sha" --only-show-errors
      continue
    fi
    existing=""
    if existing="$(sc_timeout "$SC_AWS_TIMEOUT_S" aws s3api head-object --bucket "$CODE_BUCKET" --key "$key" --query 'Metadata.sha256' --output text 2>/dev/null)"; then
      if [ "$existing" = "$sha" ]; then
        sc_info "jar already published with the same sha256: skipped"
        continue
      fi
      sc_die "$SC_E_REFUSED" "$uri exists with a different sha256 (jar keys are immutable per Git SHA): rebuild from a new commit"
    fi
    sc_run "$SC_AWS_TIMEOUT_S" aws s3 cp "$jar" "$uri" --metadata "sha256=$sha" --only-show-errors
  done
fi

if [ "$ONLY" = all ] || [ "$ONLY" = image ]; then
  sc_step build-image
  sc_run "$SC_SBT_TIMEOUT_S" sbt -batch dockerLocal

  sc_step push-image
  IMAGE_URI="${REPO_URL}:${COMMIT}"
  pushed=0
  if [ "$SC_DRY_RUN" != 1 ]; then
    if sc_timeout "$SC_AWS_TIMEOUT_S" aws ecr describe-images --repository-name "$REPO_NAME" --image-ids "imageTag=${COMMIT}" --query 'imageDetails[0].imageDigest' --output text >/dev/null 2>&1; then
      pushed=1
      sc_warn "image tag $COMMIT already exists in $REPO_NAME: tags are immutable, nothing is pushed"
    fi
  fi
  if [ "$pushed" = 0 ]; then
    if [ "$SC_DRY_RUN" = 1 ]; then
      printf '::dry-run:: %s | %s\n' \
        "$(sc_quote aws ecr get-login-password --region "$SC_REGION")" \
        "$(sc_quote docker login --username AWS --password-stdin "$REGISTRY")"
    else
      printf '::exec:: %s | %s\n' \
        "$(sc_quote aws ecr get-login-password --region "$SC_REGION")" \
        "$(sc_quote docker login --username AWS --password-stdin "$REGISTRY")"
      sc_timeout "$SC_AWS_TIMEOUT_S" aws ecr get-login-password --region "$SC_REGION" |
        sc_timeout "$SC_DOCKER_TIMEOUT_S" docker login --username AWS --password-stdin "$REGISTRY"
    fi
    sc_run "$SC_DOCKER_TIMEOUT_S" docker tag scholarchain-services:local "$IMAGE_URI"
    sc_run "$SC_DOCKER_TIMEOUT_S" docker push "$IMAGE_URI"
  fi
  sc_capture IMAGE_DIGEST "sha256:<digest>" "$SC_AWS_TIMEOUT_S" \
    aws ecr describe-images --repository-name "$REPO_NAME" --image-ids "imageTag=${COMMIT}" \
    --query 'imageDetails[0].imageDigest' --output text
  sc_info "image=${REPO_NAME}:${COMMIT} digest=$IMAGE_DIGEST"
fi

sc_step manifest
OUT_DIR="$OPS/$SC_ENV/package-$SHA12"
if [ "$SC_DRY_RUN" = 1 ]; then
  sc_info "dry-run: would write $OUT_DIR/package-manifest.env and $OUT_DIR/SHA256SUMS"
else
  mkdir -p "$OUT_DIR"
  {
    printf 'schema=scholarchain-package/v1\n'
    printf 'environment=%s\ncommit=%s\nimage_tag=%s\n' "$SC_ENV" "$COMMIT" "$COMMIT"
    printf 'image_repository=%s\nimage_digest=%s\n' "$REPO_NAME" "$IMAGE_DIGEST"
    printf 'created_utc=%s\n' "$(sc_utc_iso)"
    for i in "${!JAR_NAMES[@]}"; do
      printf 'jar_%s=%s %s\n' "$i" "${JAR_SHAS[$i]}" "${JAR_URIS[$i]}"
    done
  } >"$OUT_DIR/package-manifest.env"
  : >"$OUT_DIR/SHA256SUMS"
  for i in "${!JAR_NAMES[@]}"; do
    printf '%s  %s\n' "${JAR_SHAS[$i]}" "${JAR_NAMES[$i]}" >>"$OUT_DIR/SHA256SUMS"
  done
  sc_info "wrote $OUT_DIR/package-manifest.env"
fi
