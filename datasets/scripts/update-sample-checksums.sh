#!/usr/bin/env bash
# Regenerate datasets/samples/SHA256SUMS from the sample files on disk (offline).
# Owner: dataset-engineer. Idempotent: the file is rewritten only when its content changes.
# Run after an intentional sample edit, then run validate-datasets.sh.
set -euo pipefail
# shellcheck source=datasets/scripts/common.sh
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"

sums="${DATASETS_SAMPLES_DIR}/SHA256SUMS"
tmp="${sums}.tmp.$$"
trap 'rm -f -- "$tmp"' EXIT

: >"$tmp"
while IFS= read -r rel; do
  printf '%s  %s\n' "$(sha256_of "${DATASETS_SAMPLES_DIR}/${rel}")" "$rel" >>"$tmp"
done < <(cd -- "$DATASETS_SAMPLES_DIR" && find . -type f ! -name SHA256SUMS ! -name README.md ! -name '*.tmp.*' | sed 's|^\./||' | LC_ALL=C sort)

if [[ -f "$sums" ]] && cmp -s "$tmp" "$sums"; then
  log "unchanged: $sums"
else
  mv -f -- "$tmp" "$sums"
  log "written: $sums"
fi
cat "$sums"
