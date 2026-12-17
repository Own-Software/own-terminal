# Helpers for manual integration tests on a test phone over adb (USB or Wireless debugging).
# Source it in every Bash call (shell state doesn't persist between calls):
#   source .claude/skills/device-test/scripts/device.sh
# Test mode only: drives the DEBUG app (uk.ownterminal.app.debug) against the local or deployed TEST backend.
#
# Which phone: $ANDROID_SERIAL when set (every adb call, Gradle's installDebug and infra/mode.sh honour it), else the
# one chosen with `dt_use SERIAL` (remembered in $DT_STATE/serial), else adb's only device.

DT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
DT_REPO=$(cd "$DT_DIR/../../../.." && pwd)
DT_STATE=$HOME/.cache/ownterminal-device-test
PKG=uk.ownterminal.app.debug
# Scratch folder for screenshots and videos; set OUT (or DT_OUT_DIR) to put them elsewhere.
OUT=${OUT:-${DT_OUT_DIR:-${TMPDIR:-/tmp}/ownterminal-device-test}/$(date +%F)}
mkdir -p "$DT_STATE" "$OUT"
if [ -z "${ANDROID_SERIAL:-}" ] && [ -s "$DT_STATE/serial" ]; then export ANDROID_SERIAL=$(cat "$DT_STATE/serial"); fi

# dt_use SERIAL: use this phone (adb devices lists serials) in this and later calls; dt_use - forgets the choice.
dt_use() {
  if [ "$1" = - ]; then rm -f "$DT_STATE/serial"; unset ANDROID_SERIAL; echo "phone: adb's only device"; return; fi
  export ANDROID_SERIAL=$1
  dt_check && echo "$1" >"$DT_STATE/serial"
}

ui() { python3 "$DT_DIR/ui.py" "$@"; }

# wait_log REGEX [SECONDS]: wait for a NEW app log line (tag CardReader) matching REGEX; prints it.
# Start it BEFORE the action that causes the line (or in the background with &), or it misses it.
wait_log() { python3 "$DT_DIR/waitlog.py" "$@"; }

app_start() { adb shell monkey -p $PKG -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; }
app_kill() { adb shell am force-stop $PKG; echo "$(date +%T) app killed"; }

# amount "12.50": type an amount on the keypad (Charge screen).
amount() { local s=$1 i; for ((i = 0; i < ${#s}; i++)); do ui tap "${s:i:1}"; done; }

# Block / restore THIS APP's internet only; adb over Wi-Fi keeps working. Packets are dropped silently, like a hung
# connection (the SDK then waits ~90 s before failing).
net_off() {
  adb shell cmd connectivity set-chain3-enabled true
  adb shell cmd connectivity set-package-networking-enabled false $PKG >/dev/null
  echo "$(date +%T.%3N) app internet OFF"
}
net_on() {
  adb shell cmd connectivity set-package-networking-enabled true $PKG >/dev/null
  adb shell cmd connectivity set-chain3-enabled false
  echo "$(date +%T.%3N) app internet ON"
}

# backend_mode real|cloud|refuse|down: where the phone's 127.0.0.1:8080 (the debug build's backend.url) goes.
#   real   -> the real test backend on the development machine, :8081 (run_backend.sh)
#   cloud  -> the deployed TEST service (ownterminal-backend-test) through cloud_relay.py on :8083; it must be open to
#             phones (infra/mode.sh open test) and this phone's debug key enrolled (dt_enrol)
#   refuse -> fake403.py on :8082, answering 403 like Cloud Run after the budget kill switch
#   down   -> nothing (connection refused)
backend_mode() {
  case $1 in
    real) adb reverse tcp:8080 tcp:8081 >/dev/null ;;
    cloud) adb reverse tcp:8080 tcp:8083 >/dev/null ;;
    refuse) adb reverse tcp:8080 tcp:8082 >/dev/null ;;
    down) adb reverse --remove tcp:8080 2>/dev/null ;;
    *) echo "backend_mode real|cloud|refuse|down" >&2; return 1 ;;
  esac
  echo "$(date +%T) backend: $1"
}

# dt_enrol: let this phone's debug app sign in to the TEST backends (its key into the test pool; infra/mode.sh enrol
# test --debug, confirmed for you). Takes effect 70-90 s later; until then the app says "isn't set up" and recovers by
# itself when it comes back on screen or on Connect. Enrolling an enrolled key changes nothing. Never live.
dt_enrol() {
  dt_check || return 1
  local f=$DT_STATE/debug.jwk.json
  # Copied here first: mode.sh's own adb calls would read (and swallow) the piped "y".
  adb shell test -s /sdcard/Android/data/$PKG/files/enrol/debug.jwk.json || { app_start; sleep 8; }
  adb exec-out cat /sdcard/Android/data/$PKG/files/enrol/debug.jwk.json >"$f" || return 1
  printf 'y\n' | "$DT_REPO/infra/mode.sh" enrol test --debug --jwk-file "$f"
  rm -f "$f"
}

# dt_kid: the kid of this phone's debug key (from the app's enrol file), e.g. test-phone-0123456789.
dt_kid() {
  adb exec-out cat /sdcard/Android/data/$PKG/files/enrol/debug.jwk.json |
    python3 -c 'import json,sys; d=json.load(sys.stdin); print(d["jwk"]["kid"], d["securityLevel"], d["model"])'
}

