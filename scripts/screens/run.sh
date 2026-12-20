#!/bin/bash
# Walk before.apk and after.apk (debug Vesta builds) on an explicit disposable emulator (e.g.
# emulator-5554, English locale, >=1080x2300 portrait display) against the local synthetic mock server.
# Stages both walks in one fresh run directory and publishes shots/{before,after} only if both succeed.
set -euo pipefail
cd "$(dirname "$0")"

SERIAL="${1:-${VESTA_SCREENS_SERIAL:-}}"
if [[ ! "$SERIAL" =~ ^emulator-[0-9]+$ ]]; then
  echo "Usage: $0 <emulator-serial> (or set VESTA_SCREENS_SERIAL=emulator-<port>)" >&2
  exit 2
fi

for tag in before after; do
  python3 -c 'import sys; from drive import is_debuggable_apk; sys.exit(0 if is_debuggable_apk(sys.argv[1]) else 1)' "$tag.apk" || {
    echo "Missing, wrong-package, or non-debuggable APK: $(pwd)/$tag.apk" >&2
    exit 2
  }
done

if [[ -L "$PWD/shots" ]]; then
  echo "Refusing symlinked shots directory: $PWD/shots" >&2
  exit 2
fi
mkdir -p "$PWD/shots"
rm -rf "$PWD/shots/before" "$PWD/shots/after"
STAGE_DIR="$(mktemp -d "$PWD/shots/.staging.XXXXXX")"
MOCK_PID=""
cleanup() {
  if [[ -n "$MOCK_PID" ]]; then
    kill "$MOCK_PID" 2>/dev/null || true
  fi
  rm -rf "$STAGE_DIR"
}
trap cleanup EXIT

READY_TOKEN="$(python3 -c 'import uuid; print(uuid.uuid4().hex)')"
python3 mock.py flags "$READY_TOKEN" > mock.log 2>&1 &
MOCK_PID=$!

READY=0
for _ in $(seq 1 30); do
  if ! kill -0 "$MOCK_PID" 2>/dev/null; then
    echo "mock.py exited early; see $(pwd)/mock.log" >&2
    exit 1
  fi
  if python3 - "$READY_TOKEN" <<'PY'
import json, sys, urllib.request
expected = sys.argv[1]
try:
    with urllib.request.urlopen("http://127.0.0.1:18099/__screens_ready", timeout=1) as resp:
        data = json.loads(resp.read().decode("utf-8"))
        sys.exit(0 if resp.status == 200 and data.get("ready_token") == expected else 1)
except Exception:
    sys.exit(1)
PY
  then
    READY=1
    break
  fi
  sleep 0.2
done

if [[ "$READY" -ne 1 ]]; then
  echo "mock.py did not become ready with expected token on 127.0.0.1:18099" >&2
  exit 1
fi

for tag in before after; do
  python3 drive.py "$tag" --serial "$SERIAL" --shots-root "$STAGE_DIR"
done

mv "$STAGE_DIR/before" "$PWD/shots/before"
mv "$STAGE_DIR/after" "$PWD/shots/after"
