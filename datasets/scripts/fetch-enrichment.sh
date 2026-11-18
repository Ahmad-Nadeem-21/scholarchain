#!/usr/bin/env bash
# Bounded, rate-limited, resumable PUBLIC-API fetch of enrichment records for a DBLP subset:
# OpenAlex (works by DOI, then authors), Crossref (works by DOI), ORCID (public record by iD).
# Owner: dataset-engineer. Per-source facts, terms and verification status are in
# datasets/dataset-manifest.yaml. The HUMAN runs this under the Phase 15 gate; it writes only
# under datasets/.work/ (never S3, never datasets/samples/), and only ever contacts the one
# source named on the command line.
#
# Credentials and contact addresses come from environment variables and are never printed,
# written to a file, or put in a URL:
#   OPENALEX_API_KEY    optional (free key: higher daily budget and 30 req/s; keyless works but is small)
#   CROSSREF_MAILTO     contact address for Crossref's polite pool (required unless --anonymous)
#   ORCID_ACCESS_TOKEN  optional bearer token for the ORCID public API
set -euo pipefail
# shellcheck source=datasets/scripts/common.sh
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"

usage() {
  cat <<'EOF'
Usage: fetch-enrichment.sh SOURCE --subset-dir DIR --label FIXTURE|REAL-DATA [options]

  SOURCE            openalex | crossref | orcid
  --subset-dir DIR  Output directory of subset-dblp.sh build for the LARGEST subset
                    (contains dois.txt and orcids.txt)
  --out-dir DIR     Default datasets/.work/enrichment (a subfolder per source is created)
  --label L         Required: FIXTURE or REAL-DATA (milestone M5)
  --dry-run         Print the plan (units, requests, minimum duration); no network access

Bounds (defaults in parentheses; they apply per run, finished units are kept on rerun):
  --max-requests N  openalex 3000, crossref 12000, orcid 20000 (soft: checked before each unit)
  --max-records N   openalex 150000, crossref 150000, orcid 20000
  --orcid-priority-list FILE
                    orcid only (D-07 option C): FILE (the 10k subset's orcids.txt) is fetched first,
                    then the other iDs of --subset-dir in fixed hash order (orcid-fill-hash-v1:
                    sha256 of the scheme name, 0x1f and the iD; first 8 bytes, ascending) up to
                    --max-records. Without it: the first N iDs in sorted order (option A).
  --max-cost-usd X  openalex only: stop at this reported cost
  --max-authors N   openalex authors stage (default 300000)
  --rps R           requests per second (openalex 8, or 20 with a key; crossref 8, max 10; orcid 10, max 12)
  --workers W       concurrent requests (openalex 3, crossref 3 max, orcid 4)
  --batch-size N    ids per request (openalex 100 max, crossref 50) or per resume unit (orcid 25)
  --stage works|authors|all   openalex only (default all)
  --mode auto|batch|single    crossref only: multi-DOI filter or one request per DOI
  --anonymous       crossref without CROSSREF_MAILTO (public pool, 4 req/s, 1 concurrent)
  --restart         discard parts made with other input or parameters
  --select CSV, --author-select CSV, --author-filter NAME, --base-url URL, --retries N,
  --backoff-base S, --timeout S

Rerun the same command to resume after a stop or an error (exit 3).
EOF
}

if [[ $# -eq 0 ]]; then usage >&2; exit 1; fi
case "$1" in -h|--help) usage; exit 0 ;; esac
source_name="$1"; shift
case "$source_name" in openalex|crossref|orcid) ;; *) usage >&2; die "SOURCE must be openalex, crossref or orcid." ;; esac

out_dir="" has_out=0
pass=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    -h|--help) usage; exit 0 ;;
    --out-dir) [[ $# -ge 2 && -n "$2" ]] || die "Option --out-dir needs a value."; out_dir="$2"; has_out=1; shift 2 ;;
    *) pass+=("$1"); shift ;;
  esac
done
out_dir="$(abs_path "${out_dir:-$DATASETS_WORK_DIR_DEFAULT/enrichment}")"
refuse_samples_dir "$out_dir"
[[ $has_out -eq 0 ]] || log "out-dir: $out_dir"

py="$(find_python)"
exec "$py" "$DATASET_SCRIPTS_DIR/lib/fetch_enrichment.py" "$source_name" --out-dir "$out_dir" ${pass[@]+"${pass[@]}"}