# shot NAME: screenshot to $OUT/NAME.png
shot() { adb exec-out screencap -p >"$OUT/$1.png" && echo "shot $OUT/$1.png"; }

# rec_start NAME / rec_stop: screen recording to $OUT/NAME.mp4. Android stops recordings at 180 s by itself, so start
# recording just before the interesting part (e.g. after a long SDK wait).
rec_start() {
  REC_NAME=$1
  adb shell rm -f "/sdcard/Movies/$REC_NAME.mp4"
  adb shell screenrecord --size 720x1560 --bit-rate 4000000 --time-limit 180 "/sdcard/Movies/$REC_NAME.mp4" &
  REC_PID=$!
  sleep 1.5
}
rec_stop() {
  local name=${1:-$REC_NAME}
  sleep 2
  adb shell pkill -INT screenrecord
  [ -n "$REC_PID" ] && wait "$REC_PID" 2>/dev/null
  sleep 1.5
  adb pull "/sdcard/Movies/$name.mp4" "$OUT/$name.mp4" >/dev/null && adb shell rm -f "/sdcard/Movies/$name.mp4" &&
    echo "saved $OUT/$name.mp4"
}

locked() { adb shell dumpsys window | grep -q "isKeyguardShowing=true"; }

# wait_unlocked: block until someone unlocks the phone (ask them first).
wait_unlocked() { until ! locked; do sleep 3; done; echo "unlocked"; }

# dt_check: the chosen phone ($ANDROID_SERIAL) is attached, or exactly one is; never a model matching one of the shell
# glob patterns in $DT_FORBIDDEN_MODELS (space-separated, e.g. "SM-X123*"): set it to keep device tests off a phone
# that is in real use. Prints model, serial and battery: check the model is the phone you meant.
dt_check() {
  local n model
  if [ -n "${ANDROID_SERIAL:-}" ]; then
    if [ "$(adb get-state 2>/dev/null)" != device ]; then echo "phone $ANDROID_SERIAL is not attached (adb devices)" >&2; return 1; fi
  else
    n=$(adb devices | grep -c "device$")
    if [ "$n" != 1 ]; then echo "need exactly one adb device, found $n: pick one with dt_use SERIAL (wireless debugging off?)" >&2; return 1; fi
  fi
  model=$(adb shell getprop ro.product.model | tr -d '\r')
  local pat pats
  read -r -a pats <<<"${DT_FORBIDDEN_MODELS:-}"  # split on spaces without filename globbing
  for pat in "${pats[@]}"; do
    # shellcheck disable=SC2254
    case "$model" in
      $pat) echo "model $model matches DT_FORBIDDEN_MODELS ($pat): never run device tests on it" >&2; return 1 ;;
    esac
  done
  echo "device: $model ($(adb get-serialno | tr -d '\r')), Android $(adb shell getprop ro.build.version.release | tr -d '\r'), battery $(adb shell dumpsys battery | awk '$1=="level:"{print $2}')%"
}

# dt_setup: simulated-reader debug build installed, phone points at the real test backend, screen kept awake.
# Saves what it changes; dt_teardown puts it back. Start run_backend.sh and fake403.py separately (background).
dt_setup() {
  dt_check || return 1
  local lp=$DT_REPO/android/local.properties
  # Save the original value only once: a second dt_setup before dt_teardown would otherwise save our own "true".
  [ -f "$DT_STATE/reader.simulated" ] || grep '^reader.simulated=' "$lp" >"$DT_STATE/reader.simulated"
  sed -i 's/^reader.simulated=.*/reader.simulated=true/' "$lp"
  (cd "$DT_REPO/android" && ./gradlew -q :app:installDebug) || return 1
  [ -f "$DT_STATE/screen_off_timeout" ] || adb shell settings get system screen_off_timeout | tr -d '\r' >"$DT_STATE/screen_off_timeout"
  adb shell settings put system screen_off_timeout 1800000
  backend_mode real
  echo "setup done (saved: $(cat "$DT_STATE/reader.simulated"), screen_off_timeout=$(cat "$DT_STATE/screen_off_timeout"))"
}

# dt_teardown: undo dt_setup and anything the helpers changed. Then stop the backends with TaskStop.
dt_teardown() {
  adb shell pkill -INT screenrecord 2>/dev/null
  net_on
  adb reverse --remove tcp:8080 2>/dev/null
  if [ -f "$DT_STATE/screen_off_timeout" ]; then
    adb shell settings put system screen_off_timeout "$(cat "$DT_STATE/screen_off_timeout")" && rm "$DT_STATE/screen_off_timeout"
  fi
  if [ -f "$DT_STATE/reader.simulated" ]; then
    sed -i "s/^reader.simulated=.*/$(cat "$DT_STATE/reader.simulated")/" "$DT_REPO/android/local.properties" &&
      rm "$DT_STATE/reader.simulated"
  fi
  grep '^reader.simulated=' "$DT_REPO/android/local.properties"
  echo "screen_off_timeout=$(adb shell settings get system screen_off_timeout | tr -d '\r'); Bluetooth/Location left as they are"
}
