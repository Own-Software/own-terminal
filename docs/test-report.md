# Test report: manual tests with a real WisePad 3 and the simulated reader

A record of the manual test scenarios run on real Android phones, with their outcomes. Device identities, reader
serial numbers, PaymentIntent ids, account details and the exact times of the runs have been left out on purpose. Use
the tables as a checklist when you repeat the tests on your own setup.

Common setup:

- Phones: Android 10, 13 and 17 test phones (the Android version is noted where it mattered).
- App: debug build with `reader.simulated=false` (real reader) or `true` (Stripe's simulated reader), Stripe Terminal
  Android SDK 6.0.0. Release builds for the deployed-backend rows.
- Reader: BBPOS WisePad 3.
- Backend: local Ktor over `adb reverse`, or the deployed Cloud Run test service; Stripe test mode (restricted test key).
- Card: Stripe's physical test card. The pence part of the amount picks the outcome (Stripe docs, "Terminal testing"):
  `.00` approved, `.01` `call_issuer`, `.05` `generic_decline`, `.55` `incorrect_pin`, `.65`
  `withdrawal_count_limit_exceeded`, `.75` `pin_try_exceeded`. There is **no insufficient-funds ending** for the
  physical card (see decisions.md).
- Method: a person did the steps on the phone and reader; the tester watched `adb logcat -s CardReader` and checked each
  PaymentIntent's final status with the Stripe API (`GET /v1/payment_intents/{id}`).

## Summary

| Area | Status |
|------|--------|
| First connection + required reader update (progress shown, can't be interrupted) | Pass |
| Opens on Reader screen when not ready / not connected; moves to Charge when connected | Pass |
| Cancel in app (`CANCELED`), cancel on reader (`CANCELED_BY_READER`) | Pass |
| Reader lost mid-payment (Bluetooth off) | Fail, fixed, then Pass |
| Retry after failure reuses the same PaymentIntent | Pass (fixed for the lost-reader case) |
| Phone Bluetooth off at launch | Pass |
| Backend down (mid-session and at launch) | Pass |
| Amount below minimum | Pass |
| Receipt email in description | Pass |
| Success, successful retry | Needs Stripe's physical test card in test mode |
| Decline (`.05`), `call_issuer` (`.01`) | Needs Stripe's physical test card in test mode |
| Reader powered off mid-payment | Not possible on the WisePad 3 (power button ignored while waiting for a card); covered by the Bluetooth-off row |

## Release build against the deployed test backend

- App: signed release APK (R8), physical reader only. Backend: Cloud Run test service (London), test key.

| # | Case | Steps | Expected | Result | Outcome |
|---|------|-------|----------|--------|---------|
| R1 | First open, cold backend | Install, open, reader on | Connects, moves to Charge | Connected in a few seconds; backend was scaled to zero, first request ~2 s including start-up | **Pass** |
| R2/R3 | Cancel in app / on reader | 2.00, Cancel; 2.00, red X | "Payment cancelled", PI cancelled | `CANCELED` (app) and `CANCELED_BY_READER`; each PI `canceled` | **Pass** |
| R4 | Below minimum | 0.29 | Refused in app | "The smallest card payment is 0.30" | **Pass** |
| R5 | Saved attempt survives the app being killed | 4.00, Bluetooth off while waiting; force-stop; Bluetooth on, reopen, 4.00, red X | Same PI reused after restart | "Payment didn't go through... No money was taken"; saved PI found and reused, then cancelled | **Pass** |
| R6 | Saved attempt, different amount | 6.00, Bluetooth off; force-stop; reopen, 5.00, red X | Old PI cancelled, new PI used | Old PI cancelled, new PI processed, then cancelled | **Pass** |
| R8 | Off the home network | Wi-Fi off (mobile data), reopen app, 3.00, red X | Connects and works via mobile data | "Payment cancelled, no money was taken" | **Pass** |

## Still to run (needs the physical test card)

| # | Case | Steps | Expected |
|---|------|-------|----------|
| 1 | Success | 10.00, email `test@example.com`, tap card (PIN 1234 if asked) | Success screen; PI `succeeded`, description and `receipt_email` include the email |
| 2 | Generic decline | 10.05 | "The bank declined the card..."; PI `requires_payment_method`, `generic_decline` |
| 3 | `call_issuer` (stands in for insufficient funds) | 10.01 | "...should call their bank, or use another card."; `call_issuer` |
| 6c | Successful retry on the same PI | Charge 11.00, turn phone Bluetooth off while waiting; reconnect; Try again; tap card | Same PI id (`reused=true`), final `succeeded`, only one PI |

### Uncertain-result handling

Test mode, debug build or a `test` release build. Watch `adb logcat -s CardReader`.

| # | Case | Steps | Expected |
|---|------|-------|----------|
| U1 | Internet lost after the card is read | 10.00, insert test card; turn on flight mode just as the PIN is entered; turn it off ~8 s later | Phone shows "Checking with Stripe..." (no Cancel button), then the real result within 20 s. Logcat shows `Checked PaymentIntent ... (try n)` every ~5 s |
| U2 | Internet stays off | As U1 but keep flight mode on for ~40 s | After at most ~20 s: "Not sure if the payment went through" + "Check the Stripe app..."; no further checks by itself. Internet back on, **Check again** shows the real result |
| U3 | Retry after "not sure" | From U2 press **Back**, then **Charge** with internet on | "Checking the last attempt with Stripe...", then "The last payment went through" (if it succeeded) and **no second PI** |

### Results with the simulated WisePad 3 and a local backend

"Internet off" = only this app's internet blocked
(`cmd connectivity set-package-networking-enabled false uk.ownterminal.app.debug`), so adb over Wi-Fi stayed up.

| # | Case | App showed | Outcome |
|---|------|------------|---------|
| V1 | Success | Payment successful | **Pass** |
| V2 | Decline (insufficient funds) | Card declined, not enough money, no money was taken; no extra check (Stripe's own decline) | **Pass** |
| V3 (U1) | Internet off 0.4 s after the card was sent; back on 6 s into the check | "Checking with Stripe..." (no Cancel), then Payment successful on try 3, ~10 s into the check | **Pass** |
| V4 (U2) | Internet off past the 20 s check | "Not sure..." exactly 20 s after the SDK error; internet on, **Check again** shows Payment successful (~4 s) | **Pass** |
| V5 (U3) | Back + Charge after "Not sure" | "Checking the last attempt...", then "The last payment went through ... Nothing new was charged" (0.3 s) | **Pass** |
| V6 | Internet off before the card was sent; back on during the check; Try again | "Payment didn't go through, no money was taken"; Try again reused the same PI, Payment successful | **Pass** |

**Finding:** with the internet cut mid-payment, the Stripe SDK itself waits **90 s** before returning
`STRIPE_API_CONNECTION_ERROR`; only then does the app's 20 s check start. Meanwhile the phone showed the reader's last
prompt ("Remove the card.") with an enabled Cancel button, so the customer could wait ~110 s. The screen was fixed
(rows V7-V9); the 90 s wait itself is unchanged.

### Retest of the "Waiting for Stripe..." screen

| # | Case | App showed | Outcome |
|---|------|------------|---------|
| V7 | Success (regression) | "Waiting for Stripe..." for ~1 s (no Cancel), then Payment successful. The reader's `REMOVE_CARD` 5 ms before `PROCESSING` was dropped as stale | **Pass** |
| V8 | Internet off at `PROCESSING`; back on 8 s into the check | "Waiting for Stripe..." + "Keep this screen open...", **no Cancel**, for the SDK's full 90 s; then "Checking with Stripe..."; Payment successful on try 3 | **Pass** |
| V9 | Cancel while the reader waits for the card | Cancel shown and works: Payment cancelled, no money was taken | **Pass** |

### "Retry payment" / "New payment" and the restart check

Every PaymentIntent was checked through the Stripe API afterwards.

| # | Case | App showed | Outcome |
|---|------|------------|---------|
| V10 | Internet off at `PROCESSING` for 110 s, Not sure; internet back; **New payment**; next customer | Not sure: "Couldn't reach Stripe. Check the internet connection.", Check again / Retry payment / New payment all visible. After New payment: banner "Previous payment of ... went through" within 1 s; the next payment charged normally, banner cleared on Charge | **Pass** |
| V11 | App killed during "Waiting for Stripe..."; reopened with **Bluetooth off** (no reader) | "Checking the last payment...", then Payment successful, "Payment from HH:MM, before the app was closed.", New payment | **Pass** |
| V12 | App killed mid-payment; reopened with the **backend unreachable**; backend back; **Retry payment** | Not sure (no answer), amount filled in; after reconnecting the reader, Charge shows "This customer has already paid ... Nothing new was charged" | **Pass** |
| V13 | Internet off before the card reached Stripe; app killed; reopened online | "Payment didn't go through, the last payment didn't go through, no money was taken", New payment only; the PI was **cancelled** by the app | **Pass** |
| V14 | App killed mid-payment; reopened while our backend answers **403 to everything** (as after the budget kill switch); backend back; Retry payment | Not sure: "Our payment server isn't working (the internet is fine). Call for help."; reader screen showed the same message. After the backend came back: Connect, Charge shows "This customer has already paid" | **Pass** |
| V15 | App opened with Bluetooth off; Bluetooth switched on from outside the app (as from quick settings) | Noticed at once: connecting after ~1.5 s, then the charge screen with "Reader connected". Bluetooth off and Location off/on while open were also noticed | **Pass** |

Layout (fixed after the first recording, where "New payment" was cut off at the bottom of the Not sure screen): the
result buttons are pinned to the bottom and the texts shortened. Checked that no screen in V10-V12 needs scrolling,
including the tallest one (Not sure after a restart, then Check again).

Notes: with the backend down, the hint still says "check the internet connection" (the app can't tell the two apart from
the SDK's error). Not tested: airplane mode mid-payment (it would cut the adb link to the phone).

## Results with the real WisePad 3, test mode

| # | Case | Steps | Expected | App showed | Outcome |
|---|------|-------|----------|------------|---------|
| 0 | First connection + required update | Reader on, open app | Opens on Reader screen, update progress shown, Back ignored, goes to Charge when done | Reader screen, "Updating the card reader" with rising %, keep-on/close warning; Back did nothing; moved to Charge by itself. The reader went white and came back after ~65% (firmware reboot). About 11 minutes in all | **Pass** |
| X1 | Real (non-test) card in test mode (unplanned) | 10.05, tap a real card | Declined, no money taken | Generic "The bank declined the card." (misleading, fixed: now "This is a real card, but the app is in test mode. Use the Stripe test card."). Stripe: `DECLINED_BY_STRIPE_API`, `declineCode=test_mode_live_card`, PI `requires_payment_method` | **Pass** (message fixed) |
| R | Reconnect after app restart (update already installed) | Reopen app | Reader screen, connects without update, goes to Charge | Connected in ~6 s | **Pass** |
| X2 | Receipt email in description (real card, unplanned) | 10.01, email entered | Description includes the email | Real-card decline message; PI description `Card payment - <email>`, `receipt_email` set, final `canceled` | **Pass** |
| 4 | Cancelled by user (app) | 2.00, tap Cancel in app while waiting for card | "Payment cancelled", no money taken, PI cancelled | "Payment cancelled, 2.00, no money was taken." Back / New payment. `USER_ERROR.CANCELED`; PI `canceled`, no charge | **Pass** |
| 4b | Cancel on reader's own button | 2.00, press red X on reader | Same as 4 via `CANCELED_BY_READER` | Same as 4; reader briefly showed the payment was cancelled | **Pass** |
| 5 | Reader powered off mid-payment | 3.00, hold power while waiting for card | Not charged / check Stripe; reconnect | **Not possible:** the WisePad 3 ignores its power button while waiting for a card. A real card was tapped (declined `test_mode_live_card`), then the reader was powered off afterwards: `POWERED_OFF` then RECONNECTING; reader back on, CONNECTED (auto-reconnect works) | **Not tested as designed**, see 5a |
| 6 | Retry after failure reuses the same PI | Same 3.00 again after row 5 | Same PI id, no new PI | Real-card decline message again; `Processing ... (reused=true)`; only one PI for both attempts | **Pass** (reuse) |
| 5a | Connection lost mid-payment (phone Bluetooth off while waiting for card) | 4.00, turn Bluetooth off while waiting | Not charged (or check Stripe); PI kept for retry | **Bug:** "Payment cancelled, no money was taken." Reader showed "Disconnected". `BLUETOOTH_DISABLED`, then `USER_ERROR.CANCELED` (the SDK reports the lost link as a cancel); cancel of PI failed; PI left `requires_payment_method` | **Fail, fixed**, retest passed (5a'/6b') |
| 6b | Retry after 5a | Bluetooth on, reconnect, 4.00 again, red X | Same PI reused | A **new PI** was created (`reused=false`) because of the bug above | **Fail, fixed**, retest passed (5a'/6b') |
| 5a' | Retest of 5a after fix | 4.00, Bluetooth off while waiting | Not charged, PI kept | "Payment didn't go through. Check the card reader is on and nearby, and Bluetooth is on. No money was taken. Reference" with Try again / New payment; PI checked with Stripe: `REQUIRES_PAYMENT_METHOD` | **Pass** |
| 6b' | Retry after 5a' | Bluetooth on, reconnect, Try again, Charge, red X | Same PI reused | Payment cancelled; `(reused=true)`; `CANCELED_BY_READER`; same PI, final `canceled`; no second PI | **Pass** |
| 8 | Phone Bluetooth off at launch | Swipe app away, Bluetooth off, open app, tap Turn on Bluetooth | Reader screen "Bluetooth is off"; connects and goes to Charge | As expected. "Looking for a new card reader" was seen once: not app text (the app says "Looking for the card reader..."), probably the phone's Bluetooth UI | **Pass** |
| 9a | Backend down mid-session (reader already connected) | Backend stopped; 5.00, red X | Payment can still start (the SDK talks to Stripe directly) | Payment cancelled; Back kept 5.00 on Charge | **Pass** |
| 9b | Backend down at launch | Swipe app away, reopen | Reader screen, "Can't reach the payment server...", Connect works once backend is back | "Card reader, Not connected, Can't reach the payment server. Check the phone's internet connection, then tap Connect." Token requests failed with `CONNECTION_TOKEN_PROVIDER_ERROR`. After the backend restart the phone was woken and auto-reconnected | **Pass** |
| 7 | Amount below minimum | Type 0.29, Charge | Refused in app, no PI | Stays on Charge; red "The smallest card payment is 0.30" | **Pass** |

### Bugs found and fixed

1. **Lost reader link reported as "Payment cancelled" and the PaymentIntent forgotten** (rows 5a/6b). The SDK
   returns `CANCELED` when Bluetooth drops mid-collection. The app treated every `CANCELED` as a user cancel, showed
   "Payment cancelled", tried to cancel the PI (failed with the reader gone) and dropped it anyway, so the retry made
   a new PI. Fix: `FailurePolicy.isGenuineCancel` trusts `CANCELED` only if Cancel was tapped in the app
   (`CANCELED_BY_READER` always counts); otherwise the PI is checked with Stripe and kept for the retry. The pending
   PI is now forgotten only after Stripe confirms the cancel. Unit tests: `FailurePolicyTest`.
2. **Real card in test mode showed the generic decline text** (row X1). Now explains test mode
   (`test_mode_live_card`). Unit test in `MessagesAndParsingTest`.

### Notes

- PaymentIntents left `requires_payment_method` ("Incomplete" in the Dashboard) by real-card tests involve no money.
  The app only cancels a leftover attempt when the next charge is for a different amount or email.
- The reader's installed firmware may be older than the version Stripe lists as current, so a further update may be
  offered later.

## Phone sign-in on the test service

The on-phone test plan for phone sign-in (scenarios D1-D10 and a cost check), run unattended.

- **Phone:** an Android 10 phone (device key in the TEE, no StrongBox), USB adb, screen kept on and unlocked throughout.
- **App:** debug build, simulated WisePad 3, Stripe test mode. Phone `127.0.0.1:8080` to `cloud_relay.py` to the deployed
  **test** service, so every call went through Cloud Run's IAM check and the backend's ID-token check. The service was
  opened with `infra/mode.sh open test` (invoker service account only).
- Times in the original run were UTC. ID-token renewals on this phone took 350-1040 ms.
- The D4 idle reading was taken after a pause, so its idle was 4 h 40 min instead of 65 min.

| # | Scenario | Result | Notes |
|---|----------|--------|-------|
| D1 | Enrolled phone, first run | **Pass** | Fresh install, enrolled; first start ~90 s later: ID token in 1.0 s, connected 15 s after launch. Only the app's own screens |
| D2 | Stranger / unenrolled app | **Pass** | Clearing the app's storage deleted the key (new kid on next start); app: "This phone isn't set up for payments yet..." (STS 400 `invalid_grant`). `curl` with no token: 3 x **403** from Google, **0** container log lines |
| D3 | Revoked phone | **Pass** (cached-token window measured with a throwaway software key) | Renewals refused **5 s** after `revoke` (phone, last key: provider disabled) and **< 1 s** after (throwaway key, key removed from a 2-key set). A cached ID token kept working **50 min** after revoke and was refused by Cloud Run (**401**) after its `exp`. Re-enrol restored the phone in 71 s and 86 s, by itself on resume. See finding 1 |
| D4 | > 1 h idle | **Pass** | Backgrounded 4 h 40 min (screen on, process kept). Nothing logged while idle; reopening showed the Charge screen with the reader still connected. After a background process kill: ID token renewed in 1.0 s, connected in 18 s, no other UI |
| D5 | Offline then online | **Pass** | Wi-Fi off (see deviations): "Can't reach the payment server. Check the phone's internet connection, then tap Connect." Wi-Fi on, recovered on resume, no tap. No duplicate PIs |
| D6 | Kill switch | **Pass** | Narrowed TEST message: the function removed the invoker binding from the test service **only** (6 s after publish). Phone: "Our payment server isn't working (the internet is fine). Call for help." (HTTP 403, ~1 min 40 s after the switch). `mode.sh open test` reconnected on resume 72 s later |
| D7 | Clock wrong | **Pass** | Automatic time off + clock set +9 min (536 s): "The phone's date or time is wrong. Turn on automatic date and time." Automatic time back on, reconnected on resume |
| D8 | Release build | Not run | Needs the keystore password (`android/release.sh test`, `mode.sh install test`, `mode.sh enrol test`) |
| D9 | Payment unaffected | **Pass** | Three small payments (before idle, after 4 h 40 min idle, after revoke) all `succeeded`; Stripe shows exactly those 3 PIs. No token was fetched during the idle or during any charge |
| D10 | Logs clean | **Pass** | Event log (437 lines), earlier pulls, `logcat`, relay log and the container's 64 log lines: **0** `eyJ`, **0** `ya29`, **0** `@` |
| Cost | Refused requests not billed | **Pass** (confirm in the Console) | 200 no-token requests got 403, 50 junk-token requests got 401. Request log: those 250; **0** stdout/stderr lines; no instance start in the window |
| Soak | >= 3 days of normal use | Pending | |

### Details

- **D2.** After the old key was lost, `mode.sh revoke test <kid>` freed its slot (it was the only key, so the provider
  was disabled instead of left with an empty set; the next enrol re-enabled it).
- **D3, phone.** The restarted app was refused within seconds of the revoke (STS 400 `invalid_target`, provider
  disabled). After re-enrol, STS accepted at once and `generateIdToken` answered 403 until the binding took effect.
  In a second round the connected app still took a payment after the revoke (no token needed, see finding 1); a restart
  was refused ("isn't set up"); re-enrol renewed it.
- **D3, throwaway key.** The phone only fetches an ID token on app start or reader connect (and keeps it in memory), so
  its cached-token window can't be watched from outside. A throwaway software key was enrolled, got an ID token, and was
  revoked: STS refused it from the next second (400 `invalid_grant`); the saved ID token got 200 from `/health` every
  10 min for 50 min and then 401 from Cloud Run ("The access token could not be verified"), not the container. The key
  and token files were deleted afterwards; the key is no longer in the pool.
- **D4.** The simulated reader never dropped while idle, so the reopened app needed no token at all (that is the
  design: tokens are fetched for a reader connection, not on a timer). The renewal after idle was shown by killing the
  backgrounded process (`am kill`, as Android does under memory pressure) and reopening: warm-up renewed the token and
  the reader connected. An expired token in a live process is renewed on the next connect (`IdTokenProvider`, 5-minute
  margin; unit-tested); the simulator gives no way to force that reconnect on the phone.
- **D6.** Function log: `KILL SWITCH: ownterminal-backend-test: removed roles/run.invoker: serviceAccount:<invoker>` and
  `removed all invoker access from ['ownterminal-backend-test']`. `mode.sh status` then showed the test service CLOSED.
- **Cost.** One refused-request log entry is ~1.3 KB, so the 250 requests wrote ~0.3 MB of logs. Cloud Run pricing
  (cloud.google.com/run/pricing, fetched 2026-11-25): "Requests are only billed when they reach the container after
  successfully being authenticated, requests denied by IAM policy are not billed." Cloud Logging
  (cloud.google.com/stackdriver/pricing): "Logging storage* except for vended network logs: $0.50/GiB; One-time charge
  for streaming logs into log bucket storage for indexing, querying, and analysis; includes up to 30 days of storage in
  log buckets", free allotment "First 50 GiB/project/month"; "Logs retained for the default retention period don't
  incur a retention cost." So a flood would need roughly 40 million refused requests in a month to leave the free
  logging allotment. Check Console, Cloud Run, the test service, Metrics: billable instance time should be flat
  around the test window.

### Findings

1. **Revoking a phone (or closing the service) doesn't stop a reader that is already connected.** The Stripe SDK's
   session from the last connection token keeps working: the revoked phone took a test payment 27 s after `revoke`, with
   no call to our backend. It stops only when the app restarts or the reader reconnects (then "isn't set up"). Same for
   the kill switch and `mode.sh close`: they stop new connections, not a connected reader. For a lost or stolen phone
   the real stop is on Stripe's side (e.g. remove the reader from the Location, or roll the Stripe key). Worth a line in
   the merchant guide; no code change made.
2. Revoking the **last** key disables the provider instead of emptying the key list, so the phone's error is STS 400
   `invalid_target` rather than `invalid_grant`; the app maps both to "isn't set up". Works as designed.

### Deviations

- 3-day soak not run; D8 left to the person holding the keystore password.
- `net_off` doesn't work on Android 10 (`cmd connectivity set-chain3-enabled` is unknown): D5 cut the phone's Wi-Fi
  (`svc wifi disable`) instead; adb is on USB. `svc bluetooth disable` doesn't work on that phone either (quick-settings
  tile used). Both noted in the device-test skill.
- D3's cached-token window was measured with a throwaway key (above), not on the phone; D4's idle was 4 h 40 min.

### State afterwards

Test service OPEN to the invoker service account only (no `allUsers`); exactly one key enrolled (the debug app's, TEE),
bound. The throwaway key and the phone's earlier keys are revoked.
