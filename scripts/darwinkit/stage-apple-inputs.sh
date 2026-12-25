#!/usr/bin/env bash
# Stage private Apple SDK and/or XcodeSystemResources.pkg inputs on ubuntu-24.04.
# Supports either:
#   1) Pre-signed URL secrets: XCODE_SDK_TAR_ZST_URL / XCODE_SYSTEM_RESOURCES_PKG_URL
#   2) Encrypted private GHCR OCI bundle: PACKAGE_REGISTRY_REF + PACKAGE_AGE_IDENTITY + GH_TOKEN
# All staged Apple files live under $RUNNER_TEMP (or /mnt/x86sim) and are scrubbed by cleanup-apple-inputs.sh.
set -euo pipefail
umask 077

MODE="sdk"
while [[ $# -gt 0 ]]; do
  case "$1" in
    --mode) MODE="${2:?}"; shift 2 ;;
    *) echo "Usage: $0 --mode <sdk|applesim|both>" >&2; exit 2 ;;
  esac
done

case "$MODE" in
  sdk|applesim|both) ;;
  *) echo "Unsupported --mode: $MODE (expected sdk, applesim, or both)" >&2; exit 2 ;;
esac

need_sdk=false
need_applesim=false
[[ "$MODE" == "sdk" || "$MODE" == "both" ]] && need_sdk=true
[[ "$MODE" == "applesim" || "$MODE" == "both" ]] && need_applesim=true

if $need_sdk; then
  # actool rasterizes Kira's LaunchLogo SVG via rsvg-convert (librsvg2-bin).
  if ! command -v rsvg-convert >/dev/null 2>&1; then
    sudo apt-get -o Acquire::Retries=3 update -qq
    sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends librsvg2-bin zstd unzip
  fi
fi

stage_root="${RUNNER_TEMP:?}/darwinkit-stage"
mkdir -p "$stage_root"

install_pinned_age() {
  local dir=$1
  local version="1.4.0"
  local checksum="63d2f666efd5456eff86c956449ecb322f2b6eb6c5a5af4714ebb318650867cd"
  local archive="age-v${version}-linux-amd64.tar.gz"
  mkdir -p "$dir"
  (
    cd "$dir"
    trap 'rm -f "$archive"' EXIT
    curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
      --retry 3 --max-time 60 -o "$archive" \
      "https://github.com/FiloSottile/age/releases/download/v${version}/${archive}"
    printf '%s  %s\n' "$checksum" "$archive" | sha256sum --check -
    tar -xzf "$archive" age/age
  )
}

install_pinned_oras() {
  if command -v oras >/dev/null 2>&1; then
    return 0
  fi
  local dir=$1
  local version="1.4.0"
  local archive="oras_${version}_linux_amd64.tar.gz"
  mkdir -p "$dir"
  (
    cd "$dir"
    trap 'rm -f "$archive" oras_checksums.txt' EXIT
    curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
      --retry 3 --max-time 60 -o "$archive" \
      "https://github.com/oras-project/oras/releases/download/v${version}/${archive}"
    curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
      --retry 3 --max-time 60 -o oras_checksums.txt \
      "https://github.com/oras-project/oras/releases/download/v${version}/oras_${version}_checksums.txt"
    grep -E "[[:space:]]${archive}\$" oras_checksums.txt | sha256sum --check -
    tar -xzf "$archive" oras
  )
  export PATH="$dir:$PATH"
}

pull_encrypted_oci_bundle() {
  local dest=$1
  local ghcr_token="${GH_TOKEN:-${DARWINKIT_GHCR_TOKEN:-}}"
  [[ -n "${PACKAGE_REGISTRY_REF:-}" ]] || { echo "::error::PACKAGE_REGISTRY_REF is not set" >&2; exit 1; }
  [[ -n "${PACKAGE_AGE_IDENTITY:-}" ]] || { echo "::error::PACKAGE_AGE_IDENTITY is not set" >&2; exit 1; }
  [[ -n "$ghcr_token" ]] || { echo "::error::GH_TOKEN (IOS_LINUX_GHCR_TOKEN / DARWINKIT_GHCR_TOKEN) is not set" >&2; exit 1; }

  local work
  work=$(mktemp -d "$stage_root/oci.XXXXXX")
  trap 'rm -rf -- "$work"' RETURN

  install_pinned_age "$work/age-tools"
  install_pinned_oras "$work/oras-tools"

  printf '%s\n' "$PACKAGE_AGE_IDENTITY" > "$work/identity.txt"
  chmod 600 "$work/identity.txt"
  unset PACKAGE_AGE_IDENTITY

  printf '%s' "$ghcr_token" | oras login --registry-config "$work/registry.json" \
    --username "${GITHUB_ACTOR:-x-access-token}" --password-stdin ghcr.io >/dev/null
  unset GH_TOKEN DARWINKIT_GHCR_TOKEN ghcr_token

  oras pull --registry-config "$work/registry.json" --output "$work" "$PACKAGE_REGISTRY_REF" >/dev/null
  "$work/age-tools/age/age" --decrypt --identity "$work/identity.txt" \
    --output "$dest/artifact.zip" "$work/inputs.zip.age"
}

