#!/bin/bash
# Diagnostics for vesta#91, not for master: the same walk through two builds, with synthetic data only.
cd "$(dirname "$0")" || exit 1
python3 mock.py flags > mock.log 2>&1 &
sleep 2
for tag in before after; do python3 drive.py "$tag" || echo "$tag did not finish"; done
exit 0
