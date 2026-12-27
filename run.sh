#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
export MOBILE_PROJECT=airel MOBILE_ID=com.airplay.android MOBILE_DEFAULT=tv
export MOBILE_LOCK=app/build/.mobile.lock MOBILE_DEBUG_ID=com.airplay.android.dev
export MOBILE_IOS_NAME='' MOBILE_MAC=0 MOBILE_PORTABLE=1
exec python3 -B scripts/mobile_runner.py "$@"
