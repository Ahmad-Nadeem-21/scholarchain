#!/usr/bin/env bash
# Offline, deterministic per-size filter of the enrichment files fetched for the largest subset.
# Owner: dataset-engineer. No network access; reads and writes only local directories
# (default output datasets/.work/enrichment-sized; never S3, never datasets/samples/).
# Writes <source>/size=<label>/<name>.jsonl.gz (+ .sha256, .provenance.json) and
# filter-manifest.json. See lib/filter_enrichment.py for the exact rules. Idempotent.
set -euo pipefail
# shellcheck source=datasets/scripts/common.sh
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"

usage() {
  cat <<'EOF'
Usage: filter-enrichment.sh --subset-root DIR --label FIXTURE|REAL-DATA [options]

  --subset-root DIR   subset-dblp.sh build output (datasets/.work/subset/<rule_id>), holding n10000/, n30000/, ... full/
  --enrich-dir DIR    fetch-enrichment.sh output (default datasets/.work/enrichment)
  --out-dir DIR       default datasets/.work/enrichment-sized
  --label L           Required: FIXTURE or REAL-DATA
  --sizes CSV         subset of size directories (default: all found)
  --allow-incomplete  accept inputs whose provenance says complete=false (not for final data)
EOF
}

[[ $# -gt 0 ]] || { usage >&2; exit 1; }
subset_root="" enrich_dir="$DATASETS_WORK_DIR_DEFAULT/enrichment" out_dir="$DATASETS_WORK_DIR_DEFAULT/enrichment-sized"
label="" sizes="" extra=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    -h|--help) usage; exit 0 ;;
    --subset-root|--enrich-dir|--out-dir|--label|--sizes)
      [[ $# -ge 2 && -n "$2" ]] || die "Option $1 needs a value."
      case "$1" in
        --subset-root) subset_root="$2" ;; --enrich-dir) enrich_dir="$2" ;; --out-dir) out_dir="$2" ;;
        --label) label="$2" ;; --sizes) sizes="$2" ;;
      esac
      shift 2 ;;
    --allow-incomplete) extra+=(--allow-incomplete); shift ;;
    *) die "Unknown argument: $1" ;;
  esac
done
[[ -n "$subset_root" ]] || die "--subset-root is required."
[[ "$label" == FIXTURE || "$label" == REAL-DATA ]] || die "--label must be FIXTURE or REAL-DATA."
subset_root="$(abs_path "$subset_root")"; enrich_dir="$(abs_path "$enrich_dir")"; out_dir="$(abs_path "$out_dir")"
refuse_samples_dir "$out_dir"
[[ -d "$subset_root" ]] || die "subset root not found: $subset_root"
[[ -d "$enrich_dir" ]] || die "enrichment directory not found: $enrich_dir"

py="$(find_python)"
exec "$py" "$DATASET_SCRIPTS_DIR/lib/filter_enrichment.py" --subset-root "$subset_root" --enrich-dir "$enrich_dir" \
  --out-dir "$out_dir" --label "$label" ${sizes:+--sizes "$sizes"} ${extra[@]+"${extra[@]}"}
