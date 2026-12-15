#!/usr/bin/env bash
# Prepare darwinkit's Kotlin/Native Linux->Apple overlay for one Konan target
# (ios_simulator_arm64 or ios_arm64) using Kotlin 2.4.21 on ubuntu-24.04.
set -euo pipefail
umask 077

TARGET="${1:?Usage: $0 <ios_simulator_arm64|ios_arm64> [work_dir]}"
WORK_DIR="${2:-${RUNNER_TEMP:?}/darwinkit-kmp-${TARGET}}"
DARWINKIT_DIR="${DARWINKIT_DIR:-$PWD/.darwinkit}"
KOTLIN_VERSION="${KOTLIN_VERSION:-2.4.21}"
IOS_MIN="${IOS_MIN:-15.0}"
LLVM_HOME="${LLVM_HOME:-/usr/lib/llvm-18}"

case "$TARGET" in
  ios_simulator_arm64)
    TARGET_SDK="${IPHONESIMULATOR_SDKROOT:?IPHONESIMULATOR_SDKROOT is required}"
    ;;
  ios_arm64)
    TARGET_SDK="${IPHONEOS_SDKROOT:?IPHONEOS_SDKROOT is required}"
    # Release LLVM LTO for iosArm64 (Compose Multiplatform + Skiko + Ktor) can spike native
    # off-heap memory on top of the 6 GiB JVM heap on 16 GiB Linux runners. Provision a
    # temporary swapfile when available swap is below 10 GiB so the Linux OOM killer never
    # terminates the Gradle daemon mid-link. cleanup-apple-inputs.sh removes it in always().
    if command -v free >/dev/null 2>&1 && sudo -n true 2>/dev/null; then
      swap_mb="$(free -m | awk '/^Swap:/ {print $2}')"
      if [[ "${swap_mb:-0}" -lt 10240 ]]; then
        swap_dir="/mnt"
        if [[ ! -d "$swap_dir" ]] || [[ "$(df -BG --output=avail "$swap_dir" | tail -n1 | tr -dc '0-9')" -lt 14 ]]; then
          swap_dir="${RUNNER_TEMP}"
        fi
        avail_gb="$(df -BG --output=avail "$swap_dir" | tail -n1 | tr -dc '0-9')"
        if [[ "${avail_gb:-0}" -ge 14 ]]; then
          swap_file="${swap_dir}/kira-release-swap"
          if [[ ! -f "$swap_file" ]]; then
            sudo fallocate -l 12G "$swap_file"
            sudo chmod 600 "$swap_file"
            sudo mkswap "$swap_file" >/dev/null
            sudo swapon "$swap_file"
            sudo sysctl -w vm.swappiness=10 >/dev/null 2>&1 || true
            echo "KIRA_LINUX_SWAPFILE=$swap_file" >> "$GITHUB_ENV"
            echo "Enabled 12 GiB temporary swapfile at $swap_file for ios_arm64 Release linking"
          fi
        fi
      fi
    fi
    ;;
  *)
    echo "::error::Unsupported Konan target '$TARGET' (expected ios_simulator_arm64 or ios_arm64)" >&2
    exit 2
    ;;
esac

KMP_ROOT="$DARWINKIT_DIR/integrations/kotlin-linux-apple"
[[ -d "$KMP_ROOT/scripts" ]] || {
  echo "::error::Missing darwinkit Kotlin/Native scripts at $KMP_ROOT/scripts" >&2
  exit 1
}

# Locate Apple's clang/swift resource directories inside Xcode.app or xtool's darwin.artifactbundle.
APPLE_USR=""
for cand in \
  "${DARWINKIT_XCODE_APP:-}/Contents/Developer/Toolchains/XcodeDefault.xctoolchain/usr" \
  "${XDG_CONFIG_HOME:-$HOME/.config}/swiftpm/swift-sdks/darwin.artifactbundle/Developer/Toolchains/XcodeDefault.xctoolchain/usr" \
  "$HOME/.swiftpm/swift-sdks/darwin.artifactbundle/Developer/Toolchains/XcodeDefault.xctoolchain/usr"; do
  if [[ -n "$cand" && -d "$cand/lib/clang" && -d "$cand/lib/swift" ]]; then
    APPLE_USR="$cand"
    break
  fi
done
[[ -n "$APPLE_USR" ]] || {
  echo "::error::Could not locate Apple XcodeDefault.xctoolchain/usr/lib/{clang,swift}" >&2
  exit 1
}

# Build the patched native-utils overlay jar once per job.
PATCH_DIR="${RUNNER_TEMP}/darwinkit-kmp-patch-${KOTLIN_VERSION}"
if [[ ! -f "$PATCH_DIR/patched-utils.jar" ]]; then
  mkdir -p "$PATCH_DIR"
  KOTLIN_VERSION="$KOTLIN_VERSION" XTOOL_WORK="$PATCH_DIR" \
    bash "$KMP_ROOT/scripts/build-fast.sh"
fi

rm -rf "$WORK_DIR"
mkdir -p "$WORK_DIR"
cp "$PATCH_DIR/patched-utils.jar" "$WORK_DIR/patched-utils.jar"

APPLE_TOOLCHAIN="$WORK_DIR/apple-toolchain"
bash "$KMP_ROOT/scripts/toolchain.sh" "$APPLE_TOOLCHAIN" "$LLVM_HOME" "$APPLE_USR"

export KOTLIN_VERSION
export XTOOL_KONAN_TARGET="$TARGET"
export XTOOL_WORK="$WORK_DIR"
export LLVM_HOME
export SDKROOT="$TARGET_SDK"
export XTOOL_APPLE_SDKROOT="$TARGET_SDK"
export APPLE_TOOLCHAIN
export IOS_MIN

bash "$KMP_ROOT/scripts/prepare.sh"

{
  echo "KOTLIN_VERSION=$KOTLIN_VERSION"
  echo "XTOOL_KONAN_TARGET=$TARGET"
  echo "XTOOL_WORK=$WORK_DIR"
  echo "XTOOL_APPLE_SDKROOT=$TARGET_SDK"
  echo "SDKROOT=$TARGET_SDK"
  echo "APPLE_TOOLCHAIN=$APPLE_TOOLCHAIN"
  echo "DARWINKIT_KMP_INIT_SCRIPT=$KMP_ROOT/scripts/repos.init.gradle"
} >> "$GITHUB_ENV"
echo "$APPLE_TOOLCHAIN/bin" >> "$GITHUB_PATH"

echo "Prepared Kotlin/Native $KOTLIN_VERSION Linux->Apple overlay for $TARGET in $WORK_DIR"
