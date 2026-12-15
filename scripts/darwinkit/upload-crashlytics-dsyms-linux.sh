#!/usr/bin/env bash
# Linux-native Crashlytics dSYM uploader matching Firebase's `upload-symbols` CLI contract:
#   upload-crashlytics-dsyms-linux.sh -gsp <GoogleService-Info.plist> -p ios <dsym_paths...>
#
# Uses SHA-256-pinned mozilla/dump_syms + firebase-crashlytics-buildtools.jar (recorded in
# release/verified-tools.json). Never prints GOOGLE_APP_ID or plist contents.
set -euo pipefail
umask 077

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
PINS_FILE="$ROOT/release/verified-tools.json"
FORMAT="${KIRA_CRASHLYTICS_SYMBOL_FORMAT:-csym}"

GSP_PATH=""
PLATFORM=""
DSYM_PATHS=()

while [[ $# -gt 0 ]]; do
  case "$1" in
    -gsp)
      GSP_PATH="${2:?Missing value for -gsp}"
      shift 2
      ;;
    -p)
      PLATFORM="${2:?Missing value for -p}"
      shift 2
      ;;
    -*)
      echo "Unsupported flag: $1" >&2
      exit 2
      ;;
    *)
      DSYM_PATHS+=("$1")
      shift
      ;;
  esac
done

[[ -f "$GSP_PATH" ]] || { echo "Firebase configuration file missing" >&2; exit 1; }
[[ "$PLATFORM" == "ios" ]] || { echo "Expected -p ios, got '$PLATFORM'" >&2; exit 2; }
[[ "${#DSYM_PATHS[@]}" -gt 0 ]] || { echo "At least one .dSYM path is required" >&2; exit 2; }
[[ "$FORMAT" == "csym" || "$FORMAT" == "breakpad" ]] || {
  echo "Unsupported KIRA_CRASHLYTICS_SYMBOL_FORMAT '$FORMAT' (expected csym or breakpad)" >&2
  exit 2
}

read -r DUMP_SYMS_VER DUMP_SYMS_URL DUMP_SYMS_SHA256 BUILDTOOLS_VER BUILDTOOLS_URL BUILDTOOLS_SHA256 < <(
  python3 - "$PINS_FILE" <<'PY'
import json, sys
pins = json.load(open(sys.argv[1], encoding="utf-8"))
tools = pins["crashlytics_linux_tools"]
ds = tools["dump_syms"]
bt = tools["buildtools"]
print(ds["version"], ds["url"], ds["sha256"], bt["version"], bt["url"], bt["sha256"])
PY
)

TOOL_CACHE="${KIRA_CRASHLYTICS_TOOLS_DIR:-${RUNNER_TEMP:-/tmp}/kira-crashlytics-tools}"
mkdir -p "$TOOL_CACHE"

DUMP_SYMS_ARCHIVE="$TOOL_CACHE/dump_syms-${DUMP_SYMS_VER}.tar.xz"
DUMP_SYMS_DIR="$TOOL_CACHE/dump_syms-${DUMP_SYMS_VER}"
BUILDTOOLS_JAR="$TOOL_CACHE/firebase-crashlytics-buildtools-${BUILDTOOLS_VER}.jar"

if [[ ! -x "$DUMP_SYMS_DIR/dump_syms" ]]; then
  if [[ ! -f "$DUMP_SYMS_ARCHIVE" ]] || ! echo "${DUMP_SYMS_SHA256}  ${DUMP_SYMS_ARCHIVE}" | sha256sum -c - >/dev/null 2>&1; then
    curl -fsSL --retry 3 --retry-delay 5 -o "$DUMP_SYMS_ARCHIVE" "$DUMP_SYMS_URL"
    echo "${DUMP_SYMS_SHA256}  ${DUMP_SYMS_ARCHIVE}" | sha256sum -c - >/dev/null
  fi
  rm -rf -- "$DUMP_SYMS_DIR"
  mkdir -p "$DUMP_SYMS_DIR"
  tar -xf "$DUMP_SYMS_ARCHIVE" -C "$DUMP_SYMS_DIR"
  found_bin="$(find "$DUMP_SYMS_DIR" -name dump_syms -type f | head -n 1)"
  [[ -n "$found_bin" ]] || { echo "dump_syms binary not found in archive" >&2; exit 1; }
  if [[ "$found_bin" != "$DUMP_SYMS_DIR/dump_syms" ]]; then
    mv "$found_bin" "$DUMP_SYMS_DIR/dump_syms"
  fi
  chmod 0755 "$DUMP_SYMS_DIR/dump_syms"
