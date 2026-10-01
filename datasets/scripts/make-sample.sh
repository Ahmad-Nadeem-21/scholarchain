#!/usr/bin/env bash
# Extract the first N complete records from a local dataset file (usually a bounded
# prefix written by fetch-sample.sh). Offline; never touches the network.
# Owner: dataset-engineer.
#
# Idempotent: output is replaced only when its content changes; a provenance sidecar
# records the input checksum, record counts, and whether the input was truncated.
# Output under datasets/samples/ is refused: committed samples are synthetic only.
set -euo pipefail
# shellcheck source=datasets/scripts/common.sh
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"

DEFAULT_RECORDS=100
CEILING_RECORDS=10000

usage() {
  cat <<'EOF'
Usage: make-sample.sh --format dblp-xml|jsonl --in FILE --out FILE [--records N] [--large]

  --format     dblp-xml (DBLP top-level records) or jsonl (one JSON object per line)
  --in         Input file, plain or gzip, possibly truncated
  --out        Output file (not under datasets/samples/)
  --records    Number of complete records (default 100, at most 10000 without --large)
  --large      Explicit opt-in to more than 10000 records
  -h, --help   Show this help

Writes <out>, <out>.sha256, and <out>.provenance.json.
EOF
}

format="" in="" out="" records="$DEFAULT_RECORDS" large=0
need_val() { [[ $# -ge 2 && -n "$2" ]] || die "Option $1 needs a value."; }
while [[ $# -gt 0 ]]; do
  case "$1" in
    --format) need_val "$@"; format="$2"; shift 2 ;;
    --in) need_val "$@"; in="$2"; shift 2 ;;
    --out) need_val "$@"; out="$2"; shift 2 ;;
    --records) need_val "$@"; records="$2"; shift 2 ;;
    --large) large=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; die "Unknown argument: $1" ;;
  esac
done

case "$format" in
  dblp-xml|jsonl) ;;
  *) usage >&2; die "--format must be dblp-xml or jsonl." ;;
esac
[[ -n "$in" && -f "$in" ]] || die "--in must name an existing file."
[[ -n "$out" ]] || die "--out is required."
is_uint "$records" || die "--records must be a positive integer."
if [[ $large -eq 0 && "$records" -gt "$CEILING_RECORDS" ]]; then
  die "--records $records exceeds $CEILING_RECORDS. Pass --large to opt in explicitly."
fi

out_abs="$(abs_path "$out")"
refuse_samples_dir "$out_abs"
mkdir -p -- "$(dirname -- "$out_abs")"

py="$(find_python)"
"$py" "${DATASET_SCRIPTS_DIR}/lib/extract_sample.py" \
  --format "$format" --in "$in" --out "$out_abs" --records "$records"
