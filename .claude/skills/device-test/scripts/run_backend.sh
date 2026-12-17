#!/usr/bin/env bash
# Runs the real backend (test-mode key from backend/.env) on port 8081, in the foreground.
# Start it with the Bash tool's run_in_background and stop it with TaskStop.
#
# Phone sign-in: the debug app sends a Google ID token for the test service's URL (auth.audience in
# android/local.properties), issued to the test invoker service account (auth.invokerSa). AUTH_AUDIENCE and
# ALLOWED_INVOKERS come from backend/.env when it sets them; otherwise from those two lines, so this local backend
# accepts exactly the tokens the deployed test service accepts.
set -euo pipefail
REPO=$(cd "$(dirname "$0")/../../../.." && pwd)
cd "$REPO/backend"
if ! grep -q '^STRIPE_SECRET_KEY=[rs]k_test_' .env; then
  echo "backend/.env does not hold a TEST key: refusing to run device tests" >&2
  exit 1
fi
prop() { sed -n "s/^$1=//p" "$REPO/android/local.properties" | tail -1 | tr -d '\r'; }
if ! grep -q '^AUTH_AUDIENCE=' .env; then
  AUTH_AUDIENCE=$(prop auth.audience)
  ALLOWED_INVOKERS=$(prop auth.invokerSa)
  if [[ -z "$AUTH_AUDIENCE" || -z "$ALLOWED_INVOKERS" ]]; then
    echo "set auth.audience and auth.invokerSa in android/local.properties (docs/dev-setup.md)" >&2
    exit 1
  fi
  case "$AUTH_AUDIENCE $ALLOWED_INVOKERS" in
    *live*) echo "auth.audience / auth.invokerSa look like LIVE: refusing" >&2; exit 1 ;;
  esac
  export AUTH_AUDIENCE ALLOWED_INVOKERS
fi
exec env PORT=8081 ./gradlew -q run