fi

if [[ ! -f "$BUILDTOOLS_JAR" ]] || ! echo "${BUILDTOOLS_SHA256}  ${BUILDTOOLS_JAR}" | sha256sum -c - >/dev/null 2>&1; then
  curl -fsSL --retry 3 --retry-delay 5 -o "$BUILDTOOLS_JAR" "$BUILDTOOLS_URL"
  echo "${BUILDTOOLS_SHA256}  ${BUILDTOOLS_JAR}" | sha256sum -c - >/dev/null
fi

# Extract GOOGLE_APP_ID safely without logging it.
GOOGLE_APP_ID="$(
  python3 - "$GSP_PATH" <<'PY'
import plistlib, re, sys
with open(sys.argv[1], "rb") as fh:
    data = plistlib.load(fh)
app_id = str(data.get("GOOGLE_APP_ID") or "").strip()
if not re.fullmatch(r"1:[0-9]+:ios:[0-9a-fA-F]+", app_id):
    raise SystemExit("Invalid or missing iOS GOOGLE_APP_ID in GoogleService-Info.plist")
print(app_id)
PY
)"

WORK_DIR="$(mktemp -d "${RUNNER_TEMP:-/tmp}/kira-crashlytics-upload.XXXXXX")"
trap 'rm -rf -- "$WORK_DIR"' EXIT
CACHE_DIR="$WORK_DIR/symbols"
mkdir -p "$CACHE_DIR"

for dsym in "${DSYM_PATHS[@]}"; do
  python3 -B "$ROOT/scripts/darwinkit/convert_dsym_to_crashlytics.py" \
    --dump-syms "$DUMP_SYMS_DIR/dump_syms" \
    --dsym "$dsym" \
    --out-dir "$CACHE_DIR" \
    --format "$FORMAT" \
    --arch arm64
done

GENERATED_COUNT="$(find "$CACHE_DIR" -maxdepth 1 -type f | wc -l | tr -d ' ')"
[[ "$GENERATED_COUNT" -ge 1 ]] || { echo "No symbol files were generated from dSYM input" >&2; exit 1; }

if [[ "${KIRA_CRASHLYTICS_DRY_RUN:-0}" == "1" ]]; then
  echo "Dry-run complete: generated ${GENERATED_COUNT} ${FORMAT} symbol file(s)"
  exit 0
fi

JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/java}"
JAVA_BIN="${JAVA_BIN:-java}"

LOG_FILE="$WORK_DIR/upload.log"
set +e
"$JAVA_BIN" -jar "$BUILDTOOLS_JAR" \
  -uploadNativeSymbols \
  -symbolGenerator "$FORMAT" \
  -symbolFileCacheDir "$CACHE_DIR" \
  -googleAppId "$GOOGLE_APP_ID" \
  -clientName "kira-linux-crashlytics-uploader" \
  -clientVersion "$BUILDTOOLS_VER" \
  -verbose >"$LOG_FILE" 2>&1
UPLOAD_EXIT=$?
set -e

REMAINING_COUNT="$(find "$CACHE_DIR" -maxdepth 1 -type f | wc -l | tr -d ' ')"
UPLOADED_OK=0
if grep -q "Crashlytics symbol file uploaded successfully" "$LOG_FILE"; then
  UPLOADED_OK=1
fi

if [[ "$UPLOAD_EXIT" -ne 0 || "$UPLOADED_OK" -ne 1 || "$REMAINING_COUNT" -ne 0 ]]; then
  # Print sanitized diagnostics (strip GOOGLE_APP_ID and any URL path containing it).
  echo "Crashlytics Linux symbol upload failed (format=${FORMAT}, exit=${UPLOAD_EXIT}, remaining=${REMAINING_COUNT})" >&2
  grep -iE "PUT response|Unknown error|Exception|Invalid|HTTP|status" "$LOG_FILE" \
    | sed "s/${GOOGLE_APP_ID}/[REDACTED_APP_ID]/g" >&2 || true
  exit 1
fi

# Emit the exact sanitized confirmation marker expected by release/ios/upload_crashlytics_dsyms.rb.
HTTP_SUMMARY="$(grep -oE 'PUT response: \[reqId=[^]]+\] [0-9]+' "$LOG_FILE" | head -n 5 || true)"
if [[ -n "$HTTP_SUMMARY" ]]; then
  printf '%s\n' "$HTTP_SUMMARY"
fi
echo "Successfully uploaded Crashlytics symbols (${GENERATED_COUNT} ${FORMAT} bundle(s))"
