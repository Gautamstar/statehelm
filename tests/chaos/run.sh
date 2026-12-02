#!/usr/bin/env bash
# One-command chaos run: builds the jar if missing, sets up a venv, runs the test.
# Usage: tests/chaos/run.sh [--executions 200] [--lease 3] [--seed N]
set -euo pipefail
cd "$(dirname "$0")/../.."
export DOCKER_HOST="${DOCKER_HOST:-unix://~/.orbstack/run/docker.sock}"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home}"
[ -f statehelm-app/target/statehelm-app-0.1.0-SNAPSHOT.jar ] || mvn -pl statehelm-app -am package -DskipTests -q
[ -d tests/chaos/.venv ] || { python3 -m venv tests/chaos/.venv; tests/chaos/.venv/bin/pip install -q -r tests/chaos/requirements.txt; }
exec tests/chaos/.venv/bin/python tests/chaos/run_chaos.py "$@"
