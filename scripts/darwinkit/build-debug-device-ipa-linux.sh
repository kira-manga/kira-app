#!/usr/bin/env bash
# Build, verify, sign, and package a Firebase-free Debug arm64 iPhoneOS Kira.app + .ipa
# on ubuntu-24.04 using darwinkit (xtool + rcodesign + LLVM 18).
set -euo pipefail
umask 077

: "${KIRA_VERSION_NAME:?KIRA_VERSION_NAME is required}"
: "${KIRA_BUILD_NUMBER:?KIRA_BUILD_NUMBER is required}"
: "${KIRA_SECRET_DIR:?KIRA_SECRET_DIR is required}"
: "${KIRA_EXPORT_PATH:?KIRA_EXPORT_PATH is required}"

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"

work="$(mktemp -d "${RUNNER_TEMP:?}/kira-ios-debug.XXXXXX")"
mv "$ROOT/xtool.yml" "$work/xtool.orig.yml"
restore_manifest() {
  if [[ -f "$work/xtool.orig.yml" ]]; then
    mv "$work/xtool.orig.yml" "$ROOT/xtool.yml"
  fi
  rm -rf -- "$work"
}
trap restore_manifest EXIT

# Decode and verify Apple Development provisioning profile (me.manga.kira.debug).
openssl smime -verify -noverify -inform DER \
  -in "$KIRA_SECRET_DIR/dev.mobileprovision" \
  -out "$work/profile.plist" >/dev/null 2>&1 || \
  openssl cms -verify -noverify -inform DER \
    -in "$KIRA_SECRET_DIR/dev.mobileprovision" \
    -out "$work/profile.plist" >/dev/null 2>&1

python3 - "$work/profile.plist" "$work/entitlements.plist" "$work/team.txt" <<'PY'
import plistlib, sys
from pathlib import Path

profile_path, ent_out, team_out = map(Path, sys.argv[1:4])
pl = plistlib.loads(profile_path.read_bytes())
ent = pl["Entitlements"]
team = pl["TeamIdentifier"][0]
bundle_id = "me.manga.kira.debug"
expected_app_id = f"{team}.{bundle_id}"
assert ent.get("application-identifier") == expected_app_id, f"Profile AppID mismatch: {ent.get('application-identifier')}"
assert ent.get("get-task-allow") is True, "Provisioning profile must grant get-task-allow=true"
assert pl.get("ProvisionedDevices"), "Provisioning profile has no ProvisionedDevices"

dev_ent = {
    "application-identifier": expected_app_id,
    "com.apple.developer.team-identifier": team,
    "get-task-allow": True,
    "keychain-access-groups": [expected_app_id],
}
ent_out.write_bytes(plistlib.dumps(dev_ent, fmt=plistlib.FMT_XML, sort_keys=True))
team_out.write_text(team, encoding="utf-8")
print(f"Verified Development profile for {expected_app_id} (team {team}, get-task-allow=true)")
PY
team_id="$(cat "$work/team.txt")"

# Materialize a Firebase-free Debug device xtool manifest for me.manga.kira.debug ("Kira Debug").
python3 - "$work/xtool.orig.yml" "$ROOT/xtool.yml" \
  "$KIRA_VERSION_NAME" "$KIRA_BUILD_NUMBER" <<'PY'
import sys, yaml

src, dst, version_name, build_number = sys.argv[1:5]
data = yaml.safe_load(open(src))
data["bundleID"] = "me.manga.kira.debug"
host = data["host"]
host["marketingVersion"] = version_name
host["buildVersion"] = build_number
host["infoPath"] = "iosApp/iosApp/Info-Debug.plist"
host["entitlementsPath"] = "iosApp/iosApp/iosApp-nopush.entitlements"
host["emitDSYM"] = True
overrides = host.setdefault("infoOverrides", {})
overrides["CFBundleIdentifier"] = "me.manga.kira.debug"
overrides["CFBundleDisplayName"] = "Kira Debug"
overrides["CFBundleShortVersionString"] = version_name
overrides["CFBundleVersion"] = build_number
overrides["KiraCrashDiagnosticsEnabled"] = "NO"
overrides["KiraFirebaseServicesEnabled"] = False
overrides.pop("CFBundleURLTypes", None)
for fw in data.get("frameworks", []):
    fw["bundleID"] = "me.manga.kira.debug.ComposeApp"

