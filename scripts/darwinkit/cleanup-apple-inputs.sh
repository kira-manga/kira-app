#!/usr/bin/env bash
# Scrub temporary Apple SDKs, simulator support packages, x86sim state, and signing material.
# Always run in `if: always()`.
set -euo pipefail

if command -v x86sim >/dev/null 2>&1 && [[ -n "${SIM_NAME:-}" ]]; then
  x86sim stop "$SIM_NAME" >/dev/null 2>&1 || true
fi

for path in \
  "${RUNNER_TEMP:-}/darwinkit-stage" \
  "${RUNNER_TEMP:-}/darwinkit-xcode-extract" \
  "${RUNNER_TEMP:-}/ios-on-linux-sdks" \
  "${RUNNER_TEMP:-}/darwinkit-kmp-ios_simulator_arm64" \
  "${RUNNER_TEMP:-}/darwinkit-kmp-ios_arm64" \
  "${RUNNER_TEMP:-}/darwinkit-kmp-patch-2.4.21" \
  "${RUNNER_TEMP:-}/kira-firebase-xcframeworks" \
  "${RUNNER_TEMP:-}/kira-crashlytics-tools" \
  "${X86SIM_APPLESIM:-/mnt/x86sim/data/applesim}" \
  "${XDG_CONFIG_HOME:-$HOME/.config}/swiftpm/swift-sdks/darwin.artifactbundle" \
  "$HOME/.swiftpm/swift-sdks/darwin.artifactbundle"; do
  if [[ -n "$path" && "$path" != "/" && -e "$path" ]]; then
    rm -rf -- "$path" || true
  fi
done

if [[ -n "${KIRA_LINUX_SWAPFILE:-}" && -f "${KIRA_LINUX_SWAPFILE}" ]]; then
  sudo swapoff "${KIRA_LINUX_SWAPFILE}" >/dev/null 2>&1 || true
  sudo rm -f -- "${KIRA_LINUX_SWAPFILE}" >/dev/null 2>&1 || true
fi

if [[ "${DARWINKIT_RESTORE_USERNS:-0}" == "1" ]]; then
  sudo sysctl -w kernel.apparmor_restrict_unprivileged_userns=1 >/dev/null 2>&1 || true
fi
