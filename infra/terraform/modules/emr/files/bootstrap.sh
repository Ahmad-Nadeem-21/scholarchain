#!/bin/bash
# EMR bootstrap action for the ScholarChain bounded pipeline.
# The cluster has no internet access, so this script installs nothing. It records provenance
# markers on every node (cluster tagging is done by the launcher). No secret is read or written.
set -euo pipefail

marker_dir=/etc/scholarchain
sudo mkdir -p "${marker_dir}"
{
  echo "bootstrap=scholarchain-emr-v1"
  echo "date_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "node=$(hostname)"
} | sudo tee "${marker_dir}/bootstrap.txt" >/dev/null