extract_sdk_archive() {
  local archive=$1
  local out_dir="${RUNNER_TEMP}/darwinkit-xcode-extract"
  rm -rf "$out_dir"
  mkdir -p "$out_dir"
  if zstd -t "$archive" >/dev/null 2>&1; then
    tar --zstd -xf "$archive" -C "$out_dir"
  else
    tar -xf "$archive" -C "$out_dir"
  fi
  local xcode_app=""
  if [[ -d "$out_dir/Contents/Developer" ]]; then
    xcode_app="$out_dir"
  else
    local found_dev
    found_dev=$(find "$out_dir" -maxdepth 4 -type d -path '*/Contents/Developer' | head -n 1 || true)
    if [[ -n "$found_dev" ]]; then
      xcode_app="$(dirname "$(dirname "$found_dev")")"
    fi
  fi
  [[ -n "$xcode_app" && -d "$xcode_app/Contents/Developer" ]] || {
    echo "::error::Extracted SDK archive did not contain Contents/Developer" >&2
    exit 1
  }
  echo "DARWINKIT_XCODE_APP=$xcode_app" >> "$GITHUB_ENV"
  echo "Staged Apple Xcode SDK at $xcode_app"
}

stage_applesim_pkg() {
  local pkg=$1
  local target_dir="${X86SIM_APPLESIM:-/mnt/x86sim/data/applesim}"
  mkdir -p "$target_dir"
  command -v x86sim >/dev/null 2>&1 || { echo "::error::x86sim must be on PATH before staging applesim" >&2; exit 1; }
  x86sim ctl xip applesim "$pkg" --out "$target_dir"
  echo "Staged Apple simulator support into $target_dir"
}

use_url_sdk=false
use_url_applesim=false
if $need_sdk && [[ -n "${XCODE_SDK_TAR_ZST_URL:-}" ]]; then
  use_url_sdk=true
fi
if $need_applesim && [[ -n "${XCODE_SYSTEM_RESOURCES_PKG_URL:-}" ]]; then
  use_url_applesim=true
fi

if $use_url_sdk; then
  dl="$stage_root/xcode-sdk.tar.zst"
  curl --fail --silent --show-error --location --proto '=https' --retry 3 -o "$dl" "$XCODE_SDK_TAR_ZST_URL"
  extract_sdk_archive "$dl"
  rm -f "$dl"
fi

if $use_url_applesim; then
  dl="$stage_root/XcodeSystemResources.pkg"
  curl --fail --silent --show-error --location --proto '=https' --retry 3 -o "$dl" "$XCODE_SYSTEM_RESOURCES_PKG_URL"
  stage_applesim_pkg "$dl"
  rm -f "$dl"
fi

if { $need_sdk && ! $use_url_sdk; } || { $need_applesim && ! $use_url_applesim; }; then
  oci_dir="$stage_root/oci-unpacked"
  rm -rf "$oci_dir"
  mkdir -p "$oci_dir"
  pull_encrypted_oci_bundle "$oci_dir"

  if $need_sdk && ! $use_url_sdk; then
    (
      cd "$oci_dir"
      sdk_entry=$(unzip -Z1 artifact.zip | grep -E '\.(tar\.zst|tar\.gz|tar\.xz)$' | head -n 1 || true)
      [[ -n "$sdk_entry" ]] || { echo "::error::Encrypted Xcode bundle has no SDK tarball" >&2; exit 1; }
      unzip -q artifact.zip "$sdk_entry"
      sha_entry=$(unzip -Z1 artifact.zip | grep -E "(sdk|archive).*\.sha256$" | head -n 1 || true)
      if [[ -n "$sha_entry" ]]; then
        unzip -q artifact.zip "$sha_entry"
        if grep -Fq "$sdk_entry" "$sha_entry"; then
          sha256sum --check "$sha_entry"
        fi
      fi
      extract_sdk_archive "$PWD/$sdk_entry"
      rm -f "$sdk_entry"
    )
  fi

  if $need_applesim && ! $use_url_applesim; then
    (
      cd "$oci_dir"
      unzip -q artifact.zip XcodeSystemResources.pkg package.sha256
      sha256sum --check package.sha256
      stage_applesim_pkg "$PWD/XcodeSystemResources.pkg"
      rm -f XcodeSystemResources.pkg package.sha256
    )
  fi

  rm -rf "$oci_dir"
fi
