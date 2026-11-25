#!/usr/bin/env bash
# Regenerate every Phase 16 evaluation table and plot from experiments/eval/raw/ (and the pointers in
# raw/POINTERS.tsv). Run from the repository root. No AWS call, no model call, no sbt.
# Usage: bash experiments/eval/scripts/run_all.sh
# Group 2 needs the local Spark run directory (see eval_g2_graph.py); without it only the test counts are produced.
set -u
cd "$(dirname "$0")/../../.." || exit 2
status=0
run() {
  echo "== $*"
  "$@" || { echo "FAILED: $*" >&2; status=1; }
}
(cd experiments/eval/raw && sha256sum -c SHA256SUMS --quiet && sha256sum -c SHA256SUMS-ADDENDUM-v1.1 --quiet) || { echo "raw files changed since freeze" >&2; exit 3; }
run python -m unittest discover -s experiments/eval/tests
run python experiments/eval/scripts/eval_g1_er.py
run python experiments/eval/scripts/eval_g2_graph.py
run python experiments/eval/scripts/eval_g3_retrieval.py
run python experiments/eval/scripts/eval_g4_answers.py
run python experiments/eval/scripts/eval_g5_perf.py
run python experiments/eval/scripts/eval_g6_factory.py
run python experiments/eval/scripts/eval_g7_repro.py
run python experiments/eval/scripts/eval_plots.py
exit "$status"
