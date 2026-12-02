#!/bin/sh
# The gate: `devbox run ci`. One check per line; the first that fails ends the run.
# Nothing here needs Docker, a cluster or a credential. The mock's own tests need Docker (a
# Redis container) and are run by .github/workflows/run-tests.yml (./gradlew test).
set -eu
cd "$(dirname "$0")/.."

step() {
    printf '\n== %s\n' "$*"
    "$@"
}

step shellcheck scripts/*.sh
step hadolint --failure-threshold error Dockerfile
step actionlint .github/workflows/*.yml
# The Helm chart: lint, render, validate, unit tests and its agreement with the mock, in a
# script of its own because it loops over Kubernetes versions and values files.
step sh scripts/chart.sh

printf '\n== ci: all checks passed\n'
