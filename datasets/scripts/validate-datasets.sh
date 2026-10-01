#!/usr/bin/env bash
# Validate datasets/dataset-manifest.yaml and datasets/samples/ (offline).
# Owner: dataset-engineer.
#
# Usage: validate-datasets.sh [--strict]
#   --strict  also fail while any UNVERIFIED: or PENDING: placeholder remains
#             (gate for the integrated run; expected to fail in Phase 3).
# Requires Python 3.8+ with PyYAML.
set -euo pipefail
# shellcheck source=datasets/scripts/common.sh
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"

args=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --strict) args+=(--strict); shift ;;
    -h|--help) sed -n '2,9p' "${BASH_SOURCE[0]}"; exit 0 ;;
    *) die "Unknown argument: $1" ;;
  esac
done

py="$(find_python)"
"$py" "${DATASET_SCRIPTS_DIR}/lib/validate_datasets.py" --datasets-dir "$DATASETS_DIR" ${args[@]+"${args[@]}"}
