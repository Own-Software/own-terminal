#!/usr/bin/env bash
# capture_screens.sh [OUT_DIR] — reproduce every Own Terminal screen on the phone and screenshot it, unattended.
#
# Needs this phone's debug key enrolled in test (dt_enrol, once); the local backend accepts it (run_backend.sh).
# Self-contained: starts the test backends, runs dt_setup, fixes the status bar (demo mode) and silences heads-up
# notifications, drives the app through the fixed sequences below, then restores everything (also on Ctrl-C/failure)
# and lists the PaymentIntents it created. ~13 minutes. Needs the phone unlocked; test mode only.
#
# Shots go to OUT_DIR (default: a fresh temp dir). Numbers and names are permanent (they match ScreensTest.kt): never
# renumber; add new screens at the end. If you keep a separate screenshots repo, copy the shots a change affects into it.
# Reference ids and "Payment from HH:MM" differ on every run, so don't commit screens the change didn't touch.
set -u
SCRIPTS=$(cd "$(dirname "$0")" && pwd)
export OUT=${1:-$(mktemp -d -t ownterminal-screens.XXXX)}
source "$SCRIPTS/device.sh"
START=$(date '+%F %H:%M')
log() { echo "== $(date +%T) $*"; }

# NB: backends are background jobs of this script, so never use a bare `wait` (it would wait for them too).

