#!/usr/bin/env bash
# Build, link (with prebuilt Firebase 12.15.0 XCFrameworks, zero IDFA), generate Kira.app.dSYM,
# and optionally sign, archive, and package a Release arm64 iPhoneOS Kira.ipa on ubuntu-24.04
# using darwinkit (xtool + rcodesign + x86sim dev ship).
#
# Modes:
#   default (shipping Release IPA): requires signing secrets + KIRA_FIREBASE_PLIST + archive/export paths.
#   --unsigned-verify (CI Release verification): builds real Release Kira.app + Kira.app.dSYM with
#     Firebase 12.15.0 linked and verifies IDFA absence, Firebase symbol linkage, UUID parity, and
#     Swift + Kotlin DWARF compile units without signing or TestFlight upload.
set -euo pipefail
umask 077

UNSIGNED_VERIFY=0
if [[ "${1:-}" == "--unsigned-verify" ]]; then
  UNSIGNED_VERIFY=1
  shift
fi

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"

KIRA_VERSION_NAME="${KIRA_VERSION_NAME:-$(/usr/bin/ruby "$ROOT/release/version.rb")}"
KIRA_BUILD_NUMBER="${KIRA_BUILD_NUMBER:-1}"
KIRA_SOURCE_ENTITLEMENTS="${KIRA_SOURCE_ENTITLEMENTS:-$ROOT/iosApp/iosApp/iosApp.entitlements}"

if [[ "$UNSIGNED_VERIFY" -eq 0 ]]; then
  : "${KIRA_SECRET_DIR:?KIRA_SECRET_DIR is required}"
  : "${KIRA_ARCHIVE_PATH:?KIRA_ARCHIVE_PATH is required}"
  : "${KIRA_EXPORT_PATH:?KIRA_EXPORT_PATH is required}"
  : "${KIRA_IPA_PATH_FILE:?KIRA_IPA_PATH_FILE is required}"
  : "${KIRA_FIREBASE_PLIST:?KIRA_FIREBASE_PLIST is required}"
fi

FIREBASE_DIR="${KIRA_FIREBASE_XCFRAMEWORKS_DIR:-${RUNNER_TEMP:?RUNNER_TEMP is required}/kira-firebase-xcframeworks}"
if [[ ! -f "$FIREBASE_DIR/manifest.json" ]]; then
  bash "$ROOT/scripts/darwinkit/stage-firebase-xcframeworks.sh" ios-arm64 "$FIREBASE_DIR"
fi

work="$(mktemp -d "${RUNNER_TEMP:?}/kira-ios-release.XXXXXX")"
lto_dir="$work/lto-objects"
mkdir -p "$lto_dir"

# Backup Debug xtool.yml and always restore on exit.
cp "$ROOT/xtool.yml" "$work/xtool.debug.yml"
restore_manifest() {
  if [[ -f "$work/xtool.debug.yml" ]]; then
    cp "$work/xtool.debug.yml" "$ROOT/xtool.yml"
  fi
  rm -rf -- "$work" "$ROOT/xtool.release.yml"
}
trap restore_manifest EXIT

# Materialize Release xtool.yml bound to canonical version, prebuilt Firebase 12.15.0 XCFrameworks
# (zero IDFA), -ObjC, -object_path_lto (preserving LTO objects for llvm-dsymutil), and prebuilt
# ComposeApp.framework if already linked by the preceding strict Gradle step.
PREBUILT_COMPOSE_FW="$ROOT/composeApp/build/bin/iosArm64/releaseFramework/ComposeApp.framework"
COMPOSE_RESOURCES_DIR="$ROOT/composeApp/build/kotlin-multiplatform-resources/aggregated-resources/iosArm64"

if [[ -f "$PREBUILT_COMPOSE_FW/ComposeApp" && ! -d "$COMPOSE_RESOURCES_DIR" ]]; then
  # Materialize aggregated Compose resources if the strict preflight only ran linkReleaseFrameworkIosArm64.
  bash "$ROOT/scripts/darwinkit/gradle-bridge.sh" \
    --max-workers=1 \
    -Dorg.gradle.jvmargs=-Xmx2g \
    :composeApp:iosArm64AggregateResources
fi

python3 - "$work/xtool.debug.yml" "$work/xtool-release.yml" \
  "$KIRA_VERSION_NAME" "$KIRA_BUILD_NUMBER" "$KIRA_SOURCE_ENTITLEMENTS" \
  "$FIREBASE_DIR/manifest.json" "$lto_dir/kira-lto.o" \
  "$PREBUILT_COMPOSE_FW" "$COMPOSE_RESOURCES_DIR" <<'PY'
import json
import os
import sys
import yaml

(
    src,
    dst,
    version_name,
    build_number,
    entitlements,
    fb_manifest_path,
    lto_object_path,
    prebuilt_compose_fw,
    compose_res_dir,
) = sys.argv[1:10]

