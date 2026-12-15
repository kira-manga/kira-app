#!/usr/bin/env bash
# Prepare a ui-test-actions session token digest without ever logging the raw token.
#   mode=interactive -> validates caller-supplied 64-hex INPUT_DIGEST
#   mode=ci          -> generates an ephemeral 256-bit token in $RUNNER_TEMP/agent/token (0600),
#                       masks it in Actions logs, and outputs ONLY its SHA-256 hex digest.
set -euo pipefail
umask 077

TEST_MODE="${TEST_MODE:-ci}"
INPUT_DIGEST="${INPUT_DIGEST:-}"

if [[ "$TEST_MODE" == "interactive" ]]; then
  if [[ ! "$INPUT_DIGEST" =~ ^[0-9a-f]{64}$ ]]; then
    echo "::error::interactive mode requires a 64-hex token_sha256 input" >&2
    exit 1
  fi
  printf 'digest=%s\n' "$INPUT_DIGEST" >> "$GITHUB_OUTPUT"
  exit 0
fi

mkdir -p -m 700 "${RUNNER_TEMP:?}/agent"
rm -f "$RUNNER_TEMP/agent/token"
python3 -c '
import hashlib, os, secrets
token = secrets.token_hex(32)
print(f"::add-mask::{token}", flush=True)
path = os.path.join(os.environ["RUNNER_TEMP"], "agent", "token")
with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as handle:
    handle.write(token)
with open(os.environ["GITHUB_OUTPUT"], "a") as output:
    print(f"digest={hashlib.sha256(token.encode()).hexdigest()}", file=output)
'