# --- setup / teardown ------------------------------------------------------------------------------------------------
PIDS=()
cleanup() {
  log "teardown"
  adb shell am broadcast -a com.android.systemui.demo -e command exit >/dev/null 2>&1
  [ -f "$DT_STATE/sysui_demo_allowed" ] && adb shell settings put global sysui_demo_allowed "$(cat "$DT_STATE/sysui_demo_allowed")" && rm "$DT_STATE/sysui_demo_allowed"
  [ -f "$DT_STATE/heads_up" ] && adb shell settings put global heads_up_notifications_enabled "$(cat "$DT_STATE/heads_up")" && rm "$DT_STATE/heads_up"
  dt_teardown
  for p in "${PIDS[@]}"; do kill -- -"$p" 2>/dev/null; done
  sleep 2
  ss -ltn | grep -qE ':(8081|8082) ' && echo "WARNING: a test backend still listens on :8081/:8082" >&2
  "$SCRIPTS/stripe_pis.sh" "$START"
  echo "shots in $OUT"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

dt_check || exit 1
if locked; then echo "phone is locked: unlock it and run again" >&2; exit 1; fi
setsid "$SCRIPTS/run_backend.sh" >"$DT_STATE/backend.log" 2>&1 & PIDS+=($!)
setsid python3 "$SCRIPTS/fake403.py" >"$DT_STATE/fake403.log" 2>&1 & PIDS+=($!)
for _ in $(seq 60); do curl -sf localhost:8081/health >/dev/null && break; sleep 2; done
curl -sf localhost:8081/health >/dev/null || { echo "backend didn't start; see $DT_STATE/backend.log" >&2; exit 1; }
dt_setup || exit 1

[ -f "$DT_STATE/sysui_demo_allowed" ] || adb shell settings get global sysui_demo_allowed | tr -d '\r' >"$DT_STATE/sysui_demo_allowed"
[ -f "$DT_STATE/heads_up" ] || adb shell settings get global heads_up_notifications_enabled | tr -d '\r' >"$DT_STATE/heads_up"
adb shell settings put global heads_up_notifications_enabled 0
adb shell settings put global sysui_demo_allowed 1
demo() { adb shell am broadcast -a com.android.systemui.demo -e command "$@" >/dev/null; }
demo enter
demo clock -e hhmm 1200
demo battery -e level 100 -e plugged false
demo network -e wifi show -e level 4
demo network -e mobile show -e datatype none -e level 4
demo notifications -e visible false

# Same starting point every run: no saved attempt from an earlier (or interrupted) run. Not `pm clear`: that also
# deletes the app's Keystore key (seen on an Android 10 phone), so the phone would need enrolling again and the
# dead key would keep one of the test pool's 8 slots. The debug app is debuggable, so run-as can clear just its data.
app_kill >/dev/null; adb shell run-as $PKG rm -rf shared_prefs databases cache no_backup >/dev/null
for p in BLUETOOTH_SCAN BLUETOOTH_CONNECT ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION; do
  adb shell pm grant $PKG android.permission.$p 2>/dev/null
done
adb shell cmd bluetooth_manager enable >/dev/null 2>&1
adb shell cmd location set-location-enabled true >/dev/null 2>&1
app_kill >/dev/null; app_start
wait_log "Connected:" 40 >/dev/null || { echo "reader didn't connect" >&2; exit 1; }
sleep 1.5

fits() { ui scroll | grep -q "fits, no scrolling" || echo "WARNING: $1 needs scrolling" >&2; }
snap() { sleep "${2:-1.5}"; fits "$1"; shot "$1"; }
still() { sleep "${2:-1.5}"; shot "$1"; } # spinner screens: nothing there can scroll
connect_reader() { # from the Charge screen when the reader shows "not connected"
  if ui dump | grep -q "Reader not connected"; then
    ui tap "Reader not connected. Tap here"; sleep 1.5; ui tap "Connect"; wait_log "Connected:" 40 >/dev/null
    adb shell input keyevent KEYCODE_BACK; sleep 1.5
  fi
}
card() { ui tap "Reader connected"; sleep 1.5; ui tap "$1"; sleep 0.5; adb shell input keyevent KEYCODE_BACK; sleep 1; }
# Charge AMOUNT and cut the app's internet when the log shows MARK (card sent: "Payment status: PROCESSING";
# before the card is sent: "Processing PaymentIntent").
charge_cut_at() { amount "$1"; (wait_log "$2" 60 >/dev/null && net_off) & sleep 0.5; ui tap "Charge £$1.00"; wait $!; }
# tap_wait LABEL REGEX: tap, waiting for a log line that may come before the tap returns (uiautomator is slow).
tap_wait() { (wait_log "$2" 30 >/dev/null) & local w=$!; sleep 0.5; ui tap "$1"; wait $w; }
restart() { sleep 4; app_kill; "$@"; app_start; wait_log "App start: (UNKNOWN|approved|not charged)" 40 >/dev/null; }

# --- S0: plain screens -----------------------------------------------------------------------------------------------
log "S0 plain screens"
card "Approved (Visa)"
ui tap "Reader connected"; snap 25-reader-screen-connected; adb shell input keyevent KEYCODE_BACK; sleep 1
amount 12.5; ui tap "Customer email for receipt (optional)"; sleep 0.8
adb shell input text "jo@example.com"; adb shell input keyevent KEYCODE_BACK; sleep 1
snap 24-charge-screen
ui tap "Charge £12.50"; ui wait "Tap, insert or swipe" 15 >/dev/null; shot 23-present-card
wait_log "Charge result" 30 >/dev/null; snap 19-payment-successful-with-receipt-email
ui tap "New payment"; sleep 1

# --- S1: money taken, answer lost (net off at PROCESSING), all in-session ---------------------------------------------
log "S1 in-session not sure (~2 min SDK wait)"
charge_cut_at 23 "Payment status: PROCESSING"
still 01-waiting-for-stripe 5
wait_log "Payment failed" 150 >/dev/null; still 02-checking-with-stripe-after-failure 3
wait_log "Charge result" 40 >/dev/null; snap 03-not-sure
ui tap "Check again"; snap 04-not-sure-checking-again 2
wait_log "Check again:" 20 >/dev/null; sleep 1
ui tap "New payment"; snap 05-banner-checking-previous-payment 2
wait_log "Previous PaymentIntent" 20 >/dev/null; snap 06-banner-previous-payment-still-not-known
amount 15; ui tap "Charge £15.00"; still 07-checking-previous-payment-before-charging 2
# Started offline, this charge hangs until the internet is back, then goes through.
net_on; wait_log "Charge result" 120 >/dev/null; snap 18-payment-successful
ui tap "New payment"; sleep 1

# --- S2: restart with no answer, then the banner says it went through -------------------------------------------------
log "S2 restart offline"
charge_cut_at 31 "Payment status: PROCESSING"
sleep 4; app_kill; app_start; still 08-checking-last-payment-on-start 3
wait_log "App start:" 30 >/dev/null; snap 09-not-sure-after-restart
net_on; sleep 1; ui tap "New payment"; wait_log "Previous PaymentIntent" 20 >/dev/null
snap 10-banner-previous-payment-went-through
connect_reader

# --- S3: restart before the card was sent; banner says it didn't go through -------------------------------------------
log "S3 restart, not taken"
charge_cut_at 17 "Processing PaymentIntent"
restart
net_on; sleep 1; ui tap "New payment"; wait_log "Previous PaymentIntent" 20 >/dev/null
snap 11-banner-previous-payment-didnt-go-through
connect_reader

# --- S4: our server refusing after a restart; retry finds the customer already paid -----------------------------------
log "S4 server refusing"
charge_cut_at 27 "Payment status: PROCESSING"
restart eval 'net_on; backend_mode refuse'
snap 12-not-sure-server-not-working
adb shell input keyevent KEYCODE_BACK; sleep 1.5
ui tap "Reader not connected. Tap here"; snap 13-reader-screen-server-not-working 2
backend_mode real; ui tap "Connect"; wait_log "Connected:" 40 >/dev/null
adb shell input keyevent KEYCODE_BACK; sleep 1.5
net_off; ui tap "Charge £27.00"; still 14-checking-last-attempt-before-retry 2.5
wait_log "Charge result" 30 >/dev/null; net_on; sleep 1
ui tap "Retry payment"; sleep 1.5; tap_wait "Charge £27.00" "Charge result" # online: the answer comes at once
snap 15-customer-already-paid
ui tap "New payment"; sleep 1

# --- S5/S6: restart with the internet working ------------------------------------------------------------------------
log "S5/S6 restart online"
charge_cut_at 31 "Payment status: PROCESSING"
restart net_on; snap 16-payment-successful-after-restart
ui tap "New payment"; ui wait "Reader connected" 40 >/dev/null; sleep 1
charge_cut_at 17 "Processing PaymentIntent"
restart net_on; snap 17-didnt-go-through-after-restart
ui tap "New payment"; ui wait "Reader connected" 40 >/dev/null; sleep 1

# --- S7: in-session failures -----------------------------------------------------------------------------------------
log "S7 declined, offline retry, cancelled"
card "Declined"
amount 9; ui tap "Charge £9.00"; wait_log "Charge result" 30 >/dev/null; snap 20-card-declined
ui tap "Retry payment"; sleep 1; net_off; ui tap "Charge £9.00"; wait_log "Charge result" 30 >/dev/null
snap 21-didnt-go-through-couldnt-reach-stripe
net_on; ui tap "New payment"; sleep 1
card "Approved (Visa)"
amount 8; ui tap "Charge £8.00"; ui tap "Cancel"; wait_log "Charge result" 30 >/dev/null
snap 22-payment-cancelled
ui tap "New payment"; sleep 1

# --- S8: retry with a different amount while Stripe can't be reached ------------------------------------------------
log "S8 declined, retry at a new amount offline"
card "Declined"
amount 31; ui tap "Charge £31.00"; wait_log "Charge result" 30 >/dev/null; sleep 1
ui tap "Retry payment"; sleep 1.5; ui tap "Clear"; sleep 0.5; amount 30
net_off; ui tap "Charge £30.00"; wait_log "Charge result" 30 >/dev/null
snap 29-didnt-go-through-retry-new-amount-couldnt-reach-stripe
net_on; ui tap "New payment"; sleep 1
card "Approved (Visa)"

log "done: $(ls "$OUT"/*.png | wc -l) shots"
