#!/usr/bin/env bash
# Bounded, idempotent retrieval of the first bytes of one dataset file.
# Owner: dataset-engineer. See datasets/README.md and datasets/schemas/manifest-fields.md.
#
# Default behaviour is BOUNDED: at most 1 MiB is written, enforced twice (an HTTP Range
# request and a local byte cap, so a server that ignores Range is still cut off).
# Anything above the 64 MiB ceiling, or a whole file, needs the explicit --full flag.
# Output goes to datasets/.work/<dataset>/ (untracked). Writing under datasets/samples/
# is refused.
set -euo pipefail
# shellcheck source=datasets/scripts/common.sh
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"

DEFAULT_MAX_BYTES=1048576     # 1 MiB
CEILING_MAX_BYTES=67108864    # 64 MiB; above this --full is required
DEFAULT_TIMEOUT_SECONDS=300
FULL_TIMEOUT_SECONDS=7200     # default transfer limit for --full (about 1 GB DBLP snapshot)
DROPS_BASE="https://drops.dagstuhl.de/storage/artifacts/dblp/xml"   # dblp-YYYY-MM-DD.xml.gz and .md5 sit under <year>/
DBLP_DTD_URL="https://dblp.org/xml/dblp.dtd"

usage() {
  cat <<'EOF'
Usage: fetch-sample.sh --dataset ID [options]

Required:
  --dataset ID            One of: dblp openalex orcid crossref semantic_scholar

Options:
  --snapshot YYYY-MM-DD   dblp only: use the monthly DROPS snapshot
                          https://drops.dagstuhl.de/storage/artifacts/dblp/xml/<YYYY>/dblp-<date>.xml.gz
                          (URL pattern read on the DROPS artifact page for 2026-11-01). With --full the
                          file's published .md5 is fetched and MUST match, and gzip -t must pass.
  --with-dtd              dblp only: also fetch the DTD (13 KB, complete file) as dblp.dtd next to the
                          dump; Hadoop needs it for named entities (scholarchain.hadoop.dblp.dtd-path).
  --url URL               HTTPS URL of one file. Required for every dataset except dblp,
                          because their data URLs are UNVERIFIED in the manifest.
                          dblp default: https://dblp.org/xml/dblp.xml.gz (docs/course-spec.md line 498).
  --max-bytes N           Byte cap (default 1048576). Must be <= 67108864 unless --full.
  --full                  EXPLICIT OPT-IN: fetch the whole file with no byte cap (default
                          timeout 7200 s instead of 300 s; an interrupted transfer resumes from
                          <file>.part when the command is rerun). Never use without an approved
                          work order (size and cost).
  --name NAME             Output base name (default: last URL path segment, sanitized).
  --out-dir DIR           Output root (default: datasets/.work). Not under datasets/samples.
  --timeout SECONDS       Transfer time limit (default 300; 7200 with --full).
  --auth-header-name H    HTTP header name for an API key (for example for Semantic Scholar).
  --auth-header-env VAR   Name of the environment variable that holds the key value.
                          The value is passed to curl on stdin and is never printed.
                          With these options set, HTTP redirects are refused, so the
                          key is never forwarded to another host.
  --force                 Re-fetch even if a verified copy exists.
  --dry-run               Print the plan and exit. No network access, no files written.
  -h, --help              Show this help.

Outputs (in <out-dir>/<dataset>/):
  <file>                     bounded: <name>.first-<N>-bytes ; --full: <name>
  <file>.sha256              sha256sum format
  <file>.provenance.json     dataset, source_url (no query string), retrieval time, bounds, size, sha256,
                             and with --snapshot: snapshot_date, upstream_md5, md5_verified

Idempotent: if <file>, its .sha256 and its provenance exist, the checksum verifies, and
the provenance records the same URL and bound, nothing is fetched.
EOF
}

dataset="" url="" max_bytes="" full=0 force=0 dry_run=0 name="" out_dir=""
timeout_s="" auth_name="" auth_env="" snapshot="" with_dtd=0

