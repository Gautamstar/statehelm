#!/usr/bin/env bash
# Sourced by the helper scripts (tests/chaos, bench, infra/terraform-test) to find Java 21 and Docker.
# A JAVA_HOME or DOCKER_HOST you already export is used as is. Otherwise only a JDK that reports
# version 21 is accepted. Safe to source from scripts that run with `set -e`.

is_java21() { [ -x "$1/bin/java" ] && "$1/bin/java" -version 2>&1 | grep -q 'version "21'; }

find_java21() {
  local candidate
  if [ -x /usr/libexec/java_home ]; then
    candidate="$(/usr/libexec/java_home -v 21 2>/dev/null || true)"
    if [ -n "$candidate" ] && is_java21 "$candidate"; then echo "$candidate"; return 0; fi
  fi
  if command -v brew >/dev/null 2>&1; then
    candidate="$(brew --prefix openjdk@21 2>/dev/null || true)/libexec/openjdk.jdk/Contents/Home"
    if is_java21 "$candidate"; then echo "$candidate"; return 0; fi
  fi
  if command -v java >/dev/null 2>&1; then
    candidate="$(dirname "$(dirname "$(readlink -f "$(command -v java)" 2>/dev/null || command -v java)")")"
    if is_java21 "$candidate"; then echo "$candidate"; return 0; fi
  fi
  return 1
}

if [ -z "${JAVA_HOME:-}" ]; then
  if JAVA_HOME="$(find_java21)"; then
    export JAVA_HOME
  else
    unset JAVA_HOME
    echo "Java 21 not found. Install JDK 21 and set JAVA_HOME." >&2
    return 1 2>/dev/null || exit 1
  fi
fi

if [ -z "${DOCKER_HOST:-}" ] && [ ! -S /var/run/docker.sock ]; then
  for sock in "$HOME/.orbstack/run/docker.sock" "$HOME/.colima/default/docker.sock" "$HOME/.docker/run/docker.sock"; do
    if [ -S "$sock" ]; then export DOCKER_HOST="unix://$sock"; break; fi
  done
fi
