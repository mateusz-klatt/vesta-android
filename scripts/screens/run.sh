#!/bin/bash
# Walk before.apk and after.apk on an emulator against the local synthetic mock server.
cd "$(dirname "$0")" || exit 1
python3 mock.py flags > mock.log 2>&1 &
MOCK_PID=$!
trap 'kill "$MOCK_PID" 2>/dev/null || true' EXIT
sleep 2
for tag in before after; do python3 drive.py "$tag" || echo "$tag did not finish"; done
exit 0