need_val() { [[ $# -ge 2 && -n "$2" ]] || die "Option $1 needs a value."; }

while [[ $# -gt 0 ]]; do
  case "$1" in
    --dataset) need_val "$@"; dataset="$2"; shift 2 ;;
    --url) need_val "$@"; url="$2"; shift 2 ;;
    --max-bytes) need_val "$@"; max_bytes="$2"; shift 2 ;;
    --full) full=1; shift ;;
    --name) need_val "$@"; name="$2"; shift 2 ;;
    --out-dir) need_val "$@"; out_dir="$2"; shift 2 ;;
    --timeout) need_val "$@"; timeout_s="$2"; shift 2 ;;
    --snapshot) need_val "$@"; snapshot="$2"; shift 2 ;;
    --with-dtd) with_dtd=1; shift ;;
    --auth-header-name) need_val "$@"; auth_name="$2"; shift 2 ;;
    --auth-header-env) need_val "$@"; auth_env="$2"; shift 2 ;;
    --force) force=1; shift ;;
    --dry-run) dry_run=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; die "Unknown argument: $1" ;;
  esac
done

case "$dataset" in
  dblp|openalex|orcid|crossref|semantic_scholar) ;;
  "") usage >&2; die "--dataset is required." ;;
  *) die "Unknown dataset '$dataset'. Known: dblp openalex orcid crossref semantic_scholar." ;;
esac

if [[ -n "$snapshot" || $with_dtd -eq 1 ]]; then
  [[ "$dataset" == dblp ]] || die "--snapshot and --with-dtd apply to --dataset dblp only."
fi
if [[ -n "$snapshot" ]]; then
  [[ -z "$url" ]] || die "--snapshot and --url are mutually exclusive."
  [[ "$snapshot" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}$ ]] || die "--snapshot must look like 2026-11-01."
  url="${DROPS_BASE}/${snapshot%%-*}/dblp-${snapshot}.xml.gz"
fi
if [[ -z "$url" ]]; then
  case "$dataset" in
    dblp) url="https://dblp.org/xml/dblp.xml.gz" ;;
    *) die "--url is required for '$dataset': the manifest has no verified data URL (see datasets/dataset-manifest.yaml, source.data_urls_status)." ;;
  esac
fi

