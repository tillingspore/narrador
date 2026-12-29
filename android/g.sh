#!/usr/bin/env bash
# Roda o Gradle usando JAVA_HOME (ou Java 21 via mise, se disponível).
set -euo pipefail
cd "$(dirname "$(readlink -f "$0")")"
if [[ -z "${JAVA_HOME:-}" ]] && command -v mise >/dev/null 2>&1; then
    mise_java="$(mise where java@temurin-21.0.13.1+2.0.LTS 2>/dev/null || mise where java@21 2>/dev/null || true)"
    if [[ -n "$mise_java" ]]; then
        export JAVA_HOME="$mise_java"
    fi
fi
exec ./gradlew "$@"
