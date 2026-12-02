#!/usr/bin/env bash
# Applies the state machine with Terraform/OpenTofu, starts an execution via boto3, expects SUCCEEDED,
# then destroys. If STATEHELM_ENDPOINT is unset, starts Postgres (docker, port 54330) and the app jar.
# Usage: infra/terraform-test/run.sh [--no-shim]   (--no-shim shows the raw missing-RPC failure)
set -euo pipefail
cd "$(dirname "$0")"
ROOT="$(cd ../.. && pwd)"
TF="$(command -v tofu || command -v terraform || true)"
[ -n "$TF" ] || { echo "neither tofu nor terraform installed"; exit 2; }
export DOCKER_HOST="${DOCKER_HOST:-unix://~/.orbstack/run/docker.sock}"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home}"
PY="$ROOT/tests/chaos/.venv/bin/python"
if [ ! -x "$PY" ]; then python3 -m venv "$ROOT/tests/chaos/.venv"; "$ROOT/tests/chaos/.venv/bin/pip" install -q -r "$ROOT/tests/chaos/requirements.txt"; fi

CLEANUP=()
cleanup() { for ((i=${#CLEANUP[@]}-1; i>=0; i--)); do eval "${CLEANUP[i]}" || true; done; }
trap cleanup EXIT

if [ -z "${STATEHELM_ENDPOINT:-}" ]; then
  JAR="$ROOT/statehelm-app/target/statehelm-app-0.1.0-SNAPSHOT.jar"
  [ -f "$JAR" ] || (cd "$ROOT" && mvn -pl statehelm-app -am package -DskipTests -q)
  docker run -d --rm --name statehelm-tf-pg -e POSTGRES_DB=statehelm -e POSTGRES_USER=statehelm \
    -e POSTGRES_PASSWORD=statehelm -p 127.0.0.1:54330:5432 postgres:16-alpine >/dev/null
  CLEANUP+=("docker rm -f statehelm-tf-pg >/dev/null")
  sleep 6
  STATEHELM_AUTH_MODE=DEV_BYPASS STATEHELM_DB_URL=jdbc:postgresql://127.0.0.1:54330/statehelm \
    "$JAVA_HOME/bin/java" -jar "$JAR" --server.port=18090 >"$(pwd)/app.log" 2>&1 &
  CLEANUP+=("kill $!")
  STATEHELM_ENDPOINT=http://127.0.0.1:18090
  for _ in $(seq 1 60); do curl -sf "$STATEHELM_ENDPOINT/actuator/health" >/dev/null && break; sleep 1; done
fi
if [ "${1:-}" != "--no-shim" ]; then
  # The AWS provider calls RPCs Statehelm does not implement yet; see shim.py.
  python3 shim.py 18091 "$STATEHELM_ENDPOINT" &
  CLEANUP+=("kill $!")
  sleep 1
  TF_ENDPOINT=http://127.0.0.1:18091
else
  TF_ENDPOINT="$STATEHELM_ENDPOINT"
fi
export TF_VAR_endpoint="$TF_ENDPOINT"

"$TF" init -upgrade -input=false -no-color >/dev/null
CLEANUP+=("'$TF' destroy -auto-approve -input=false -no-color >/dev/null")
"$TF" apply -auto-approve -input=false -no-color
ARN="$("$TF" output -raw state_machine_arn)"
echo "state machine: $ARN"

"$PY" - "$STATEHELM_ENDPOINT" "$ARN" <<'PY'
import sys, time, json, boto3
ep, arn = sys.argv[1:3]
c = boto3.client("stepfunctions", endpoint_url=ep, region_name="us-east-1",
                 aws_access_key_id="test", aws_secret_access_key="test")
ex = c.start_execution(stateMachineArn=arn, input="{}")["executionArn"]
for _ in range(30):
    d = c.describe_execution(executionArn=ex)
    if d["status"] != "RUNNING":
        break
    time.sleep(0.5)
print("execution status:", d["status"], d.get("output"))
sys.exit(0 if d["status"] == "SUCCEEDED" else 1)
PY
echo "terraform test: PASS (destroy runs on exit)"
