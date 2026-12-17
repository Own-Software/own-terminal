#!/usr/bin/env bash
# Builds the signed release APK (R8 on, physical reader only, backend from release.* in local.properties).
# Asks for the keystore password. It is never written to disk: it lives only in this script's
# environment and in one non-daemon Gradle run, and is cleared on exit.
#
# Usage: android/release.sh [test|live]   (default test; run in your own terminal, not through an agent)
#   test: release.backend.* in local.properties -> ownterminal-backend-test (Stripe test mode, no real money)
#   live: release.live.backend.* -> ownterminal-backend-live (REAL MONEY)
set -euo pipefail
cd "$(dirname "$0")"

TARGET=${1:-test}
case "$TARGET" in
  test) echo "Building a TEST release (Stripe test mode, no real money)." ;;
  live) echo "*** Building a LIVE release: payments with this app take REAL MONEY. ***" ;;
  *) echo "Usage: $0 [test|live]" >&2; exit 1 ;;
esac

KEYSTORE=$(sed -n 's/^release\.storeFile=//p' local.properties | tail -1)
[ -f "$KEYSTORE" ] || { echo "Keystore not found. Set release.storeFile in android/local.properties." >&2; exit 1; }

trap 'unset OWN_TERMINAL_KEYSTORE_PASSWORD' EXIT
read -rs -p "Keystore password: " OWN_TERMINAL_KEYSTORE_PASSWORD; echo
export OWN_TERMINAL_KEYSTORE_PASSWORD

# Check the password before the long build (keytool reads it from the environment, not the command line).
keytool -list -keystore "$KEYSTORE" -storepass:env OWN_TERMINAL_KEYSTORE_PASSWORD >/dev/null 2>&1 \
  || { echo "Wrong password (or unreadable keystore)." >&2; exit 1; }

# --no-daemon and an in-process Kotlin compiler: no long-lived process keeps the password after the build.
./gradlew --no-daemon --quiet -Pkotlin.compiler.execution.strategy=in-process -Pownterminal.target="$TARGET" clean testDebugUnitTest assembleRelease
unset OWN_TERMINAL_KEYSTORE_PASSWORD

APK=app/build/outputs/apk/release/app-release.apk
SDK=$(sed -n 's/^sdk\.dir=//p' local.properties | tail -1)
APKSIGNER=$(ls -d "$SDK"/build-tools/*/apksigner | sort -V | tail -1)
"$APKSIGNER" verify --print-certs "$APK" | grep -E "SHA-256|DN"
echo "Signed $TARGET release APK: android/$APK"
