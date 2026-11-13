#!/usr/bin/env bash
# Shared helpers for datasets/scripts/*.sh. Sourced, never executed directly.
# Owner: dataset-engineer.
set -euo pipefail

DATASET_SCRIPTS_VERSION="1"

# Directory layout, resolved from this file's location (no dependence on the caller's cwd).
DATASET_SCRIPTS_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
DATASETS_DIR="$(cd -- "${DATASET_SCRIPTS_DIR}/.." && pwd -P)"
DATASETS_SAMPLES_DIR="${DATASETS_DIR}/samples"
DATASETS_WORK_DIR_DEFAULT="${DATASETS_DIR}/.work"
DATASETS_MANIFEST="${DATASETS_DIR}/dataset-manifest.yaml"

log() { printf '[%s] %s\n' "${0##*/}" "$*" >&2; }
die() { log "ERROR: $*"; exit 1; }

# Prints the python interpreter to use (python3 preferred).
find_python() {
  if command -v python3 >/dev/null 2>&1 && python3 -c 'import sys; sys.exit(0 if sys.version_info >= (3, 8) else 1)' >/dev/null 2>&1; then
    printf 'python3\n'
  elif command -v python >/dev/null 2>&1 && python -c 'import sys; sys.exit(0 if sys.version_info >= (3, 8) else 1)' >/dev/null 2>&1; then
    printf 'python\n'
  else
    die "Python 3.8+ is required (python3 or python on PATH)."
  fi
}

# sha256 of a file, hex only.
sha256_of() {
  local f="$1"
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum -- "$f" | awk '{print $1}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 -- "$f" | awk '{print $1}'
  else
    die "sha256sum or shasum is required."
  fi
}

# md5 of a file, hex only (used only to verify a publisher's .md5 file; sha256 remains the record).
md5_of() {
  local f="$1"
  if command -v md5sum >/dev/null 2>&1; then
    md5sum -- "$f" | awk '{print $1}'
  elif command -v md5 >/dev/null 2>&1; then
    md5 -q -- "$f"
  else
    die "md5sum or md5 is required to verify a published md5."
  fi
}

# Absolute path of a possibly non-existent file or directory. The longest existing
# ancestor is canonicalized (symlinks resolved); the non-existent tail is appended
# as given and may not contain '.' or '..' components. Creates nothing.
abs_path() {
  local p="$1" d rest=""
  [[ "$p" == /* ]] || p="${PWD}/${p}"
  d="$p"
  while [[ ! -d "$d" ]]; do
    rest="/$(basename -- "$d")${rest}"
    d="$(dirname -- "$d")"
  done
  case "${rest}/" in
    */../*|*/./*) die "Path '$1' has '.' or '..' components below a directory that does not exist yet." ;;
  esac
  printf '%s%s\n' "$(cd -- "$d" && pwd -P)" "$rest"
}

# Fails if path $1 is inside datasets/samples (samples are hand-written synthetic files only).
refuse_samples_dir() {
  local p="$1"
  case "$p/" in
    "${DATASETS_SAMPLES_DIR}/"*) die "Refusing to write under ${DATASETS_SAMPLES_DIR}: samples are synthetic only. Use ${DATASETS_WORK_DIR_DEFAULT}." ;;
  esac
}

# Positive integer check.
is_uint() { [[ "$1" =~ ^[0-9]+$ ]] && [[ "$1" -gt 0 ]]; }
