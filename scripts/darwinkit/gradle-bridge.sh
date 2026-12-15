#!/usr/bin/env bash
# Strict Gradle bridge used by xtool.yml (producer: gradle) when building
# ComposeApp.framework on Linux with darwinkit's Kotlin/Native overlay.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"

: "${XTOOL_WORK:?XTOOL_WORK must point to the prepared Kotlin/Native Linux->Apple directory}"
: "${DARWINKIT_KMP_INIT_SCRIPT:?DARWINKIT_KMP_INIT_SCRIPT must point to repos.init.gradle}"

extra_args=(
  --init-script "$DARWINKIT_KMP_INIT_SCRIPT"
  --dependency-verification=strict
  --no-configuration-cache
  --no-build-cache
  --no-daemon
  -PkiraUseMavenLocal=false
  -Porg.gradle.java.installations.auto-download=false
  -Pandroid.builder.sdkDownload=false
  -Pkotlin.compiler.execution.strategy=in-process
  "-Pkotlin.native.home=$XTOOL_WORK/kn"
)

if [[ "${KIRA_LINUX_NO_CRASHLYTICS:-true}" == "true" ]]; then
  extra_args+=(-PkiraQualificationNoCrashlytics=true)
fi

exec ./gradlew "${extra_args[@]}" "$@"
