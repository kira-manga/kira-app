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
mv "$ROOT/xtool.yml" "$work/xtool.debug.yml"
restore_manifest() {
  if [[ -f "$work/xtool.debug.yml" ]]; then
    mv "$work/xtool.debug.yml" "$ROOT/xtool.yml"
  fi
  rm -rf -- "$work" "$ROOT/xtool.release.yml"
}
trap restore_manifest EXIT

# Decode provisioning profile if KIRA_PROFILE_PLIST is not already materialized, then
# build the resolved Release entitlements XML plist (merging profile entitlements with
# source entitlements and expanding $(APS_ENVIRONMENT) -> production).
profile_plist="${KIRA_PROFILE_PLIST:-$work/profile.plist}"
if [[ ! -f "$profile_plist" ]]; then
  openssl smime -verify -noverify -inform DER \
    -in "$KIRA_SECRET_DIR/distribution.mobileprovision" \
    -out "$profile_plist" >/dev/null 2>&1 || \
    openssl cms -verify -noverify -inform DER \
      -in "$KIRA_SECRET_DIR/distribution.mobileprovision" \
      -out "$profile_plist" >/dev/null 2>&1
fi

python3 - "$profile_plist" "$KIRA_SOURCE_ENTITLEMENTS" "$work/release.entitlements" "$work/team.txt" <<'PY'
import plistlib, sys
from pathlib import Path

profile_path, source_ent_path, out_ent_path, team_out = map(Path, sys.argv[1:5])
profile = plistlib.loads(profile_path.read_bytes())
profile_ent = dict(profile["Entitlements"])
source_ent = plistlib.loads(source_ent_path.read_bytes())

team = profile["TeamIdentifier"][0]
app_id = profile_ent["application-identifier"]
assert app_id.endswith(".me.manga.kira"), f"Unexpected distribution AppID: {app_id}"
assert profile_ent.get("get-task-allow") is False, "Distribution profile must set get-task-allow=false"
assert profile_ent.get("beta-reports-active") is True, "Distribution profile must grant beta-reports-active=true"
assert profile_ent.get("aps-environment") == "production", "Distribution profile must grant aps-environment=production"

merged = dict(profile_ent)
for key, value in source_ent.items():
    if isinstance(value, str):
        value = value.replace("$(APS_ENVIRONMENT)", "production")
    merged[key] = value
merged["application-identifier"] = app_id
merged["com.apple.developer.team-identifier"] = team
merged["aps-environment"] = "production"
merged["get-task-allow"] = False
merged["beta-reports-active"] = True

out_ent_path.write_bytes(plistlib.dumps(merged, fmt=plistlib.FMT_XML, sort_keys=True))
team_out.write_text(team, encoding="utf-8")
print(f"Prepared Release entitlements for {app_id} (team {team}, aps-environment=production)")
PY
team_id="$(cat "$work/team.txt")"

# Materialize a Release xtool manifest bound to the committed version and ASC build number.
python3 - "$work/xtool.debug.yml" "$work/xtool-release.yml" \
  "$KIRA_VERSION_NAME" "$KIRA_BUILD_NUMBER" "$work/release.entitlements" <<'PY'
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
overrides["KiraAppStoreID"] = "6792232678"
overrides["KiraCrashDiagnosticsEnabled"] = "NO"
overrides["KiraFirebaseServicesEnabled"] = True
overrides["ITSAppUsesNonExemptEncryption"] = False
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
release_gradle_args = [
    "--max-workers=1",
    "-Dorg.gradle.jvmargs=-Xmx2g",
    "-Pkotlin.native.disableCompilerDaemon=true",
    "-Pkotlin.native.jvmArgs=-Xmx8g",
    "-Pkotlin.native.cacheKind=none",
    "-Pkotlin.native.binary.enableDebugTransparentStepping=false",
]
for fw in data.get("frameworks", []):
    fw["bundleID"] = "me.manga.kira.ComposeApp"
    fw["preLinkGradleArgs"] = list(release_gradle_args)
    fw["linkGradleArgs"] = list(release_gradle_args)

with open(dst, "w") as handle:
    yaml.safe_dump(data, handle, sort_keys=False)
PY

cp "$work/xtool-release.yml" "$ROOT/xtool.yml"
rm -rf "$ROOT/xtool/Kira.app" "$ROOT/xtool/Kira.app.dSYM"
TERM=dumb xtool dev build --configuration release --triple arm64-apple-ios </dev/null

app_bundle="$ROOT/xtool/Kira.app"
binary="$app_bundle/Kira"
[[ -d "$app_bundle" && -x "$binary" ]] || { echo "::error::xtool release build produced no $binary" >&2; exit 1; }

# Bundle the real Store Firebase plist (Release only).
cp "$KIRA_FIREBASE_PLIST" "$app_bundle/GoogleService-Info.plist"
chmod 0644 "$app_bundle/GoogleService-Info.plist"

# Embed the distribution provisioning profile.
cp "$KIRA_SECRET_DIR/distribution.mobileprovision" "$app_bundle/embedded.mobileprovision"
chmod 0644 "$app_bundle/embedded.mobileprovision"

# Ensure Store Info.plist carries exact resolved Release values (no unexpanded Xcode variables)
# before stamping build-environment keys and signing.
python3 - "$app_bundle/Info.plist" "$KIRA_VERSION_NAME" "$KIRA_BUILD_NUMBER" <<'PY'
import plistlib, sys
from pathlib import Path

