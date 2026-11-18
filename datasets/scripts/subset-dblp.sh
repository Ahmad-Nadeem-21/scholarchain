#!/usr/bin/env bash
# DBLP subset tool (offline): per-slice counts, then deterministic nested subsets.
# Owner: dataset-engineer. See datasets/schemas/subset-rules.md and datasets/subsets/.
#
#   subset-dblp.sh count --in DUMP --label REAL-DATA [--slices FILE...] [--out FILE]
#   subset-dblp.sh build --in DUMP --rule FILE --label REAL-DATA [--out-dir DIR] [--sizes 10000,30000,100000]
#
# Reads a local DBLP dump only. Never touches the network or S3. Output goes to
# datasets/.work/subset/ (untracked) and is refused under datasets/samples/.
# Idempotent: a rerun with the same input, rule, seed and sizes reports "unchanged".
set -euo pipefail
# shellcheck source=datasets/scripts/common.sh
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"

usage() {
  cat <<'EOF'
Usage:
  subset-dblp.sh count --in DUMP --label FIXTURE|REAL-DATA [options]
  subset-dblp.sh build --in DUMP --rule RULE.yaml --label FIXTURE|REAL-DATA [options]
  subset-dblp.sh materialize --dir BUILD_DIR

materialize: offline; writes <size>/dblp-subset.xml (uncompressed, byte-identical across runs) from
  each <size>/dblp-subset.xml.gz of an existing build and records sha256 and bytes of both in
  build-manifest.json. build does this itself; use materialize for a build made before D-07.
count options:
  --slices FILE...       Candidate rule files (default: every datasets/subsets/*.yaml with
                         kind: candidate-slice)
  --out FILE             Counts JSON (default datasets/.work/subset/slice-counts.json)
  --target-min N         Target range reported per slice (default 110000)
  --target-max N         (default 130000)
build options:
  --rule FILE            The chosen slice (a datasets/subsets/*.yaml file)
  --out-dir DIR          Output root (default datasets/.work/subset/<rule_id>)
  --sizes A,B,C          Nested sizes (default 10000,30000,100000); "full" is always written
  --seed S               Override the rule seed (recorded in every provenance file)
  --record-limit N       Override the rule's record_limit
  --allow-unbounded      Allow a rule with no include prefixes and no record_limit
common:
  --label L              Required: FIXTURE or REAL-DATA (milestone M5)
  --progress-every N     Progress line every N records on stderr (default 500000)
  -h, --help
EOF
}

mode="${1:-}"
case "$mode" in
  count|build|materialize) shift ;;
  -h|--help) usage; exit 0 ;;
  *) usage >&2; die "First argument must be count or build." ;;
esac

inp="" label="" out="" out_dir="" rule="" sizes="" seed="" limit="" progress="" tmin="" tmax="" bdir=""
unbounded=0
slices=()
need_val() { [[ $# -ge 2 && -n "$2" ]] || die "Option $1 needs a value."; }
while [[ $# -gt 0 ]]; do
  case "$1" in
    --in) need_val "$@"; inp="$2"; shift 2 ;;
    --dir) need_val "$@"; bdir="$2"; shift 2 ;;
    --label) need_val "$@"; label="$2"; shift 2 ;;
    --out) need_val "$@"; out="$2"; shift 2 ;;
    --out-dir) need_val "$@"; out_dir="$2"; shift 2 ;;
    --rule) need_val "$@"; rule="$2"; shift 2 ;;
    --sizes) need_val "$@"; sizes="$2"; shift 2 ;;
    --seed) need_val "$@"; seed="$2"; shift 2 ;;
    --record-limit) need_val "$@"; limit="$2"; shift 2 ;;
    --progress-every) need_val "$@"; progress="$2"; shift 2 ;;
    --target-min) need_val "$@"; tmin="$2"; shift 2 ;;
    --target-max) need_val "$@"; tmax="$2"; shift 2 ;;
    --allow-unbounded) unbounded=1; shift ;;
    --slices)
      shift
      while [[ $# -gt 0 && "$1" != --* ]]; do slices+=("$1"); shift; done
      [[ ${#slices[@]} -gt 0 ]] || die "--slices needs at least one file." ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; die "Unknown argument: $1" ;;
  esac
done

if [[ "$mode" == materialize ]]; then
  [[ -n "$bdir" && -d "$bdir" ]] || die "--dir must name an existing build output directory."
  bdir="$(abs_path "$bdir")"
  refuse_samples_dir "$bdir"
  py="$(find_python)"
  log "mode: materialize   dir: $bdir"
  exec "$py" "$DATASET_SCRIPTS_DIR/lib/subset_dblp.py" materialize --dir "$bdir"
fi

[[ -n "$inp" && -f "$inp" ]] || die "--in must name an existing DBLP dump (plain or .gz)."
case "$label" in FIXTURE|REAL-DATA) ;; *) die "--label must be FIXTURE or REAL-DATA." ;; esac

py="$(find_python)"
lib="$DATASET_SCRIPTS_DIR/lib/subset_dblp.py"
args=()
[[ -z "$progress" ]] || { is_uint "$progress" || die "--progress-every must be a positive integer."; args+=(--progress-every "$progress"); }

if [[ "$mode" == count ]]; then
  if [[ ${#slices[@]} -eq 0 ]]; then
    for f in "$DATASETS_DIR"/subsets/*.yaml; do
      grep -q '^kind: candidate-slice' "$f" && slices+=("$f")
    done
  fi
  [[ ${#slices[@]} -gt 0 ]] || die "No candidate slice files found under datasets/subsets/."
  out="$(abs_path "${out:-$DATASETS_WORK_DIR_DEFAULT/subset/slice-counts.json}")"
  refuse_samples_dir "$out"
  [[ -z "$tmin" ]] || { is_uint "$tmin" || die "--target-min must be a positive integer."; args+=(--target-min "$tmin"); }
  [[ -z "$tmax" ]] || { is_uint "$tmax" || die "--target-max must be a positive integer."; args+=(--target-max "$tmax"); }
  log "mode: count   label: $label   slices: ${#slices[@]}   out: $out"
  exec "$py" "$lib" count --in "$inp" --slices "${slices[@]}" --out "$out" --label "$label" ${args[@]+"${args[@]}"}
fi

[[ -n "$rule" && -f "$rule" ]] || die "--rule must name an existing rule file."
rule_id="$(sed -n 's/^rule_id:[[:space:]]*//p' "$rule" | head -n 1 | tr -d "\"' \r")"
[[ "$rule_id" =~ ^[A-Za-z0-9._-]+$ ]] || die "Could not read a simple rule_id from $rule."
out_dir="$(abs_path "${out_dir:-$DATASETS_WORK_DIR_DEFAULT/subset/$rule_id}")"
refuse_samples_dir "$out_dir"
[[ -z "$sizes" ]] || args+=(--sizes "$sizes")
[[ -z "$seed" ]] || args+=(--seed "$seed")
[[ -z "$limit" ]] || { is_uint "$limit" || die "--record-limit must be a positive integer."; args+=(--record-limit "$limit"); }
[[ $unbounded -eq 0 ]] || args+=(--allow-unbounded)
log "mode: build   label: $label   rule: $rule_id   out-dir: $out_dir"
exec "$py" "$lib" build --in "$inp" --rule "$rule" --out-dir "$out_dir" --label "$label" ${args[@]+"${args[@]}"}