data = yaml.safe_load(open(src, encoding="utf-8"))
fb_manifest = json.load(open(fb_manifest_path, encoding="utf-8"))

data["bundleID"] = "me.manga.kira"
host = data["host"]
host["marketingVersion"] = version_name
host["buildVersion"] = build_number
host["infoPath"] = "iosApp/iosApp/Info.plist"
host["entitlementsPath"] = entitlements
host["emitDSYM"] = True

# Release links real FirebaseCrashlytics: NEVER allow undefined _FIRCLSExceptionRecordNSException.
# Pass -ObjC for Firebase static ObjC categories and -object_path_lto so LTO objects stay on disk
# while xtool runs dsymutil.
host["extraLinkerFlags"] = [
    "-ObjC",
    "-object_path_lto",
    lto_object_path,
]

linked_frameworks = list(host.get("linkedFrameworks") or [])
for extra_fw in ("StoreKit", "CoreTelephony", "CFNetwork"):
    if extra_fw not in linked_frameworks:
        linked_frameworks.append(extra_fw)
host["linkedFrameworks"] = linked_frameworks

overrides = host.setdefault("infoOverrides", {})
overrides["CFBundleIdentifier"] = "me.manga.kira"
overrides["CFBundleShortVersionString"] = version_name
overrides["CFBundleVersion"] = build_number
# Internal crash-trigger diagnostics UI stays disabled in production/TestFlight (validate_artifacts.rb).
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

# Reuse already-linked Release ComposeApp.framework when present (avoids double 20-minute LTO link).
frameworks = []
for fw in data.get("frameworks", []):
    fw = dict(fw)
    fw["bundleID"] = "me.manga.kira.ComposeApp"
    if fw.get("name") == "ComposeApp" and os.path.isfile(os.path.join(prebuilt_compose_fw, "ComposeApp")):
        fw = {
            "producer": "prebuilt",
            "name": "ComposeApp",
            "linkage": "static",
            "bundleID": "me.manga.kira.ComposeApp",
            "frameworkPath": prebuilt_compose_fw,
        }
        if os.path.isdir(compose_res_dir):
            fw["composeResourcesPath"] = compose_res_dir
    frameworks.append(fw)

# Wire all 17 staged Firebase 12.15.0 static XCFrameworks (no IDFA / AdSupport).
for fb_fw in fb_manifest["frameworks"]:
    name = fb_fw["name"]
    frameworks.append({
        "producer": "prebuilt",
        "name": name,
        "linkage": "static",
        "bundleID": f"me.manga.kira.firebase.{name}",
        "xcframeworkPath": fb_fw["xcframeworkPath"],
    })
data["frameworks"] = frameworks

# Copy Firebase nested resource bundles (privacy manifests + InAppMessagingDisplayResources.bundle).
mappings = list(data.get("resourceMappings") or [])
for bundle in fb_manifest.get("bundles", []):
    mappings.append({
        "source": bundle["source"],
        "destination": bundle["destination"],
    })
if mappings:
    data["resourceMappings"] = mappings

with open(dst, "w", encoding="utf-8") as handle:
    yaml.safe_dump(data, handle, sort_keys=False)
PY

cp "$work/xtool-release.yml" "$ROOT/xtool.yml"
TERM=dumb xtool dev build --configuration release --triple arm64-apple-ios </dev/null

app_bundle="$ROOT/xtool/Kira.app"
app_binary="$app_bundle/Kira"
dsym_bundle="$ROOT/xtool/Kira.app.dSYM"
dsym_dwarf="$dsym_bundle/Contents/Resources/DWARF/Kira"

[[ -d "$app_bundle" && -f "$app_binary" ]] || { echo "::error::xtool release build produced no $app_binary" >&2; exit 1; }
[[ -d "$dsym_bundle" && -f "$dsym_dwarf" ]] || { echo "::error::xtool release build produced no $dsym_dwarf" >&2; exit 1; }

# Verify Firebase Crashlytics + Core + Messaging linked into the Release executable and zero IDFA symbols exist.
echo "--- Release binary linkage & DWARF verification ---"
find_llvm_tool() {
  local base="$1"
  for cand in "$base" "${base}-18" "${base}-20" "${base}-19" "${base}-17"; do
    if command -v "$cand" >/dev/null 2>&1; then
      command -v "$cand"
      return 0
    fi
  done
  echo "::error::Required LLVM tool '$base' was not found on PATH" >&2
  return 1
}

LLVM_OBJDUMP="$(find_llvm_tool llvm-objdump)"
LLVM_NM="$(find_llvm_tool llvm-nm)"
LLVM_DWARFDUMP="$(find_llvm_tool llvm-dwarfdump)"

