#!/usr/bin/env bash
# Runs the k6 benchmark against N fresh Statehelm replicas on one Postgres (docker, port 54331).
# Usage: bench/run.sh            (env: REPLICAS=1 VUS=32 DURATION=30s)
set -euo pipefail
cd "$(dirname "$0")"
ROOT="$(cd .. && pwd)"
export DOCKER_HOST="${DOCKER_HOST:-unix://~/.orbstack/run/docker.sock}"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home}"
REPLICAS="${REPLICAS:-1}"; VUS="${VUS:-32}"; DURATION="${DURATION:-30s}"
JAR="$ROOT/statehelm-app/target/statehelm-app-0.1.0-SNAPSHOT.jar"
[ -f "$JAR" ] || (cd "$ROOT" && mvn -pl statehelm-app -am package -DskipTests -q)
mkdir -p results
PIDS=()
cleanup() { for p in "${PIDS[@]:-}"; do kill "$p" 2>/dev/null || true; done; docker rm -f statehelm-bench-pg >/dev/null 2>&1 || true; }
trap cleanup EXIT
docker rm -f statehelm-bench-pg >/dev/null 2>&1 || true
docker run -d --rm --name statehelm-bench-pg -e POSTGRES_DB=statehelm -e POSTGRES_USER=statehelm \
  -e POSTGRES_PASSWORD=statehelm -p 127.0.0.1:54331:5432 postgres:16-alpine >/dev/null
sleep 6
python3 stub.py 18199 & PIDS+=($!)
for i in $(seq 0 $((REPLICAS-1))); do
  PORT=$((18100+i))
  STATEHELM_AUTH_MODE=DEV_BYPASS STATEHELM_DB_URL=jdbc:postgresql://127.0.0.1:54331/statehelm \
    "$JAVA_HOME/bin/java" -jar "$JAR" --server.port=$PORT --statehelm.targets.allow-private-addresses=true \
    >"results/replica$i.log" 2>&1 & PIDS+=($!)
  for _ in $(seq 1 60); do curl -sf "http://127.0.0.1:$PORT/actuator/health" >/dev/null && break; sleep 1; done
done
# k6 talks to replica 0; all replicas share the work queue in Postgres.
ENDPOINT=http://127.0.0.1:18100 VUS="$VUS" DURATION="$DURATION" k6 run --quiet bench.js
