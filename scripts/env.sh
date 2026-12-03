#!/usr/bin/env bash
# Sourced by the helper scripts (tests/chaos, bench, infra/terraform-test) to find Java 21 and Docker.
# A JAVA_HOME or DOCKER_HOST you already export is used as is. Otherwise only a JDK that reports
# version 21 is accepted.

is_java21() { [ -x "$1/bin/java" ] && "$1/bin/java" -version 2>&1 | grep -q 'version "21'; }

if [ -z "${JAVA_HOME:-}" ]; then
  candidates=()
  [ -x /usr/libexec/java_home ] && candidates+=("$(/usr/libexec/java_home -v 21 2>/dev/null)")
  if command -v brew >/dev/null 2>&1; then
    candidates+=("$(brew --prefix openjdk@21 2>/dev/null)/libexec/openjdk.jdk/Contents/Home")
  fi
  if command -v java >/dev/null 2>&1; then
    candidates+=("$(dirname "$(dirname "$(readlink -f "$(command -v java)" 2>/dev/null || command -v java)")")")
  fi
  for c in "${candidates[@]}"; do
    if [ -n "$c" ] && is_java21 "$c"; then export JAVA_HOME="$c"; break; fi
  done
fi
if [ -z "${JAVA_HOME:-}" ]; then
  echo "Java 21 not found. Install JDK 21 and set JAVA_HOME." >&2
  return 1 2>/dev/null || exit 1
fi

if [ -z "${DOCKER_HOST:-}" ] && [ ! -S /var/run/docker.sock ]; then
  for sock in "$HOME/.orbstack/run/docker.sock" "$HOME/.colima/default/docker.sock" "$HOME/.docker/run/docker.sock"; do
    if [ -S "$sock" ]; then export DOCKER_HOST="unix://$sock"; break; fi
  done
fi
