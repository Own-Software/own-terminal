# Development setup

## Toolchain

| Tool | Notes |
|------|-------|
| JDK 17 | Both projects use Gradle toolchains to pick 17 (a newer JDK may be the shell default). |
| Gradle | Always use the wrapper, `./gradlew`. |
| Android SDK | Command-line tools, platform-tools (`adb`), SDK platforms 36 and 37 (packages `platforms;android-36` and `platforms;android-37.0`), build-tools 36.1.0. Accept the licences. Set `ANDROID_HOME` and put `platform-tools` on `PATH`. |

Put the SDK location in `android/local.properties` as `sdk.dir=...` (see `android/local.properties.example`).

The Android emulator is not needed: development uses a real phone with Stripe's simulated reader. (If your dev machine
has no nested virtualisation, e.g. a Linux VM, a real phone is the only option anyway.)

## Connecting the phone over Wi-Fi (wireless debugging)

The phone and the development machine must be on the same Wi-Fi (or use a USB cable and skip this section).

On the phone (one-time):
1. **Settings → About phone** → tap **Build number** 7 times (on Samsung: Settings → About phone → Software information → Build number). Enter your PIN if asked. You'll see "You are now a developer".
2. **Settings → System → Developer options** (Samsung: Settings → Developer options) → turn on **Wireless debugging** → Allow.
3. Tap the words **Wireless debugging** (not the switch) to open it, then **Pair device with pairing code**. The phone shows a 6-digit code and an `IP:port` (the *pairing* port).

On the development machine:
```bash
adb pair <phone-ip>:<pairing-port>     # enter the 6-digit code
adb connect <phone-ip>:<port>          # use the IP:port shown at the top of the Wireless debugging screen (different port!)
adb devices                            # should list the phone as "device"
```
The connect port changes whenever wireless debugging restarts; pairing is only needed once.

## Phone → backend during development: `adb reverse` (chosen)

```bash
cd backend && ./gradlew run            # listens on :8080 on the development machine
adb reverse tcp:8080 tcp:8080          # phone's 127.0.0.1:8080 -> the machine's :8080, through the adb connection
```
The debug app uses `backend.url=http://127.0.0.1:8080`. The debug build permits cleartext to `127.0.0.1` only (see
`app/src/debug/res/xml/network_security_config.xml`); release builds are HTTPS-only.

Why this option: it needs no admin rights, firewall rules or port forwarding, and nothing is exposed to the LAN or the internet. The only
cost is that it works only while `adb` is connected, which is always the case while developing. Re-run `adb reverse`
after every `adb connect`.

Alternatives, if `adb reverse` is ever unsuitable (e.g. testing away from the development machine):
- **A private VPN** (e.g. WireGuard): run the backend on a machine both can reach and set `backend.url` to its HTTPS address.
- `cloudflared tunnel --url http://localhost:8080`: a public URL that changes on every run. The backend's own ID-token
  check is then the only gate.

## Phone sign-in (device key)

The app has no shared secret. Each build has its own key in the phone's Android Keystore (StrongBox or TEE; the debug
app's is separate from a release app's). The app signs a 5-minute JWT with it, swaps it at Google for a Google ID token
of the target's invoker service account (Workload Identity Federation), and sends that token to the backend in
`Authorization` and `X-Serverless-Authorization`. Cloud Run checks the second, the backend the first. The token lives in
memory only and is renewed when less than 5 minutes are left (about once an hour, never on screen). Details and the
infrastructure: `docs/deploy.md` "Switching between test and live".

**Settings** (not secret) in `android/local.properties`. The debug build always uses the **test** pool; the build
refuses live values. Get the project number with `gcloud projects describe <project> --format='value(projectNumber)'`;
names come from `infra/ownterminal.conf`:

```properties
auth.provider=//iam.googleapis.com/projects/<NUMBER>/locations/global/workloadIdentityPools/ownterminal-test-devices/providers/phones
auth.issuer=https://ownterminal-test-devices.invalid
auth.invokerSa=ownterminal-test-invoker@<project>.iam.gserviceaccount.com
auth.audience=<test service URL>     # e.g. https://ownterminal-backend-test-<NUMBER>.europe-west2.run.app
```