info_path = Path(sys.argv[1])
version_name, build_number = sys.argv[2], sys.argv[3]
info = plistlib.loads(info_path.read_bytes())
info["CFBundleDevelopmentRegion"] = "en"
info["CFBundleExecutable"] = "Kira"
info["CFBundleName"] = "Kira"
info["CFBundlePackageType"] = "APPL"
info["CFBundleIdentifier"] = "me.manga.kira"
info["CFBundleDisplayName"] = "Kira Manga"
info["CFBundleShortVersionString"] = version_name
info["CFBundleVersion"] = build_number
info["KiraAppStoreID"] = "6792232678"
info["KiraCrashDiagnosticsEnabled"] = "NO"
info["KiraFirebaseServicesEnabled"] = True
info["ITSAppUsesNonExemptEncryption"] = False
info.setdefault("MinimumOSVersion", "15.0")
info.setdefault("UIDeviceFamily", [1, 2])
info["BGTaskSchedulerPermittedIdentifiers"] = [
    "me.manga.kira.download.processing",
    "me.manga.kira.download.continued",
    "me.manga.kira.library.refresh",
]
info_path.write_bytes(plistlib.dumps(info, fmt=plistlib.FMT_BINARY))
PY

# Resolve Xcode version/build metadata for `x86sim dev ship stamp` from the staged Xcode archive
# (or fall back to the SDK's matching Xcode version/build if the archive omits Contents/version.plist).
eval "$(python3 - "${DARWINKIT_XCODE_APP:-}" "${IPHONEOS_SDKROOT:-}" <<'PY'
import json, plistlib, shlex, sys
from pathlib import Path

xcode_app = Path(sys.argv[1]) if sys.argv[1] else None
sdk_root = Path(sys.argv[2]) if sys.argv[2] else None
xv, xb = None, None

if xcode_app:
    for rel in ("Contents/version.plist", "Contents/Info.plist", "Xcode.app/Contents/version.plist"):
        cand = xcode_app / rel
        if cand.is_file():
            try:
                pl = plistlib.loads(cand.read_bytes())
                v = pl.get("CFBundleShortVersionString")
                b = pl.get("ProductBuildVersion") or pl.get("DTXcodeBuild")
                if v and b:
                    xv, xb = str(v), str(b)
                    break
            except Exception:
                pass

if not (xv and xb):
    sdk_ver = ""
    if sdk_root and (sdk_root / "SDKSettings.json").is_file():
        try:
            sdk_ver = str(json.loads((sdk_root / "SDKSettings.json").read_text()).get("Version", ""))
        except Exception:
            pass
    if sdk_ver.startswith("27."):
        xv, xb = "27.0", "27A266a"
    else:
        xv, xb = "26.6", "17F113"

print(f"export XCODE_VERSION={shlex.quote(xv)}")
print(f"export XCODE_BUILD={shlex.quote(xb)}")
PY
)"
echo "Stamping App Store metadata with XCODE_VERSION=$XCODE_VERSION XCODE_BUILD=$XCODE_BUILD"

# Stamp App Store metadata keys and SDK version via darwinkit (must run BEFORE rcodesign sign).
x86sim dev ship stamp "$app_bundle" "$KIRA_BUILD_NUMBER"

# Sign with the distribution .p12 certificate and resolved production entitlements via rcodesign.
rcodesign sign \
  --p12-file "$KIRA_SECRET_DIR/distribution.p12" \
  --p12-password-file "$KIRA_SECRET_DIR/distribution-password" \
  --team-name "$team_id" \
  --entitlements-xml-file "Kira:$work/release.entitlements" \
  "$app_bundle"

rcodesign verify "$binary" >/dev/null

# Assemble .xcarchive (with dSYMs) for archival & validation parity.
rm -rf "$KIRA_ARCHIVE_PATH" "$KIRA_EXPORT_PATH"
mkdir -p "$KIRA_EXPORT_PATH"
dsym_args=()
if [[ -d "$ROOT/xtool/Kira.app.dSYM" ]]; then
  dsym_args=(--dsym "$ROOT/xtool/Kira.app.dSYM")
fi
x86sim dev ship xcarchive "$app_bundle" --output "$KIRA_ARCHIVE_PATH" "${dsym_args[@]}" || {
  mkdir -p "$KIRA_ARCHIVE_PATH/Products/Applications" "$KIRA_ARCHIVE_PATH/dSYMs"
  cp -a "$app_bundle" "$KIRA_ARCHIVE_PATH/Products/Applications/Kira.app"
  if [[ -d "$ROOT/xtool/Kira.app.dSYM" ]]; then
    cp -a "$ROOT/xtool/Kira.app.dSYM" "$KIRA_ARCHIVE_PATH/dSYMs/Kira.app.dSYM"
  fi
}

if [[ ! -f "$KIRA_ARCHIVE_PATH/Info.plist" ]]; then
  python3 - "$KIRA_ARCHIVE_PATH/Info.plist" "$KIRA_VERSION_NAME" "$KIRA_BUILD_NUMBER" <<'PY'
import plistlib, sys
from pathlib import Path

out_path = Path(sys.argv[1])
version_name, build_number = sys.argv[2], sys.argv[3]
archive_info = {
    "ArchiveVersion": 2,
    "Name": "Kira",
    "SchemeName": "iosApp",
    "ApplicationProperties": {
        "ApplicationPath": "Applications/Kira.app",
        "CFBundleIdentifier": "me.manga.kira",
        "CFBundleShortVersionString": version_name,
        "CFBundleVersion": build_number,
    },
}
out_path.write_bytes(plistlib.dumps(archive_info, fmt=plistlib.FMT_XML, sort_keys=True))
PY
fi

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
