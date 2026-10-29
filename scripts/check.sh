#!/usr/bin/env bash
# check.sh -- run the repository definition of done (sbt check) non-interactively.
# Owner: infra-engineer (docs/agents.md ownership map). Called by CI
# (.github/workflows/check.yml) and usable locally. Needs no AWS credentials:
# sbt check runs format check, compile, tests, and the contract tests that need
# no AWS, then markTestRun.
set -euo pipefail
cd "$(dirname "$0")/.."
exec sbt -batch check