`auth.audience` is the URL the ID token is for. It stays the test service's URL while `backend.url` is the development machine:
the local backend then has to check that same audience, so give it `AUTH_AUDIENCE=<test service URL>` and
`ALLOWED_INVOKERS=ownterminal-test-invoker@<project>.iam.gserviceaccount.com` (in `backend/.env`, or let the device-test
skill's `run_backend.sh` take them from `auth.audience` / `auth.invokerSa`). The local backend fetches Google's
public certificates, so the development machine needs internet. Without the `auth.*` lines a debug build still builds, and the app
says "This phone isn't set up for payments yet".

Release builds use `release.auth.*` (test) or `release.live.auth.*` (live) with the same three names (`provider`,
`issuer`, `invokerSa`); their audience is always the release backend URL. The release build refuses a test build with
the live pool or invoker and the other way round.

**Enrol the phone once per app** (after the app has started once, which creates the key and writes its public key
to `/sdcard/Android/data/<package>/files/enrol/<target>.jwk.json`):

```bash
infra/mode.sh enrol test --debug            # debug app; release app: infra/mode.sh enrol test (or live)
infra/mode.sh devices test                  # the phone's kid (e.g. `test-phone-0123456789`) with "yes"
```

It takes 70-90 s to work; until then the app shows "This phone isn't set up for payments yet" and connects by itself
when it is next opened or on Connect. With several phones attached, add `ANDROID_SERIAL=<serial>` in front.
**Uninstalling the app or clearing its storage deletes the key** (checked on Android 10): the phone shows "isn't set
up" again and needs a new `enrol`; revoke the old kid (`infra/mode.sh revoke test <kid>`) so it doesn't hold one of
the 8 slots. `adb install -r` (an update) keeps the key.

## Secrets

- `backend/.env`: from `backend/.env.example`. `chmod 600`.
- `android/local.properties`: from `android/local.properties.example` (no secrets in it any more: the app has no API
  token; the keystore password is never stored).
Both are gitignored. Never paste keys into chat or commit them.

## Investigating an incident: the phone's event log

The app keeps its own event trail on the phone (`uk.ownterminal.app.diag.EventLog`), because logcat only holds a few hours
and is wiped by a restart. Lines look like `2026-11-20 12:14:35.123 +0000 I CardReader: Connected: WISEPAD_3/…`.

It records: app start (version, phone model, Android version), app on screen / in background, phone Bluetooth on/off,
Bluetooth/Location/permission readiness, every connect attempt (reader found or not, Stripe error code, reader serial,
software version, battery), reader disconnect reasons and auto-reconnects, reader battery in 10% steps, reader updates,
and each payment (amount in pence, receipt yes/no, PaymentIntent id, error codes, the final outcome).
Phone sign-in (tag `Auth`): how long each ID-token renewal took, and for a refusal the step, HTTP status and Google's
error code (e.g. `not enrolled (sts HTTP 400 invalid_grant)`).
It never records card details, receipt emails, client secrets, connection tokens, keys, JWTs (`eyJ…`) or Google
tokens (`ya29.…`); anything shaped like one is masked as a second safeguard.

Files: `events.log` (newest) and up to four older `events.N.log`, 512 KB each (about 2.5 MB in all, weeks of use).
They are removed if the app is uninstalled. On Android 10 and later they sit in the app's folder on shared storage, which
other apps can't read; to read them, connect the phone over wireless debugging (above) and run:

```bash
adb pull /sdcard/Android/data/uk.ownterminal.app/files/logs ./phone-logs
```

On Android 8-9 any app with storage permission could read that folder, so there the log stays in the app's private
storage (`adb shell run-as uk.ownterminal.app.debug cat files/logs/events.log` for a debug build; not readable from a
release build).

Also useful, and kept independently by Android: the backend's Cloud Run request log (one `POST /connection_token`
per connect attempt, with the phone model in the user agent) and `adb shell dumpsys batterystats --history`
(app on screen, Bluetooth links opening/closing; reaches back to the last full charge, survives restarts).

## Screenshot tests

`ScreensTest` draws every screen on the JVM at 412x915 dp (Roborazzi + Robolectric) and compares it with the images in
`android/app/src/test/screenshots/`. `./gradlew verifyRoborazziDebug` fails on any unintended change;
`./gradlew recordRoborazziDebug` re-records the images after an intended UI change. No screen may need scrolling.
