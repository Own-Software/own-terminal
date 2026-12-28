# Decisions and deviations from PLAN.md

Newest first. Each entry: what, why, and where it differs from the plan.

## 2026-12-28: Live is private; static token and budget kill switch retired

- **What.** Live now works like test: only enrolled phones get in, `allUsers` and `API_TOKEN` are gone from the service,
  and the token's secret is deleted. The deployed `budget-killswitch` function, its Pub/Sub topic, service account and
  custom role were removed on 2026-12-17; the £1 budget only sends emails.
- **Why.** The static token and the kill switch protected a public service. Google now refuses strangers before a
  request reaches the container, and doesn't bill refused requests. A key per phone can also be revoked on its own.
- **Residual risk.** Spend from an enrolled phone, or from any other cause, only triggers an email. The emergency stop
  is `infra/mode.sh close test|live`; each service is capped at 2 instances.
- **Code.** The backend no longer knows `API_TOKEN` (a leftover one in the environment is ignored) and requires
  `AUTH_AUDIENCE` and `ALLOWED_INVOKERS` at startup. `infra/budget-killswitch` and `mode.sh open --public` are removed.

## 2026-11-24: The app signs in with its device key; `BACKEND_API_TOKEN` removed

- **No shared secret in the app any more.** `BackendClient` asks `IdTokenProvider` for the Google ID token and sends it
  in both `Authorization` (the backend's check) and `X-Serverless-Authorization` (Cloud Run's). On a 401 it drops the
  token and tries **once** more with a new one; a second 401 is final. A 403 (service closed, kill switch) is never
  retried: a new token can't change it. The `/health` warm-up at app start sends the token too (the service is private
  now), so the token is ready before the reader asks for a connection token. `serverAnswered` stays.
- **Messages** (owner-approved wording; no phone id on screen), chosen by `TokenProblem`:
  Google refuses the key (STS `invalid_grant`/`invalid_target`, `generateIdToken` 403 while an enrolment spreads), a
  `SOFTWARE`-only phone, a build without `auth.*`, **or a 401 from our backend after the retry** → "This phone isn't set
  up for payments yet. Ask the person who set up the app." (the backend doesn't accept this phone's sign-in: something
  to set up, not to call about the server). Clock > 4 min off → "The phone's date or time is wrong. Turn on automatic
  date and time." 403, other HTTP errors, Google 5xx and Keystore errors → the existing "Our payment server isn't
  working (the internet is fine). Call for help." No answer → the existing "Can't reach the payment server…". The same
  causes give the hint on a not-sure result when the check couldn't reach Stripe because of sign-in.
- **Recovery needs nothing:** failed fetches aren't cached, and the app retries connecting whenever it comes back on
  screen or on Connect. Measured on a test phone: the first try after `enrol` (60 s) still got `generateIdToken` 403
  ("isn't set up"); the next, 85 s after `enrol`, connected and the app moved to the charge screen by itself.
- **A charge is never interrupted:** connection tokens are only fetched when the SDK connects; the ViewModel never
  changes screen while charging (tests for each auth state).