with open(dst, "w") as handle:
    yaml.safe_dump(data, handle, sort_keys=False)
PY

rm -rf "$ROOT/xtool/Kira.app" "$ROOT/xtool/Kira.app.dSYM"
TERM=dumb xtool dev build --configuration debug --triple arm64-apple-ios </dev/null

app_bundle="$ROOT/xtool/Kira.app"
binary="$app_bundle/Kira"
[[ -d "$app_bundle" && -x "$binary" ]] || { echo "::error::xtool debug device build produced no $binary" >&2; exit 1; }

# Verify Firebase-free binary and zero unresolved non-weak dyld symbols via llvm-objdump-18 / llvm-nm-18.
OBJDUMP="$(command -v llvm-objdump-18 || command -v llvm-objdump || true)"
NM="$(command -v llvm-nm-18 || command -v llvm-nm || true)"
[[ -n "$OBJDUMP" && -n "$NM" ]] || { echo "::error::llvm-objdump-18 and llvm-nm-18 are required" >&2; exit 1; }

echo "Inspecting Mach-O dylibs with $OBJDUMP..."
dylibs="$("$OBJDUMP" --macho --dylibs-used "$binary")"
echo "$dylibs"
if echo "$dylibs" | grep -qiE "Firebase|GoogleAppMeasurement|Crashlytics"; then
  echo "::error::Debug binary unexpectedly links Firebase/Crashlytics dylibs" >&2
  exit 1
fi

echo "Checking for unresolved non-weak dyld symbols with $NM..."
unresolved="$("$NM" -u -m "$binary" | awk '
  /\(undefined\)/ && !/weak/ && !/\(from / { print }
')"
if [[ -n "$unresolved" ]]; then
  echo "::error::Unresolved non-weak dyld symbols detected in $binary:" >&2
  echo "$unresolved" >&2
  exit 1
fi
echo "Verified zero unresolved non-weak dyld symbols."

# Ensure Info.plist carries exact Debug display name and bundle identifier and no Firebase plist.
rm -f "$app_bundle/GoogleService-Info.plist"
python3 - "$app_bundle/Info.plist" <<'PY'
import plistlib, sys
from pathlib import Path
p = Path(sys.argv[1])
info = plistlib.loads(p.read_bytes())
info["CFBundleIdentifier"] = "me.manga.kira.debug"
info["CFBundleDisplayName"] = "Kira Debug"
info["KiraFirebaseServicesEnabled"] = False
info.pop("CFBundleURLTypes", None)
assert "CFBundleURLTypes" not in info, "Debug IPA must not register CFBundleURLTypes"
p.write_bytes(plistlib.dumps(info, fmt=plistlib.FMT_BINARY))
PY

# Embed the Apple Development provisioning profile and sign with rcodesign.
install -m 644 "$KIRA_SECRET_DIR/dev.mobileprovision" "$app_bundle/embedded.mobileprovision"

rcodesign sign \
  --p12-file "$KIRA_SECRET_DIR/dev.p12" \
  --p12-password-file "$KIRA_SECRET_DIR/dev-password" \
  --timestamp-url none \
  --team-name "$team_id" \
  --entitlements-xml-file "Kira:$work/entitlements.plist" \
  "$app_bundle"

rcodesign verify "$binary" >/dev/null

mkdir -p "$KIRA_EXPORT_PATH"
ipa_stage="$work/ipa-stage"
mkdir -p "$ipa_stage/Payload"
cp -a "$app_bundle" "$ipa_stage/Payload/Kira.app"
ipa_path="$KIRA_EXPORT_PATH/Kira-Debug.ipa"
rm -f "$ipa_path"
(cd "$ipa_stage" && zip -qr -X "$ipa_path" Payload)

printf 'KIRA_DEBUG_IPA_PATH=%s\n' "$ipa_path" >> "$GITHUB_ENV"
echo "Signed and verified Linux-built Debug IPA at $ipa_path (me.manga.kira.debug, team $team_id)"
