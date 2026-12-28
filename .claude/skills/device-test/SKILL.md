---
name: device-test
description: Run manual integration tests of the Own Terminal Android app on a test phone over adb (test mode, simulated WisePad 3), cut the app's internet or swap the backend to reproduce failures, and capture screenshots or screen recordings as evidence. Use when asked to test on the phone/device, reproduce a payment scenario, record a video, or screenshot app screens.
---

# Device tests on a test phone

Drives the **debug** app (`uk.ownterminal.app.debug`, test mode, simulated reader) on a phone connected over adb (USB or
Wireless debugging), against the local test backend or the deployed **test** service. Helpers live in `scripts/`;
source `scripts/device.sh` in **every** Bash call (shell state doesn't persist).

Test phones: any Android phone (API 26+) with USB debugging or Wireless debugging. With more than one attached,
choose with `export ANDROID_SERIAL=<serial>` in each call, or once with `dt_use <serial>`; `dt_check` prints the model:
check it before every phone step. To keep device tests off a phone that is in real use, set
`DT_FORBIDDEN_MODELS="MODEL_GLOB ..."` (shell patterns matched against `ro.product.model`; `dt_check` then refuses
those models).

## Hard rules

- **Test mode only.** `run_backend.sh` and `stripe_pis.sh` refuse anything but a test key; `cloud_relay.py` only
  relays to a test Cloud Run URL. Never test on a phone in real use (list its model in `DT_FORBIDDEN_MODELS`; `dt_check`
  refuses it) or with the live app. Never enrol a phone for live from here.
- Change the phone's settings only through the helpers, and always finish with `dt_teardown` + TaskStop on the backends,
  even after a failure. Report what was changed and restored.
- Check every payment's real outcome with Stripe afterwards (`scripts/stripe_pis.sh "<start time>"`): one
  PaymentIntent per sale, statuses as the screens claimed.

## Screenshots of every screen (two harnesses)

- **On the development machine, no phone:** `cd android && ./gradlew :app:verifyRoborazziDebug` checks every screen against
  `android/app/src/test/screenshots/` (`ScreensTest.kt`, Robolectric + Roborazzi, a fixed phone size, fixed data).
  After an intended UI change: `recordRoborazziDebug` and commit the changed images with the change;
  `compareRoborazziDebug` writes `*_compare.png` diffs to `android/app/build/outputs/roborazzi/`.
  `android/screens_diff.sh [BASE]` shows old | diff | new for every screen changed since BASE (default HEAD; e.g.
  HEAD~1 for the last commit) as an HTML report, and puts the goldens back afterwards.
- **On the phone:** `scripts/capture_screens.sh [OUT_DIR]` reproduces screens 01-25 and 29 on the phone unattended (~13 min;
  the phone's debug key must be enrolled, see Setup):
  it starts and stops the backends itself, does setup/teardown, fixes the status bar (demo mode, 12:00, full battery),
  silences heads-up notifications, and lists the PaymentIntents at the end. Run it with `run_in_background`, then
  look at every shot. If you keep a separate screenshots repo, copy the screens a change affects into it under the SAME file
  names and commit them with a message saying the app version, the commit and the date. Don't commit untouched screens:
  reference ids and "Payment from HH:MM" differ on every run.
- Numbers and names are permanent and shared by both harnesses. New
  screens get the next free number, in both `ScreensTest.kt` and `capture_screens.sh` where the phone can produce
  them. 26-28 and 30-31 exist only in `ScreensTest` (the simulated reader can't produce 26-28; 30-31 need an
  unenrolled phone or a wrong clock).

## Setup (manual scenarios)

0. **Phone sign-in.** The app signs in to the backend with its own key (Google ID token; `docs/dev-setup.md` "Phone
   sign-in"). `android/local.properties` needs the four `auth.*` lines, and the phone's debug key must be enrolled in
   the **test** pool once: `dt_enrol` (after the app has started once; `dt_kid` shows the key). It works 70-90 s
   later; until then the app says "This phone isn't set up for payments yet" and recovers by itself when it comes back
   on screen or on Connect. `infra/mode.sh devices test` lists the enrolled keys (max 8). Uninstalling the app or
   `pm clear` **deletes the key** (checked on an Android 10 phone): the phone then needs `dt_enrol` again, and the old key should
   be revoked (`infra/mode.sh revoke test <kid>`) so it doesn't hold a slot.
1. `adb devices` must list the phone. Wireless debugging drops when the phone's Wi-Fi does: if the list is empty, ask
   the phone's holder to turn **Wireless debugging** back on and give the IP:port, then `adb connect IP:PORT`
   (or use a USB phone).
2. Start the servers with the Bash tool's `run_in_background` (stop them with TaskStop at the end):
   - `.claude/skills/device-test/scripts/run_backend.sh` (real test backend on :8081; ready when
     `curl -s localhost:8081/health` answers). It accepts the same ID tokens as the test service: `AUTH_AUDIENCE` and
     `ALLOWED_INVOKERS` from `backend/.env`, else from `auth.audience` / `auth.invokerSa`.
   - `python3 .claude/skills/device-test/scripts/fake403.py` (:8082, answers 403 like Cloud Run after `mode.sh close`)
   - only for `backend_mode cloud`: `python3 .claude/skills/device-test/scripts/cloud_relay.py` (:8083, passes requests
     unchanged to the test service at `auth.audience`). The service must be open: `infra/mode.sh open test` (~1-1.5
     min to take effect), and `infra/mode.sh close test` afterwards.
3. `source .claude/skills/device-test/scripts/device.sh && dt_setup` (sets `reader.simulated=true` in
   `android/local.properties`, installs the debug build, points the phone at :8081, keeps the screen on for 30 min;
   it saves the old values for `dt_teardown`).
4. If `locked` is true: ask the phone's holder to unlock, then `wait_unlocked` (run it in the background
   if it may take long). Nothing can unlock it remotely.
5. `app_start`, then `wait_log "Connected:" 40` (the simulated reader connects in ~8 s). A fresh install also needs its
   permissions (see Gotchas), and Bluetooth and Location on.

## Helpers (`device.sh`)

| Helper | What it does |
|---|---|
| `ui dump` / `ui tap TEXT` / `ui wait TEXT [s]` / `ui scroll` | Read, tap and wait for on-screen text; `scroll` says if any screen part overflows (must say "fits, no scrolling") |
| `amount 12.50` | Types an amount on the keypad |
| `wait_log REGEX [s]` | Waits for a NEW `CardReader` log line; start it before the action (or with `&`) |
| `net_off` / `net_on` | Cuts / restores the app's internet only (silent drop, like a hung connection) |
| `backend_mode real\|cloud\|refuse\|down` | Phone's backend: local real, the deployed test service (via `cloud_relay.py`), 403 to everything, or nothing listening. Switching doesn't reconnect a connected reader: `app_kill; app_start` to make it fetch a new connection token |
| `dt_use SERIAL` / `dt_check` | Choose the phone (remembered) / check it's attached and not a forbidden model, print model and Android version |
| `dt_enrol` / `dt_kid` | Enrol this phone's debug key in the test pool (`infra/mode.sh enrol test --debug`, confirmed for you) / show its kid, key level and model |
| `app_start` / `app_kill` | Launch / force-stop the app (a kill mid-payment leaves the attempt "in doubt") |
| `shot NAME` | Screenshot to `$OUT/NAME.png` |
| `rec_start NAME` / `rec_stop` | Screen recording to `$OUT/NAME.mp4` (max 180 s, Android's limit) |

`$OUT` defaults to `$DT_OUT_DIR/<today>` (`DT_OUT_DIR` defaults to `${TMPDIR:-/tmp}/ownterminal-device-test`; scratch for
ad-hoc shots and videos; set either to keep them elsewhere). Useful log lines: `Payment status: PROCESSING` (card sent),
`Processing PaymentIntent` (before the card is sent), `Payment failed`, `Charge result:`, `App start:`,
`Check again:`, `Previous PaymentIntent`, `Connected:`. Sign-in lines have the tag `Auth` (`ID token: renewed in … ms`,
`ID token: failed after … ms: not enrolled (sts HTTP 400 invalid_grant)`); `wait_log` only sees `CardReader`, whose
`Connection token request failed (NOT_ENROLLED): …` says the same. The event log
(`adb exec-out cat /sdcard/Android/data/uk.ownterminal.app.debug/files/logs/events.log`) must never hold `eyJ`, `ya29` or
an email: check with grep after sign-in tests.

## Recipes (how to reach each state)

- **Money taken, answer lost:** `amount 23; (wait_log "Payment status: PROCESSING" 60 && net_off) & sleep 0.5;
  ui tap "Charge £23.00"; wait`. Keep the internet off: "Waiting for Stripe…" for the SDK's **~90 s**, then
  "Checking with Stripe…" for 20 s, then **Not sure** (`wait_log "Payment failed" 150`, then `wait_log "Charge result" 40`).
  Turn it back on (`net_on`) before Check again / Retry payment / New payment to settle it.
- **No money taken:** the same, but cut on `Processing PaymentIntent` (before the card is sent).
- **Payment left in doubt over a restart** (fast, no 90 s wait): cut on `PROCESSING`, `sleep 4; app_kill`, then
  choose how Stripe looks when the app reopens: `net_on` (answer comes back), keep `net_off` (no answer), or `net_on;
  backend_mode refuse` (our server refusing). `app_start; wait_log "App start:" 40`.
- **Declined card:** on the Reader screen pick the simulated card "Declined" (then back to "Approved (Visa)").
- **Cancelled:** tap `Cancel` immediately after Charge (the simulated reader is fast; retry if it was too late).
- **Bluetooth switched from quick settings:** `adb shell cmd bluetooth_manager disable|enable`. Location:
  `adb shell cmd location set-location-enabled false|true`. Put both back on afterwards.
- **Every screen:** `capture_screens.sh` is the worked example of all the recipes above.
- **Transient screens** ("Checking the last payment…", banner "Checking the previous payment…") last under a second
  online; keep `net_off` to hold them for ~10 s while taking the shot.

## Gotchas

- If the app shows **"Allow access"**, its permissions were reset (seen after wireless debugging was re-enabled):
  `for p in BLUETOOTH_SCAN BLUETOOTH_CONNECT ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION; do adb shell pm grant $PKG android.permission.$p; done`,
  then `app_kill; app_start`.
- **Android 10 phones:** there are no `BLUETOOTH_SCAN`/`BLUETOOTH_CONNECT` permissions (granting them fails
  harmlessly). `svc bluetooth enable` only reached `BLE_ON` on one test phone; `adb shell am start -a
  android.bluetooth.adapter.action.REQUEST_ENABLE` and Allow on the phone turns Bluetooth on. Location:
  `adb shell settings put secure location_mode 3` (0 = off). Note the values first and put them back.
  `svc bluetooth disable` may do nothing there either; the Bluetooth tile in quick settings works (`adb shell cmd
  statusbar expand-settings`, `ui dump` for the tile, `input tap` on it, `cmd statusbar collapse`). **`net_off` doesn't
  work on Android 10** (`cmd connectivity set-chain3-enabled` is unknown, so the app keeps its internet): cut it with
  `adb shell svc wifi disable` / `enable` instead (adb is on USB; `backend_mode` still reaches the development machine over USB, so
  only Google and Stripe become unreachable). Clock: `settings put global auto_time 0`, then Settings → Date and time
  (`am start -a android.settings.DATE_SETTINGS`) → Set time; each `input tap` on the minute below the selected one adds
  a minute. Put `auto_time 1` back; the clock corrects itself within seconds on Wi-Fi.
  The simulated reader stays connected when the phone's Bluetooth goes off, so it can't be used to force a reconnect.
- `rec_start` runs `screenrecord` as a background job: a bare `wait` (e.g. after `wait_log … &`) in the same call
  then waits for the recording's 180 s limit too. Use `wait $!` for the `wait_log` job.
- Screen recordings start on whatever is showing (often the launcher): start them with the
  app already on screen, or black out the first seconds before keeping them.
- Heads-up notifications from other apps (e.g. a charging alert) can cover the top of a screenshot: check every shot
  (e.g. tile them with `ffmpeg … xstack` and look at the sheet) and retake the spoiled ones.
- With `net_off`, creating a new PaymentIntent hangs (silent drop) rather than failing; it may even succeed once the
  internet is back. Don't wait on `Charge result` for a charge started offline.

- `pkill -f <script name>` kills your own Bash call too (its command line contains the name); stop background tasks
  with TaskStop instead.
- Not reproducible with the simulator: a reader message during "Waiting for Stripe…" ("Card reader: …") and Stripe
  reporting a payment as still processing. Say so rather than faking them on the phone; `ScreensTest` draws them (26, 27).
- Airplane mode turns Wi-Fi off and cuts adb over Wi-Fi (wireless debugging); don't use it unless someone can
  re-enable wireless debugging afterwards.
- The app only rereads Bluetooth/Location/permissions on return to the screen or on the system's change broadcasts.

## Finish

`source …/device.sh && dt_teardown`, TaskStop the servers (and `cloud_relay.py`), `infra/mode.sh close test` if you
opened it, `scripts/stripe_pis.sh "<start>"`, and report: scenarios
with Pass/Fail, PaymentIntent ids and statuses, files in `$OUT`, and what on the phone was changed and restored.
Record results in `docs/test-report.md` when they are part of a change.
