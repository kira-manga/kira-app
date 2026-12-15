#!/usr/bin/env bash
# Stage SHA-256-verified prebuilt Firebase iOS SDK 12.15.0 XCFrameworks on Linux
# with zero IDFA / AdSupport symbols (excludes GoogleAppMeasurementIdentitySupport
# and GoogleAdsOnDeviceConversion).
set -euo pipefail
umask 077

SLICE="${1:-ios-arm64}"
OUT_DIR="${2:-${RUNNER_TEMP:?RUNNER_TEMP is required}/kira-firebase-xcframeworks}"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
PINS_FILE="$ROOT/release/verified-tools.json"

case "$SLICE" in
  ios-arm64|ios-arm64_x86_64-simulator) ;;
  *)
    echo "::error::Unsupported Firebase XCFramework slice '$SLICE' (expected ios-arm64 or ios-arm64_x86_64-simulator)" >&2
    exit 2
    ;;
esac

read -r FIREBASE_VERSION FIREBASE_ZIP_URL FIREBASE_ZIP_SHA256 < <(
  python3 - "$PINS_FILE" <<'PY'
import json, sys
pins = json.load(open(sys.argv[1], encoding="utf-8"))
fb = pins["swiftpm"]["firebase"]
print(fb["version"], fb["xcframeworks_zip_url"], fb["xcframeworks_zip_sha256"])
PY
)

CACHE_DIR="${RUNNER_TEMP}/kira-firebase-cache-${FIREBASE_VERSION}"
ZIP_PATH="$CACHE_DIR/Firebase-${FIREBASE_VERSION}.zip"
mkdir -p "$CACHE_DIR"

if [[ -f "$ZIP_PATH" ]]; then
  if ! echo "${FIREBASE_ZIP_SHA256}  ${ZIP_PATH}" | sha256sum -c - >/dev/null 2>&1; then
    rm -f -- "$ZIP_PATH"
  fi
fi

if [[ ! -f "$ZIP_PATH" ]]; then
  echo "Downloading pinned Firebase iOS SDK ${FIREBASE_VERSION} XCFrameworks..."
  curl -fsSL --retry 3 --retry-delay 5 -o "$ZIP_PATH" "$FIREBASE_ZIP_URL"
  echo "${FIREBASE_ZIP_SHA256}  ${ZIP_PATH}" | sha256sum -c -
fi

rm -rf -- "$OUT_DIR"
mkdir -p "$OUT_DIR"

# Exact required Firebase 12.15.0 products & static dependencies (matches iosApp/project.yml):
#   - FirebaseCore, FirebaseAnalyticsCore (FirebaseAnalytics + GoogleAppMeasurement WITHOUT
#     GoogleAppMeasurementIdentitySupport or GoogleAdsOnDeviceConversion),
#     FirebaseCrashlytics, FirebaseMessaging, FirebaseInAppMessaging-Beta.
declare -a REQUIRED_XCFRAMEWORKS=(
  "Firebase/FirebaseAnalytics/FBLPromises.xcframework"
  "Firebase/FirebaseAnalytics/FirebaseAnalytics.xcframework"
  "Firebase/FirebaseAnalytics/FirebaseCore.xcframework"
  "Firebase/FirebaseAnalytics/FirebaseCoreInternal.xcframework"
  "Firebase/FirebaseAnalytics/FirebaseInstallations.xcframework"
  "Firebase/FirebaseAnalytics/GoogleAppMeasurement.xcframework"
  "Firebase/FirebaseAnalytics/GoogleUtilities.xcframework"
  "Firebase/FirebaseAnalytics/nanopb.xcframework"
  "Firebase/FirebaseCrashlytics/FirebaseCoreExtension.xcframework"
  "Firebase/FirebaseCrashlytics/FirebaseCrashlytics.xcframework"
  "Firebase/FirebaseCrashlytics/FirebaseRemoteConfigInterop.xcframework"
  "Firebase/FirebaseCrashlytics/FirebaseSessions.xcframework"
  "Firebase/FirebaseCrashlytics/GoogleDataTransport.xcframework"
  "Firebase/FirebaseCrashlytics/Promises.xcframework"
  "Firebase/FirebaseInAppMessaging/FirebaseABTesting.xcframework"
  "Firebase/FirebaseInAppMessaging/FirebaseInAppMessaging.xcframework"
  "Firebase/FirebaseMessaging/FirebaseMessaging.xcframework"
)