- **`AUTH_AUDIENCE` BuildConfig field.** The backend only accepts an `https://` audience, so a
  debug build pointed at the laptop (`backend.url=http://127.0.0.1:8080`) still asks for tokens for the **test service
  URL** (`auth.audience`), and the local backend checks that audience (the device-test skill's `run_backend.sh` sets
  `AUTH_AUDIENCE`/`ALLOWED_INVOKERS` from `auth.audience`/`auth.invokerSa` when `backend/.env` doesn't). Release builds:
  the audience is always the backend URL.
- **Build checks.** Release: provider canonical name well formed, `-live-devices` and an invoker containing `-live-`
  exactly for live builds, issuer `https://`. Debug: refuses any live pool, invoker or URL; builds without `auth.*`
  (the app then says it isn't set up).
- **Event log:** JWTs (`eyJ…`) become `<jwt>`, Google access tokens (`ya29.…`) `<token>`. Auth lines (tag `Auth`) hold
  the time a renewal took or the refusal's step, HTTP status and Google error code. The SDK asks for a connection token
  up to ~3 times per connect attempt, so an unenrolled phone logs a few refusals per attempt (each ~100 ms), and none
  while it sits on the reader screen.
- **`backend_mode cloud` uses a laptop relay** (`cloud_relay.py`, :8083 → the test service, headers unchanged) instead
  of rebuilding the debug app with the test URL: switching stays instant like the other modes, and saved attempts
  (tied to the backend URL) are kept. The phone's own TLS to the Cloud Run URL is covered by release builds.
- **Clearing the app's storage deletes its key** (checked on an Android 10 test phone):
  `pm clear` gave a new kid. So `capture_screens.sh` no longer uses `pm clear` (it would un-enrol the phone and leave a
  dead key in one of the 8 slots); it deletes the app's data with `run-as`, which keeps the key.
- **Android 10 test phone (no StrongBox):** the key falls back to the TEE and `isInsideSecureHardware` reports it as
  `TEE`; the enrol file reads over adb without root. Enrolled in test.
- **Verified on that phone, debug build** (test mode): unenrolled -> "isn't set up"; `enrol test --debug`; local backend
  (`adb reverse`) -> connected, backend principal `invoker:ownterminal-test-invoker`; test service (`open test`, relay) ->
  connected, one 1.00 GBP simulated charge (succeeded, the only PaymentIntent); `close test`. Event log: no `eyJ`,
  `ya29`, `gserviceaccount` or `@`. Not covered here: a renewal after ~55 min idle and the R8 release build
  (`android/release.sh test`, keystore password typed by the owner).

## 2026-11-24: Phone device key and ID-token provider

- **New `auth/` package:** `DeviceKey` (EC P-256 in the Android Keystore, StrongBox when the phone declares it, else
  the TEE; a SOFTWARE key is refused as `PhoneNotSupported`), `DeviceJwt` (ES256, `iat` now−30 s, `exp` now+300 s,
  `aud` = the provider's canonical name), `GoogleTokenClient` (STS → `generateIdToken`, `HttpURLConnection` +
  `org.json`, no Play services) and `IdTokenProvider` (memory only, single-flight, refreshed with < 5 min left,
  `invalidate()`). The `BackendClient` was switched over to it in the next entry.
- **kid and enrol file mirror `infra/jwks.py` exactly**; `DeviceKeyTest` pins vectors computed with `jwks.py`. Model
  and app version are made printable ASCII (1–64 chars) first, since `jwks.py` refuses anything else.
- **Error mapping:** STS 400 `invalid_grant`/`invalid_target`, STS 401/403 and `generateIdToken` 403 → `NotEnrolled`.
  Other STS 400s (e.g. `invalid_request`, which would be our bug) → `GoogleError`, not `NotEnrolled`. Any 4xx while the phone's clock is > 4 min from Google's `Date` header → `ClockWrong` (an expired JWT also
  gets `invalid_grant`). Messages carry step, HTTP code and Google's error code only.
- **`BuildConfig.AUTH_TARGET`** (`debug`, or the release target) it names the key
  alias (`ownterminal-device-<target>`) and the enrol file. The key and enrol file are made at app start in every build
  (cheap: ~150 ms with StrongBox); only debug builds log `Device key: <level>, kid=<kid>`.
- **Below Android 12** the Keystore only says "secure hardware", reported as TEE (StrongBox can't be told apart).
- `GoogleTokenClientTest` runs under Robolectric because plain unit tests get a stubbed `org.json`.
- **Verified on an Android 17 test phone, debug build:** `STRONGBOX`; the key survives restarts (same kid, file not
  rewritten). `adb exec-out cat /sdcard/Android/data/uk.ownterminal.app.debug/files/enrol/debug.jwk.json` reads the file
  without root, and `jwks.py enrol-file ... debug` accepts it. Not enrolled at that point.

## 2026-11-24: Failure screens always show the amount

- **"Card declined" and "Payment didn't go through" now show the amount** as the first line under the title, like
  "Payment cancelled" and "Not sure…" already did (before, "didn't go through" showed it only for a payment from before
  a restart). Why: after a not-sure attempt, a retry at a different amount could end in a "Payment didn't go through"
  that was about the first attempt but showed no amount, so it read as if the retry had failed. The amount shown is always the
  one of the payment the result is about (after "Check again", the attempt that was checked), not the one in the form.
  Screens 20 and 21 changed.
- **No reference when a retry at a different amount stops before it starts** . E.g. declined at one amount, Retry changed
  to a lower one, no internet: the app can't check the first attempt with Stripe, so it stops and shows "didn't go
  through" with the new amount. The first attempt's reference would point at a different payment, and no payment
  for the new amount exists yet, so none is shown. A retry at the same amount keeps it (that attempt is the one the retry reuses). New screen 29.

## 2026-11-24: Backend verifies Google ID tokens

- **The backend checks the ID token itself**, not only Cloud Run. Library: `com.google.auth:google-auth-library-oauth2-http`
  **1.58.0**, pinned exactly. Maven Central's latest on 2026-11-24 was 1.58.0 (published 2026-11-13); the `TokenVerifier` API
  was checked with `javap`.
- **What `TokenVerifier` does and doesn't do** (read from the 1.58.0 bytecode): exact `aud` and `iss` match, `exp`
  (no clock-skew allowance), alg RS256 or ES256, signature against Google's certs, cached 1 h per verifier instance.
  It **skips the `exp` check when `exp` is missing**, so `GoogleIdTokenAuth` refuses that itself (`no-exp`). It reports
  every failure with one exception type, so reason codes come from the message text. A test pins that mapping, so a
  library bump that rewords a message fails the tests. Malformed tokens can escape as plain
  `IllegalArgumentException`; they are caught and logged as `malformed`.
- **Issuer:** only `https://accounts.google.com`, the form measured on a real `generateIdToken` token. The
  bare `accounts.google.com` form is refused, so there is no second verifier.
- **`email_verified`** must be `true`, as a boolean or the string `"true"`. Allowed invokers must be
  `…gserviceaccount.com` addresses, so a person's account can't be allow-listed by mistake. Config errors name the
  entry's position, never the address.
- **One rejection line per request.** Both bearer providers read `Authorization`. The ID-token provider quietly skips
  a token that isn't JWT-shaped while the legacy token is configured, and the legacy provider quietly skips
  JWT-shaped tokens. So an old-app request doesn't also log a spurious ID-token failure.
- **Principals:** `invoker:<sa-name>` (the email's part before `@`) and `legacy` (was `app`). Each has its own
  30/min bucket, so during the migration the total is 60/min. The request log line shows the principal, never the
  email.
- **Verified on the test service**, with a throwaway laptop key.
  It was revoked and deleted afterwards. Results: no token → 403 from Google; ID token in
  `Authorization` + XSA → 200; ID token in XSA + legacy in `Authorization` → 200; ID token in XSA + a wrong-audience ID
  token in `Authorization` → 401 from the backend (`reason=aud`); ID token in XSA + junk → 401 (`reason=mismatch`).
  Also: an ID token in `Authorization` alone → 200 (Cloud Run kept its signature, risk R3 not seen), and in XSA alone
  → 401 from the backend. The container logs held no token, no `eyJ` and no email.

## 2026-11-24: Failed auth no longer drains the rate limit

- **The API rate limit now sits inside `authenticate`**, keyed per principal
  (`requestKey { it.principal<UserIdPrincipal>()?.name ?: "anonymous" }`, as the Ktor 3.6.1 rate-limit docs say).
  Before, it wrapped `authenticate`, so a stranger sending junk tokens used up the app's 30/min bucket and the phone
  got 429s. Now a wrong or missing token gets 401 and never touches a bucket. This replaces the 2026-11-17 note
  "unauthenticated attempts count against the same bucket".
- Still 30 authenticated calls per minute (`RATE_LIMIT_PER_MINUTE`); the 31st gets 429 with `Retry-After`. There is
  one principal today ("app"), so in practice it is still one bucket. `/health` keeps its global public bucket (120/min).
- Junk requests are now limited only by Cloud Run (max 2 instances) and the £1 budget kill switch, until
  Workload Identity Federation makes Google refuse strangers before they reach the container.

## 2026-11-24: Screenshots of every screen: Roborazzi tests and a device script

- **Two harnesses, same screen numbers and names.** `ScreensTest` (Robolectric 4.18.1 + Roborazzi 1.79.0) draws every
  screen on the JVM at a typical phone size (412x915 dp) from fixed data; the images in `android/app/src/test/screenshots/` change
  only when the UI does, and `verifyRoborazziDebug` fails on any unintended change. It also draws states the simulated
  reader can't produce (26, 27). `capture_screens.sh` (device-test skill) reproduces the same screens on the phone as
  real-world evidence, which can be kept in a separate repo where each file's history shows how that screen
  evolved. Chosen over a Storybook-style catalogue (Showkase), which browses components but doesn't diff images.
- Tests render on SDK 35: Robolectric needs JDK 21 for SDK 36 and the build uses a JDK 17 toolchain.
- **Secondary buttons' text 24 sp regular** (was Material's 16 sp default on result screens; owner: "way too small"),
  next to the primary's 26 sp semi-bold: nearly as big, but plainly not the main action.

## 2026-11-24: Server-side hint, and reacting to Bluetooth/Location switched from quick settings

- **"Our payment server isn't working (the internet is fine). Call for help."** when the last connection-token request
  reached our backend but got an HTTP error (`BackendException.serverAnswered`), e.g. the budget kill switch's 403. Shown
  on the not-sure screen (`UnknownCause.SERVER_PROBLEM`) and on the reader screen. Before, both said "check the
  internet", sending the user after the wrong problem. A server that can't be reached at all still gets the internet
  hint (the phone can't tell the two apart). Only token requests involve our backend; during a payment the SDK talks
  to Stripe directly, so this hint can only appear where the backend can be the cause.
- **Bluetooth/Location changes are noticed while the app is open:** a `BroadcastReceiver` for
  `BluetoothAdapter.ACTION_STATE_CHANGED` and `LocationManager.MODE_CHANGED_ACTION`, registered only while the app is on
  screen (`onStart`/`onStop`), runs the same readiness check as returning to the app (which reconnects the reader).
  Before, switching Bluetooth on from quick settings (which doesn't pause the app) left "Bluetooth is off" showing.
  Android delivers these broadcasts itself; nothing is polled.

## 2026-11-24: "Retry payment" vs "New payment"; the last payment is shown after a restart

- **Problem (owner):** after "Not sure", the only way on was **Back**, which kept the amount; the app then decided
  reuse-or-new from the amount and email alone. If the old payment had gone through and the *next* customer happened
  to pay the same amount, Charge showed a green ✓ "The last payment went through … this customer has paid" and
  charged nothing: easy to read as the new customer having paid.
- **Now the user says which it is.** Every failure screen offers **Retry payment** (same customer, form kept) and
  **New payment** (next customer, form cleared); "Not sure" also has **Check again**. The phone's back gesture means
  Retry payment where offered. Retry payment works as before: Stripe is asked first; the same PaymentIntent is reused if
  no money was taken (Stripe's guidance: reuse after a decline, so a sale's attempts stay together); if it went through
  the screen says **"This customer has already paid"**. Only Retry payment is ever blocked by an unknown result.
- **New payment never blocks.** The old attempt is marked `ABANDONED` and settled in the background: cancelled if
  Stripe says no money was taken, forgotten otherwise (logged). After "Not sure" a banner on the charge screen says what
  became of the previous payment (checking / went through ✓ / didn't go through / still not known).
- **No "I've checked the Stripe app" override** (considered and dropped with the owner): when Stripe can't be reached,
  no new payment can be taken either, so the override would only make the phone agree with the Dashboard.
- **After a restart** (owner's design): an attempt saved as `IN_DOUBT` (killed mid-payment, while checking, or on "Not
  sure") is checked with Stripe before anything else and shown on the usual result screen with "Payment from HH:MM,
  before the app was closed." It is never reused: if no money was taken it is cancelled and the only button is New
  payment. Known declines and abandoned attempts are settled quietly. The saved record now holds the state and start
  time (`AttemptState`, `startedAt`; records without a state are treated as `IN_DOUBT`).
- **Checking needs no reader:** the start-up check runs once the permissions are granted, before/without connecting.
  Verified on a test phone with Bluetooth off. Stripe's docs state no reader requirement for `retrievePaymentIntent` or
  `cancelPaymentIntent` (only for collecting a card). All calls still go phone → Stripe through the SDK; the backend
  only issues connection tokens.
- **Hints match the cause:** "Couldn't reach Stripe. Check the internet connection." (no answer) vs "Stripe is still
  processing this payment. Wait a minute." (an unsettled status).
- **No scrolling (owner):** result-screen buttons are pinned to the bottom and the texts kept short, so every screen
  fits a 915 dp tall phone without scrolling; the text area can still scroll as a fallback on smaller screens
  or larger font sizes.

## 2026-11-24: "Waiting for Stripe…" while the SDK waits for Stripe's answer

- **Found on a test phone (2026-11-23):** with the internet cut just after the card was sent, the SDK waits **90 s** before
  failing with `STRIPE_API_CONNECTION_ERROR`; only then does the app's 20 s check start. Meanwhile the phone showed
  the reader's last message ("Remove the card.") with Cancel enabled, which can't stop a payment that has been sent.
- **Now:** when the SDK reports `PaymentStatus.PROCESSING` during `processPaymentIntent` (`TerminalListener
  .onPaymentStatusChange`; Stripe's API reference, read 2026-11-24: "Terminal is processing a PaymentIntent"), the phone
  shows **"Waiting for Stripe…"** with "Keep this screen open … this phone will show the real result" and hides Cancel.
  A reader message that arrives during the wait (e.g. "Remove the card.") is shown under it as "Card reader: …"; the
  ones from before are dropped as stale. If the reader asks for the card again (`WAITING_FOR_INPUT`), Cancel returns.
  The logic is in `ChargeProgress` (no SDK types, unit-tested).
- **Only the screen changed** (the part the owner approved). The SDK's own 90 s wait is not cut short (the proposed
  app-side watchdog was not taken up), so the customer can still wait ~110 s in the worst case, but now sees why.

## 2026-11-23: Stripe, not the reader, decides uncertain results

- **Why:** the reader can report a failure while Stripe records the payment as succeeded (for example when the
  phone's internet drops for a few seconds right after the card was sent), and a single check can get no answer. So
  the app always checks Stripe before showing a result, and keeps asking for a short while.
- **Every failure is checked with Stripe** except two that prove nothing was sent: the card was never read
  (`CARD_READ_TIMED_OUT`, `CARD_INSERT_NOT_READ`, `CARD_SWIPE_NOT_READ`), and Stripe's own decline that came back with
  the PaymentIntent (`DECLINED_BY_STRIPE_API` + `requires_payment_method`). Before, `DECLINED_BY_READER` and
  `CARD_REMOVED` were shown as "No money was taken" without asking Stripe; a chip card can be removed or decline after
  Stripe has approved the payment. These two are answered at once, without asking Stripe and without the 20 s wait (fixed
  after review: until then a never-read card was still checked, keeping the user waiting up to 20 s offline).
- **The check is retried, for 20 seconds at most** (owner's limit, so the customer isn't kept waiting): one question
  every 5 s (at 0, 5, 10, 15 s; a question that hangs is dropped after 5 s) while the phone shows "Checking with
  Stripe…" and hides Cancel. Before, it was one try. `PROCESSING`/`REQUIRES_CAPTURE` count as "ask again".
- **After 20 s the app stops asking by itself** and shows "Not sure if the payment went through" with "Check the
  Stripe app…". No automatic re-checks after that (owner's choice). A **Check again** button (`CardReader.recheck`)
  asks once more for up to 10 s; it never charges anything, it only retrieves the kept PaymentIntent.
- **Every retry checks the last attempt first**, also within the same run of the app (before, only after a restart).
  If it went through, the app shows "The last payment went through" and charges nothing new.
- Uses the SDK's `retrievePaymentIntent` (client secret), not a backend endpoint: if the phone can't reach Stripe,
  it can't reach the backend either. Stripe's docs (collect-card-payment, Android, read 2026-11-23) say a `null`
  PaymentIntent after a failure means "unknown status" and to retry the same PaymentIntent, never create a new one;
  the app already keeps and reuses it.

## 2026-11-17: Live mode (separate service, release targets)

- **Live mode is optional and needs the owner's explicit approval.** Success and the successful retry on the same
  PaymentIntent can only be proven with a real card in live mode; the decline rows (`.05`, `.01`) need Stripe's
  physical test card in test mode and are otherwise covered by unit tests and the simulated reader.
- **`ownterminal-backend-live`** is separate from the test service: own service account, own secrets (`ownterminal-live-*`,
  piped from the gitignored `backend/.env.live`), own `API_TOKEN`, `ALLOW_LIVE_KEYS=true`. A test token must get 401 from
  the live service and vice versa. With both services the project has exactly the 6 free active secret versions.
- **Release builds choose a target:** `android/release.sh test|live` (default test). A live build must use the
  `ownterminal-backend-live` URL and a test build must not; versionName ends in `-live`/`-test`.
- **Saved attempts are tied to the backend URL.** Installing a live build over a test build would keep a saved
  test-mode PaymentIntent, which live Stripe can't find, so every live charge would say "Couldn't check the last
  payment attempt". A record from another backend is therefore discarded.
- A restricted live key can't read account settings (`/v1/account`), so the public business details needed for live
  receipts are confirmed by the owner in the Dashboard, not by API.

## 2026-11-17: Phase 5 (deploy, test mode)

- **Cloud Run passed the hosting check** (pricing pages read 2026-11-17): London (`europe-west2`) is a Tier 2 region, but the
  free tier is a spending discount applied there too; expected cost £0. The home-server fallback was not needed.
- **Budget kill switch (owner's choice).** A £1/month budget on the project publishes to Pub/Sub; the `budget-killswitch`
  function removes `allUsers` from every `ownterminal-backend-*` service once actual spend reaches £1. Requests refused by IAM
  are not billed and nothing is deleted. Google's sample disables project billing instead; not used, because that can
  lose resources. Billing data lags by hours, so this caps spend shortly *after* £1, not exactly at it. Tested with a
  fake notification (403 within 20 s, then restored).
- **Images are built with Cloud Build** (Docker isn't available on the development machine) by a dedicated `ownterminal-builder` service account:
  the organisation gives default service accounts no roles. Source uploads go to a private London bucket, deleted after
  7 days. The function build needed `serviceusage.serviceUsageConsumer` on the Cloud Functions service agent.
- **The test service has its own new `API_TOKEN`**, not the laptop's dev token. Secrets are stored in London only.
- **`STRIPE_LOCATION_ID` stays in Secret Manager** as PLAN.md says. With the live service that is exactly the
  6 free secret versions, so old versions must be *destroyed* (not just disabled) when rotating.
- **Pending PaymentIntent is persisted** (`PendingStore`, app-private SharedPreferences, backups off), including its client
  secret, which is needed to retrieve it after a restart. A saved attempt that turns out to have succeeded is shown as
  "An earlier payment went through" (new `ChargeOutcome.EarlierPaymentWentThrough`) and nothing new is charged.
- **The keystore password is never stored** (owner's choice). `android/release.sh` asks for it and passes it to one
  non-daemon Gradle run (Kotlin compiler in-process) through `OWN_TERMINAL_KEYSTORE_PASSWORD`; plain `gradlew assembleRelease`
  refuses to build. Checked: the password does not end up in build outputs or in any process left running.
- **Release unit tests run on the debug variant** (`testDebugUnitTest`): AGP 9 creates unit-test tasks for debug only.

## 2026-11-17: Phase 4 (real WisePad 3)

- **Test phone is an Android 13 / API 33 phone**, not the phone used in Phase 3. This answers PLAN.md's open question. Android 13 is well above the SDK minimum (API 26) and
  uses the Android 12+ `BLUETOOTH_SCAN`/`BLUETOOTH_CONNECT` permissions the app already requests.
- **`CANCELED` is not trusted on its own.** On a real reader the SDK reports `CANCELED` when the Bluetooth link drops
  mid-payment, not only when the app cancels. The app treats it as a cancel only if Cancel was tapped (the reader's own
  button gives `CANCELED_BY_READER`); otherwise it checks the PaymentIntent with Stripe and keeps it for the retry.
- **Reader power-off mid-payment can't be done on the WisePad 3**: its power button is ignored while it waits for a
  card. Phone Bluetooth off mid-payment (row 5a) is used instead to test losing the reader mid-payment.
- **No physical insufficient-funds test.** Stripe's physical test card has no amount ending for `insufficient_funds`
  (only `.01` call_issuer, `.05` generic_decline, `.55` incorrect_pin, `.65` withdrawal_count_limit_exceeded, `.75`
  pin_try_exceeded). The matrix row uses `.01` instead; the insufficient-funds message is covered by unit tests and the
  simulated reader.

## 2026-11-17: Before Phase 4 (owner requests)

- **The app opens on the Reader screen** when the phone isn't ready (permissions, Bluetooth, Location) or the reader
  isn't connected, instead of relying on the red status bar on the Charge screen. Once the reader connects, the app
  moves to the Charge screen by itself, unless the user has navigated manually in the meantime. A disconnect later
  in the session still only shows the red bar; it doesn't take the user away from what they're doing.
- **During a required reader update** the app switches to the Reader screen, hides "Back to payment" and ignores the
  Back button. The SDK's update `Cancelable` is never used. Swiping the app away can't be prevented; the screen says
  not to close the app and stays awake.
- **The receipt email is added to the PaymentIntent description** ("Card payment – jane@example.com") so it is
  visible in the Dashboard's payment list. The owner approved this. Without an email, the description is unchanged.

## 2026-11-17: Stripe Terminal Android SDK 6.0.0

- **SDK version:** `com.stripe:stripeterminal:6.0.0` (released 2026-10-07, latest stable). APIs were checked against the
  6.0.0 changelog, the official docs pages (which describe 6.0.0), and the class signatures in the published AAR.
- **No `/capture` endpoint.** In 6.0.0, `PaymentIntentParameters.Builder` defaults `captureMethod` to
  `CaptureMethod.AutomaticAsync` (5.x defaulted to `Manual`). The app sets `AutomaticAsync` explicitly anyway, so a
  successful `processPaymentIntent` means the payment is complete and no server-side capture is needed. PLAN.md
  made `/capture` conditional on this; it is therefore omitted.
- **`processPaymentIntent`** (collect and confirm in one call, added in 5.0) is used instead of separate
  `collectPaymentMethod` + `confirmPaymentIntent`.
- **Terminal initialisation is lazy, not in `Application.onCreate`.** `TerminalApplicationDelegate.onCreate` is
  called in `Application`, but `Terminal.init` runs only after the location permission is granted, because the
  docs require location permission *before* init. PLAN.md said "SDK initialisation in Application".
- **Permissions:** the docs list `ACCESS_FINE_LOCATION` with no version cap; the SDK's own manifest caps it at API 30.
  The app manifest removes that cap and requests fine location, plus `BLUETOOTH_SCAN`/`BLUETOOTH_CONNECT` on Android 12+.
- **Retries reuse the same PaymentIntent.** The docs warn that creating a new PaymentIntent after a timeout or unknown
  result can cause duplicate authorisations. The app keeps the pending PaymentIntent and retries it.
- **Android versions:** `minSdk 26` (SDK minimum), `compileSdk 37` (current AndroidX libraries require it; the SDK needs at
  least 35), `targetSdk 36`. AGP 9.5.1 with built-in Kotlin, Kotlin compiler pinned to 2.3.21 (the SDK's Kotlin version),
  Gradle 9.9.1.

## 2026-11-17: Backend

- **Stripe API version pinning:** stripe-java pins the API version per release; `stripe-java 34.1.0` uses
  `2026-10-28.endive`. The library version is pinned exactly and a unit test asserts `Stripe.API_VERSION`, so a bump
  is always deliberate.
- **Rate limiting is global, not per IP.** It is a single-user app, and a global bucket can't be bypassed by spoofing
  `X-Forwarded-For`. 30 authenticated calls per minute by default (`RATE_LIMIT_PER_MINUTE`), and unauthenticated
  attempts count against the same bucket.
- **Live keys are refused** at startup unless `ALLOW_LIVE_KEYS=true` is set (live mode, owner approval only).
- **Optional `STRIPE_LOCATION_ID`** scopes connection tokens to one Terminal Location.
- **Auth:** a static bearer token compared in constant time. This is deliberately light for a single-user app. Stronger
  options for later: per-device tokens issued at enrolment and revocable server-side, Firebase Auth / Google
  Sign-In with an allow-list, or mTLS or private-network-only exposure.

## 2026-11-17: Found during first on-phone run (an Android 17 phone)

- **Only WisePad 3 readers are used.** Simulated Bluetooth discovery returns four simulated readers (Chipper 2X, M2,
  U200, WisePad 3); the first one is a Chipper 2X, which Stripe rejects for a GB Location. Discovery now ignores
  everything except `WISEPAD_3`/`WISEPAD_3S`, which also stops the real app from grabbing a neighbour's reader.
- **Reconnect when the app returns to the screen.** With the screen off, Android blocks the app's network, so a
  connection attempt then fails (`Unable to resolve host api.stripe.com`). The app now retries automatically on
  resume whenever the reader is disconnected.