[[ "$url" == https://* ]] || die "Only https:// URLs are accepted."
[[ "$url" != *[[:space:]\"\\]* ]] || die "URL contains whitespace, a quote, or a backslash."
source_url="${url%%[?#]*}"   # never record query strings (pre-signed URL signatures)

if [[ $full -eq 1 ]]; then
  [[ -z "$max_bytes" ]] || die "--full and --max-bytes are mutually exclusive."
else
  max_bytes="${max_bytes:-$DEFAULT_MAX_BYTES}"
  is_uint "$max_bytes" || die "--max-bytes must be a positive integer."
  if [[ "$max_bytes" -gt "$CEILING_MAX_BYTES" ]]; then
    die "--max-bytes $max_bytes exceeds the ${CEILING_MAX_BYTES}-byte ceiling. A larger fetch requires --full and an approved work order."
  fi
fi
if [[ -z "$timeout_s" ]]; then
  if [[ $full -eq 1 ]]; then timeout_s="$FULL_TIMEOUT_SECONDS"; else timeout_s="$DEFAULT_TIMEOUT_SECONDS"; fi
fi
is_uint "$timeout_s" || die "--timeout must be a positive integer."

if [[ -n "$auth_name" || -n "$auth_env" ]]; then
  [[ -n "$auth_name" && -n "$auth_env" ]] || die "--auth-header-name and --auth-header-env must be given together."
  [[ "$auth_name" =~ ^[A-Za-z0-9-]+$ ]] || die "Invalid header name."
  [[ "$auth_env" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]] || die "Invalid environment variable name."
fi

if [[ -z "$name" ]]; then
  name="${source_url##*/}"
fi
name="$(printf '%s' "$name" | tr -c 'A-Za-z0-9._-' '_')"
[[ -n "$name" && "$name" != "." && "$name" != ".." ]] || die "Could not derive an output name; pass --name."

if [[ $full -eq 1 ]]; then
  fname="$name"
else
  fname="${name}.first-${max_bytes}-bytes"
fi

out_root="$(abs_path "${out_dir:-$DATASETS_WORK_DIR_DEFAULT}")"
refuse_samples_dir "$out_root"
dest_dir="${out_root}/${dataset}"
refuse_samples_dir "$dest_dir"
target="${dest_dir}/${fname}"

log "dataset:     $dataset"
log "source_url:  $source_url"
if [[ $full -eq 1 ]]; then
  log "bound:       NONE (--full, explicit opt-in)"
else
  log "bound:       first $max_bytes bytes (HTTP Range + local cap)"
fi
log "target:      $target"
log "timeout:     ${timeout_s}s"
md5_url=""
if [[ -n "$snapshot" && $full -eq 1 ]]; then
  md5_url="${source_url}.md5"
  log "md5 check:   ${md5_url} (must match)"
fi
[[ $with_dtd -eq 0 ]] || log "dtd:         ${DBLP_DTD_URL} -> ${dest_dir}/dblp.dtd"
[[ -z "$auth_env" ]] || log "auth header: '$auth_name' from env var $auth_env (value not shown)"

if [[ $dry_run -eq 1 ]]; then
  log "dry run: no network access, nothing written."
  exit 0
fi

if [[ -n "$auth_env" ]]; then
  [[ -n "${!auth_env:-}" ]] || die "Environment variable $auth_env is not set or empty."
  [[ "${!auth_env}" != *[$'\n\r'\"\\]* ]] || die "Value of $auth_env contains characters that cannot be passed safely."
fi

command -v curl >/dev/null 2>&1 || die "curl is required."

# The DTD is a complete 13 KB file, so it is fetched whole by a nested (idempotent) call.
if [[ $with_dtd -eq 1 ]]; then
  bash "${BASH_SOURCE[0]}" --dataset dblp --url "$DBLP_DTD_URL" --full --name dblp.dtd --timeout 300 \
    --out-dir "$out_root"
fi

# Idempotency check.
if [[ $force -eq 0 && -f "$target" && -f "${target}.sha256" && -f "${target}.provenance.json" ]]; then
  recorded="$(awk '{print $1}' "${target}.sha256")"
  actual="$(sha256_of "$target")"
  if [[ "$recorded" != "$actual" ]]; then
    die "Existing $target does not match its .sha256 (recorded $recorded, actual $actual). Inspect it, then rerun with --force."
  fi
  if grep -Fq "\"source_url\": \"${source_url}\"" "${target}.provenance.json"; then
    log "up to date: $target (sha256 $actual verified); nothing fetched."
    exit 0
  fi
  die "Existing $target came from a different source URL. Use another --name or --force."
fi

mkdir -p -- "$dest_dir"
if [[ $full -eq 1 ]]; then
  tmp="${target}.part"        # stable name: an interrupted --full transfer resumes from it
else
  tmp="${target}.tmp.$$"
fi
cleanup() {
  rm -f -- "${tmp}.sha256" "${tmp}.prov" "${tmp}.md5"
  [[ $full -eq 1 ]] || rm -f -- "$tmp"
}
trap cleanup EXIT

curl_args=(--fail --location --proto '=https' --proto-redir '=https' --silent --show-error
           --max-time "$timeout_s" --retry 2)
[[ $full -eq 0 ]] || curl_args+=(--continue-at -)
if [[ -n "$auth_env" ]]; then
  # Redirects are refused while an auth header is set. curl strips only Authorization and
  # Cookie on a cross-host redirect, not custom headers, so following one would send the
  # key to the redirect target. curl has no "same host only" follow mode, so every
  # redirect is refused (curl exits 47 before sending any request to the new location).
  curl_args+=(--max-redirs 0 --config -)
fi

# Turns a curl exit code into an error message and exits.
curl_failed() {
  if [[ "$1" -eq 47 && -n "$auth_env" ]]; then
    die "The URL answered with a redirect. Redirects are refused while --auth-header-env is set, so the key is never sent to another host. Resolve the final URL, check it is the intended host, and pass it with --url (without the auth options if that host does not need the key)."
  fi
  die "curl failed with exit code $1."
}

set +e
if [[ $full -eq 1 ]]; then
  if [[ -n "$auth_env" ]]; then
    printf 'header = "%s: %s"\n' "$auth_name" "${!auth_env}" | curl "${curl_args[@]}" --output "$tmp" -- "$url"
  else
    curl "${curl_args[@]}" --output "$tmp" -- "$url" </dev/null
  fi
  rc=$?
  set -e
  # 33 = range not satisfiable: a complete .part was resumed; the md5 and gzip checks below decide.
  [[ $rc -eq 0 || ( $rc -eq 33 && -s "$tmp" ) ]] || curl_failed "$rc"
else
  range="0-$((max_bytes - 1))"
  if [[ -n "$auth_env" ]]; then
    printf 'header = "%s: %s"\n' "$auth_name" "${!auth_env}" | curl "${curl_args[@]}" --range "$range" -- "$url" | head -c "$max_bytes" >"$tmp"
    statuses=("${PIPESTATUS[@]}")
    rc="${statuses[1]}"; head_rc="${statuses[2]}"
  else
    curl "${curl_args[@]}" --range "$range" -- "$url" </dev/null | head -c "$max_bytes" >"$tmp"
    statuses=("${PIPESTATUS[@]}")
    rc="${statuses[0]}"; head_rc="${statuses[1]}"
  fi
  set -e
  # 23 = curl write error, expected when head closes the pipe at the byte cap.
  [[ $rc -eq 0 || $rc -eq 23 ]] || curl_failed "$rc"
  [[ $head_rc -eq 0 ]] || die "head failed with exit code $head_rc."
fi

bytes="$(wc -c <"$tmp" | tr -d '[:space:]')"
[[ "$bytes" -gt 0 ]] || die "No bytes received."
if [[ $full -eq 0 && "$bytes" -gt "$max_bytes" ]]; then
  die "Internal error: wrote $bytes bytes, above the $max_bytes cap."
fi

upstream_md5="" md5_verified=false
if [[ $full -eq 1 && "$fname" == *.gz ]]; then
  gzip -t -- "$tmp" 2>/dev/null || { rm -f -- "$tmp"; die "gzip -t failed for the downloaded file (corrupt or truncated). The partial file was removed; rerun to download again."; }
  log "gzip -t:     ok"
fi
if [[ -n "$md5_url" ]]; then
  curl --fail --location --proto '=https' --proto-redir '=https' --silent --show-error --max-time 120 \
    --output "${tmp}.md5" -- "$md5_url" </dev/null || die "Could not fetch $md5_url."
  upstream_md5="$(head -c 4096 "${tmp}.md5" | grep -oE '[0-9a-fA-F]{32}' | head -n 1 | tr 'A-F' 'a-f')"
  [[ -n "$upstream_md5" ]] || die "No 32-hex-digit md5 found in $md5_url (format UNVERIFIED); not verifying, not accepting."
  actual_md5="$(md5_of "$tmp")"
  if [[ "$actual_md5" != "$upstream_md5" ]]; then
    rm -f -- "$tmp"
    die "md5 mismatch: published $upstream_md5, downloaded $actual_md5. The file was removed; rerun to download again."
  fi
  md5_verified=true
  log "md5:         $actual_md5 matches the published value"
fi

sha="$(sha256_of "$tmp")"
retrieved_at="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
if [[ $full -eq 1 ]]; then bounded=false; max_json=null; else bounded=true; max_json="$max_bytes"; fi

extra_json=""
if [[ -n "$snapshot" ]]; then
  # Extra fields for a pinned snapshot: the manifest's snapshot_date and checksums come from here.
  md5_json=null
  [[ -z "$upstream_md5" ]] || md5_json="\"${upstream_md5}\""
  extra_json=",
  \"snapshot_date\": \"${snapshot}\",
  \"upstream_md5\": ${md5_json},
  \"md5_verified\": ${md5_verified}"
fi

printf '%s  %s\n' "$sha" "$fname" >"${tmp}.sha256"
cat >"${tmp}.prov" <<EOF
{
  "dataset": "${dataset}",
  "source_url": "${source_url}",
  "retrieved_at_utc": "${retrieved_at}",
  "bounded": ${bounded},
  "max_bytes": ${max_json},
  "bytes_written": ${bytes},
  "sha256": "${sha}",
  "script": "datasets/scripts/fetch-sample.sh",
  "script_version": "${DATASET_SCRIPTS_VERSION}"${extra_json}
}
EOF

mv -f -- "$tmp" "$target"
mv -f -- "${tmp}.sha256" "${target}.sha256"
mv -f -- "${tmp}.prov" "${target}.provenance.json"
log "wrote $target ($bytes bytes, sha256 $sha)"
if [[ $full -eq 0 ]]; then
  log "note: a bounded prefix of a compressed file is a truncated archive by design; use make-sample.sh to extract complete records."
fi