STAGE_RAW="$OUT_DIR/.raw"
mkdir -p "$STAGE_RAW"

unzip_patterns=()
for xcfw in "${REQUIRED_XCFRAMEWORKS[@]}"; do
  unzip_patterns+=("${xcfw}/Info.plist" "${xcfw}/${SLICE}/*")
done

unzip -q -o "$ZIP_PATH" "${unzip_patterns[@]}" -d "$STAGE_RAW"

# Flatten into $OUT_DIR/<Name>.xcframework so xtool.yml entries are deterministic and clean,
# and emit manifest.json with every staged framework and nested resource bundle.
python3 - "$STAGE_RAW" "$OUT_DIR" "$SLICE" "${REQUIRED_XCFRAMEWORKS[@]}" <<'PY'
import json
import os
import shutil
import sys
from pathlib import Path

stage_raw = Path(sys.argv[1])
out_dir = Path(sys.argv[2])
slice_id = sys.argv[3]
entries = sys.argv[4:]

forbidden = {
    "GoogleAppMeasurementIdentitySupport",
    "GoogleAdsOnDeviceConversion",
}

frameworks = []
bundles = []
seen_bundles = set()

for rel in entries:
    src = stage_raw / rel
    if not src.is_dir():
        raise SystemExit(f"Missing expected Firebase XCFramework in zip: {rel}")
    xcfw_name = src.name
    fw_name = xcfw_name.removesuffix(".xcframework")
    if fw_name in forbidden:
        raise SystemExit(f"Refusing to stage forbidden advertising framework: {fw_name}")

    dst = out_dir / xcfw_name
    if dst.exists():
        shutil.rmtree(dst)
    shutil.move(str(src), str(dst))

    slice_fw = dst / slice_id / f"{fw_name}.framework"
    if not slice_fw.is_dir():
        raise SystemExit(f"Missing expected slice {slice_id}/{fw_name}.framework inside {dst}")
    binary = slice_fw / fw_name
    if not binary.is_file():
        raise SystemExit(f"Missing static binary {binary}")

    frameworks.append({
        "name": fw_name,
        "xcframeworkPath": str(dst),
        "frameworkPath": str(slice_fw),
    })

    for child in sorted(slice_fw.iterdir()):
        if child.is_dir() and child.name.endswith(".bundle"):
            if child.name not in seen_bundles:
                seen_bundles.add(child.name)
                bundles.append({
                    "source": str(child),
                    "destination": child.name,
                })

shutil.rmtree(stage_raw)

manifest = {
    "slice": slice_id,
    "frameworks": frameworks,
    "bundles": bundles,
}
(out_dir / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
print(f"Staged {len(frameworks)} Firebase XCFrameworks and {len(bundles)} resource bundles into {out_dir}")
PY

# Hard fail-closed check: verify zero IDFA / ASIdentifierManager references entered the staged slices.
if grep -r -a -E -q "ASIdentifierManager|advertisingIdentifier" "$OUT_DIR"; then
  echo "::error::Staged Firebase XCFrameworks contain forbidden advertising-identifier references!" >&2
  rm -rf -- "$OUT_DIR"
  exit 1
fi

if [[ -n "${GITHUB_ENV:-}" ]]; then
  printf 'KIRA_FIREBASE_XCFRAMEWORKS_DIR=%s\n' "$OUT_DIR" >> "$GITHUB_ENV"
fi
