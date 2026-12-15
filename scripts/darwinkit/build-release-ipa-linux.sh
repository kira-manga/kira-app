#!/usr/bin/env bash
# Build, sign, validate, and archive a Release arm64 iPhoneOS Kira.app + .ipa on ubuntu-24.04
# using darwinkit (xtool + rcodesign + x86sim dev ship).
set -euo pipefail
umask 077

: "${KIRA_VERSION_NAME:?KIRA_VERSION_NAME is required}"
: "${KIRA_BUILD_NUMBER:?KIRA_BUILD_NUMBER is required}"
: "${KIRA_SECRET_DIR:?KIRA_SECRET_DIR is required}"
: "${KIRA_ARCHIVE_PATH:?KIRA_ARCHIVE_PATH is required}"
: "${KIRA_EXPORT_PATH:?KIRA_EXPORT_PATH is required}"
: "${KIRA_IPA_PATH_FILE:?KIRA_IPA_PATH_FILE is required}"
: "${KIRA_FIREBASE_PLIST:?KIRA_FIREBASE_PLIST is required}"
: "${KIRA_SOURCE_ENTITLEMENTS:?KIRA_SOURCE_ENTITLEMENTS is required}"

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"

work="$(mktemp -d "${RUNNER_TEMP:?}/kira-ios-release.XXXXXX")"
trap 'rm -rf -- "$work"' EXIT

# Materialize a Release xtool manifest bound to the committed version and ASC build number.
python3 - "$ROOT/xtool.yml" "$work/xtool-release.yml" \
  "$KIRA_VERSION_NAME" "$KIRA_BUILD_NUMBER" "$KIRA_SOURCE_ENTITLEMENTS" <<'PY'
import sys, yaml

src, dst, version_name, build_number, entitlements = sys.argv[1:6]
data = yaml.safe_load(open(src))
data["bundleID"] = "me.manga.kira"
host = data["host"]
host["marketingVersion"] = version_name
host["buildVersion"] = build_number
host["infoPath"] = "iosApp/iosApp/Info.plist"
host["entitlementsPath"] = entitlements
host["emitDSYM"] = True
overrides = host.setdefault("infoOverrides", {})
overrides["CFBundleIdentifier"] = "me.manga.kira"
overrides["CFBundleShortVersionString"] = version_name
overrides["CFBundleVersion"] = build_number
overrides["KiraCrashDiagnosticsEnabled"] = "NO"
overrides["KiraFirebaseServicesEnabled"] = True
overrides["CFBundleDisplayName"] = "Kira Manga"
overrides["CFBundleURLTypes"] = [{
    "CFBundleURLName": "me.manga.kira.source-activation",
    "CFBundleURLSchemes": ["kiramanga"],
}]
overrides["BGTaskSchedulerPermittedIdentifiers"] = [
    "me.manga.kira.download.processing",
    "me.manga.kira.download.continued",
    "me.manga.kira.library.refresh",
]
for fw in data.get("frameworks", []):
    fw["bundleID"] = "me.manga.kira.ComposeApp"

with open(dst, "w") as handle:
    yaml.safe_dump(data, handle, sort_keys=False)
PY

cp "$work/xtool-release.yml" "$ROOT/xtool.release.yml"
trap 'rm -rf -- "$work" "$ROOT/xtool.release.yml"' EXIT

# Build Release arm64 iPhoneOS bundle via xtool (using our prepared Kotlin/Native ios_arm64 overlay).
mv "$ROOT/xtool.yml" "$work/xtool.debug.yml"
restore_manifest() {
  if [[ -f "$work/xtool.debug.yml" ]]; then
    mv "$work/xtool.debug.yml" "$ROOT/xtool.yml"
  fi
  rm -rf -- "$work" "$ROOT/xtool.release.yml"
}
trap restore_manifest EXIT

cp "$work/xtool-release.yml" "$ROOT/xtool.yml"
TERM=dumb xtool dev build --configuration release --triple arm64-apple-ios </dev/null

app_bundle="$ROOT/xtool/Kira.app"
[[ -d "$app_bundle" ]] || { echo "::error::xtool release build produced no $app_bundle" >&2; exit 1; }

# Bundle the real Store Firebase plist (Release only).
cp "$KIRA_FIREBASE_PLIST" "$app_bundle/GoogleService-Info.plist"
chmod 0644 "$app_bundle/GoogleService-Info.plist"

# Embed the distribution provisioning profile.
cp "$KIRA_SECRET_DIR/distribution.mobileprovision" "$app_bundle/embedded.mobileprovision"
chmod 0644 "$app_bundle/embedded.mobileprovision"

# Stamp App Store metadata keys and SDK version via darwinkit.
x86sim dev ship stamp "$app_bundle" "$KIRA_BUILD_NUMBER"

# Sign with the distribution .p12 certificate and production entitlements via rcodesign.
rcodesign sign \
  --p12-file "$KIRA_SECRET_DIR/distribution.p12" \
  --p12-password-file "$KIRA_SECRET_DIR/distribution-password" \
  --entitlements-xml-path "$KIRA_SOURCE_ENTITLEMENTS" \
  "$app_bundle"

# Assemble .xcarchive (with dSYMs) for archival & validation parity.
rm -rf "$KIRA_ARCHIVE_PATH" "$KIRA_EXPORT_PATH"
mkdir -p "$KIRA_EXPORT_PATH"
dsym_dir="$ROOT/xtool"
x86sim dev ship xcarchive "$app_bundle" --out "$KIRA_ARCHIVE_PATH" \
  ${dsym_dir:+--dsyms "$dsym_dir"} || {
  mkdir -p "$KIRA_ARCHIVE_PATH/Products/Applications" "$KIRA_ARCHIVE_PATH/dSYMs"
  cp -a "$app_bundle" "$KIRA_ARCHIVE_PATH/Products/Applications/Kira.app"
  if [[ -d "$ROOT/xtool/Kira.app.dSYM" ]]; then
    cp -a "$ROOT/xtool/Kira.app.dSYM" "$KIRA_ARCHIVE_PATH/dSYMs/Kira.app.dSYM"
  fi
}

# Package signed IPA and run darwinkit's offline App Store Connect validator.
ipa_stage="$work/ipa-stage"
mkdir -p "$ipa_stage/Payload"
cp -a "$app_bundle" "$ipa_stage/Payload/Kira.app"
ipa_path="$KIRA_EXPORT_PATH/Kira.ipa"
(cd "$ipa_stage" && zip -qry "$ipa_path" Payload)

x86sim dev ship validate "$ipa_path"

printf '%s\n' "$ipa_path" > "$KIRA_IPA_PATH_FILE"
printf 'KIRA_IPA_PATH=%s\n' "$ipa_path" >> "$GITHUB_ENV"
echo "Signed and validated Linux-built Release IPA at $ipa_path"