if "$LLVM_OBJDUMP" --macho --dylibs-used "$app_binary" > "$work/dylibs.txt" && grep -q "AdSupport.framework" "$work/dylibs.txt"; then
  echo "::error::Release Kira binary unexpectedly links AdSupport.framework" >&2
  exit 1
fi

"$LLVM_NM" "$app_binary" > "$work/nm-symbols.txt"
if grep -E -q "ASIdentifierManager|advertisingIdentifier" "$work/nm-symbols.txt"; then
  echo "::error::Release Kira binary references forbidden ASIdentifierManager/advertisingIdentifier symbols" >&2
  exit 1
fi
if grep -a -E -q "ASIdentifierManager|advertisingIdentifier" "$app_binary"; then
  echo "::error::Release Kira binary contains forbidden advertising-identifier strings" >&2
  exit 1
fi

for required_sym in FIRCLSExceptionRecordNSException OBJC_CLASS_\$_FIRCrashlytics OBJC_CLASS_\$_FIRApp OBJC_CLASS_\$_FIRMessaging; do
  if ! grep -q "$required_sym" "$work/nm-symbols.txt"; then
    echo "::error::Release Kira binary is missing required Firebase symbol: $required_sym" >&2
    exit 1
  fi
done
echo "Verified Firebase Crashlytics/Core/Messaging symbols linked and zero AdSupport/IDFA symbols present."

# Verify UUID parity and non-empty Swift + Kotlin DWARF compile units in Kira.app.dSYM.
app_uuid="$("$LLVM_DWARFDUMP" --uuid "$app_binary" | grep -oE 'UUID: [0-9A-Fa-f-]+' | sort)"
dsym_uuid="$("$LLVM_DWARFDUMP" --uuid "$dsym_bundle" | grep -oE 'UUID: [0-9A-Fa-f-]+' | sort)"
[[ -n "$app_uuid" && "$app_uuid" == "$dsym_uuid" ]] || {
  echo "::error::UUID mismatch between Kira.app ($app_uuid) and Kira.app.dSYM ($dsym_uuid)" >&2
  exit 1
}
echo "Verified UUID parity: $app_uuid"

python3 - "$dsym_bundle" "$LLVM_DWARFDUMP" <<'PY'
import json
import re
import subprocess
import sys

dsym, dwarfdump = sys.argv[1], sys.argv[2]
stats = subprocess.check_output([dwarfdump, "--statistics", dsym], text=True)
info = subprocess.check_output([dwarfdump, "--debug-info", "--recurse-depth=0", dsym], text=True)
line_tables = subprocess.check_output([dwarfdump, "--debug-line", dsym], text=True)

cu_tags = re.findall(r"DW_TAG_compile_unit", info)
cu_names = re.findall(r'DW_AT_name\s+\("([^"]+)"\)', info)
# Check both DW_TAG_compile_unit names and DWARF debug_line file tables (LTO/WMO may merge files into one CU).
all_paths = cu_names + re.findall(r'"([^"]+\.(?:swift|kt))"', line_tables) + re.findall(r'name:\s+"([^"]+)"', line_tables)
swift_hits = sorted({p for p in all_paths if "iosApp/" in p or p.endswith(".swift")})
kotlin_hits = sorted({p for p in all_paths if "me/manga/kira/" in p or p.endswith(".kt")})

print(f"DWARF compile_units={len(cu_tags)} cu_names={cu_names[:10]}")
print(f"DWARF source references: swift={len(swift_hits)} kotlin={len(kotlin_hits)}")
if swift_hits:
    print(f"  sample swift:  {swift_hits[:3]}")
if kotlin_hits:
    print(f"  sample kotlin: {kotlin_hits[:3]}")
try:
    parsed_stats = json.loads(stats)
    print(json.dumps({
        "file": parsed_stats.get("file"),
        "version": parsed_stats.get("version"),
        "#functions": parsed_stats.get("#functions"),
        "#inlined functions": parsed_stats.get("#inlined functions"),
        "#bytes in .debug_info": parsed_stats.get("#bytes in .debug_info"),
        "#bytes in .debug_line": parsed_stats.get("#bytes in .debug_line"),
    }, indent=2))
except Exception:
    print(stats[:1000])

if not cu_tags:
    raise SystemExit("ERROR: Kira.app.dSYM has zero DW_TAG_compile_unit entries")
if not swift_hits:
    raise SystemExit("ERROR: Kira.app.dSYM has no Swift (iosApp/) DWARF compile-unit/line entries")
if not kotlin_hits:
    raise SystemExit("ERROR: Kira.app.dSYM has no Kotlin (me/manga/kira/) DWARF compile-unit/line entries")
PY

if [[ "$UNSIGNED_VERIFY" -eq 1 ]]; then
  echo "Unsigned Release Firebase + DWARF verification passed on Linux."
  exit 0
fi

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
