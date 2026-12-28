# Plan: Own Terminal, an Android card-payment app for BBPOS WisePad 3 (Stripe Terminal, UK)

Hand this file to a fresh coding-agent session started in this directory. Read it fully, then work phase by phase.
Where a detail below is "from memory", verify it against the current Stripe Terminal docs before relying on it.

## 1. Context

- Owner: whoever runs their own instance of this project. Assumed here: a small UK business, GBP only, that already takes payments with Stripe (Tap to Pay via the Stripe Dashboard app).
- Reader: **BBPOS WisePad 3** (Bluetooth card reader). It pairs with the **phone**, not the development machine.
- User of the app: anyone taking payments for the business, **on one Android phone**. Non-technical: the UI must be dead simple.
- The owner keeps using the Stripe Dashboard app, so refunds and the payment list can stay there in v1.
- Development: a Git repo, a Linux, macOS or Windows development machine, a coding agent does the coding and testing.
- **Test mode only** until the owner explicitly says to go live.

## 2. Scope

### v1 (build this)
1. Android app: enter an amount in pounds, optional customer email, press "Charge", tap card on the WisePad 3, see clear success/failure.
2. Email receipt: set `receipt_email` on the PaymentIntent when an email is entered. Stripe sends the receipt.
3. Backend: a minimal service that holds the Stripe secret key (connection tokens, and capture if needed).
4. Reader handling: pairing/connecting over Bluetooth, battery/firmware-update prompts, reconnect.

### v2 (only if the owner asks; do not build now)
- In-app refunds and a list of past payments (extra backend endpoints, app login, more screens).

### Non-goals
Tips, multi-currency, multi-user accounts, iOS, receipt printing, Tap to Pay on the phone (may be added later with the same SDK).

## 3. Architecture

```
Android app (Kotlin, Jetpack Compose, Stripe Terminal Android SDK)
   |  HTTPS, Google ID token (device key)
   v
Backend (Kotlin + Ktor, decided) -> Stripe API
```

- The app talks to the WisePad 3 over Bluetooth via the SDK. The backend never touches the reader.
- Backend endpoints for v1:
  - `POST /connection_token` -> `stripe.terminal.connectionTokens.create()`; return `{ "secret": ... }`.
  - `POST /capture` (only if the SDK version forces manual capture; prefer automatic capture if supported) -> capture the PaymentIntent by id.
  - `GET /health`.
- PaymentIntent creation happens in the app via the SDK (`card_present`, currency `gbp`, amount in **pence as an integer**). Put `receipt_email` and a `description` there.
- The secret key lives only in backend environment variables. Never in the APK, never in git.
- Backend auth for v1 (superseded: phones now sign in with a device key and Google ID tokens, and the static token is retired; see `docs/device-auth.md`): a static bearer token sent by the app (set via build config / local properties, not committed), HTTPS only, rate limiting. Document that this is a deliberately light scheme for a single-user app, and list stronger options (Firebase Auth, per-device tokens) for later.
- Sanity limits in the app: minimum 30p (Stripe's GBP minimum), configurable maximum (default £1,000), reject non-numeric input.

## 4. Decisions

### Settled
- Backend: **Kotlin + Ktor**, built with Gradle (Kotlin DSL), JDK 17.
- Hosting: **Google Cloud Run**, *if* it fits the free tier and the security review in Phase 5 passes. Fallback: a **home server reached over a private network** (see Phase 5).
- Development order: start with the SDK's **simulated reader** on the real phone; the physical WisePad 3 comes later.
- App distribution: **sideloaded APK** (can move to Firebase App Distribution / Play internal testing later).

### Still open (ask the owner when needed)
- Which Android phone and version the shop will use. It must be above the SDK minimum (API 26); on Android 12+ the app
  uses the new Bluetooth permissions.

## 5. Phase 0: Owner prerequisites (checklist; verify, do not do silently)

Ask the owner to confirm each item. Do not ask them to paste secrets into chat.

- [ ] Stripe account in **test mode**; a **Terminal Location** created (Dashboard -> Terminal -> Locations) and its id (`tml_...`) noted.
- [ ] A **restricted test key** (`rk_test_...`) with write access to Terminal and PaymentIntents, placed by the owner in `backend/.env` (gitignored).
- [ ] A Git repo exists (private while in development).
- [ ] WisePad 3 charged; owner knows how to power it on and put it in pairing mode.
- [ ] Android phone with Developer options + **Wireless debugging** (or USB debugging) enabled.
- [ ] Stripe **test cards for physical readers** available. A real reader in test mode declines real cards; only Stripe's test cards work (see Stripe docs, "Test cards" under Terminal). The simulated reader needs no card.

## 6. Phase 1: Repository and tooling

- `git init` (if needed), connect to the Git remote, add `.gitignore` (`.env`, `local.properties`, `*.keystore`, `build/`, `.gradle/`, IDE files), `README.md`, short `CLAUDE.md` (already present).
- Layout: `backend/`, `android/`, `docs/`.
- Toolchain (install what is missing, tell the owner what you install):
  - JDK 17, Gradle wrapper, Android command-line tools + platform-tools, an SDK platform and build-tools matching the app's `compileSdk`.
  - Accept SDK licences non-interactively; set `ANDROID_HOME`.
  - `adb` connectivity to the phone: wireless debugging pairing (`adb pair`, `adb connect`) or USB. Confirm with `adb devices`.
- Do not rely on the Android emulator (it needs virtualisation that is not always available). Use the physical phone plus the SDK's simulated reader.

**Done when:** `./gradlew build` works for both projects (empty skeletons), `adb devices` lists the phone, first commit made.

## 7. Phase 2: Backend

- Implement `/health`, `/connection_token`, optional `/capture`, ID-token auth (originally a bearer-token middleware), structured logging **without** secrets or card data, CORS not needed.
- Config via environment variables: `STRIPE_SECRET_KEY`, `AUTH_AUDIENCE`, `ALLOWED_INVOKERS`, `PORT` (originally `API_TOKEN`, since retired).
- Pin the Stripe API version explicitly.
- Tests: unit tests with a mocked Stripe client; one integration test against Stripe test mode, skipped when `STRIPE_SECRET_KEY` is not set.
- Dockerfile (multi-stage, non-root user).
- Local run: `docker run` or `./gradlew run`. Make it reachable from the phone: `adb reverse`, the development machine's LAN IP, or a tunnel such as `cloudflared`. Pick the least fragile option and document it in `docs/dev-setup.md`.

**Done when:** `curl -H "Authorization: Bearer ..." -X POST .../connection_token` returns a `pst_test_...` secret, and unauthenticated requests get 401.

## 8. Phase 3: Android app with the simulated reader

- Kotlin, Jetpack Compose, single activity, MVVM, `minSdk` per the current Terminal SDK requirement.
- Add `com.stripe:stripeterminal` (use the latest stable version; check release notes for API changes, since init and discovery APIs changed between major versions).
- Wire up per the current docs:
  - `ConnectionTokenProvider` calling the backend `/connection_token`.
  - SDK initialisation in `Application`.
  - Runtime permissions: Bluetooth scan/connect (Android 12+), fine location, and location services on. Explain each in plain language in the UI.
  - Discovery with `isSimulated = true` behind a debug flag; connect with the Location id.
  - Payment flow: create PaymentIntent -> collect payment method -> confirm/process -> (capture via backend only if needed) -> result screen.
  - Cancel button that cancels collection.
- Screens (keep to three): **Charge** (amount keypad, optional email, big button), **Reader status** (connected/battery/connect button), **Result** (success with amount, or failure with a human-readable reason and "Try again").
- Error handling: decline, cancelled, reader disconnected mid-payment, network failure, backend unreachable. Never leave the user guessing whether money was taken. On any ambiguous outcome, show "Check the Stripe app before retrying" and log the PaymentIntent id.
- Tests: ViewModel/unit tests for amount parsing and state transitions; a fake `Terminal` wrapper interface so the flow is testable without the SDK.

**Done when:** on the real phone, with the simulated reader and the local backend, a simulated payment succeeds and appears in the Stripe test Dashboard with the correct amount, currency, and receipt email.

## 9. Phase 4: Real WisePad 3 in test mode

- Pair and connect over Bluetooth with a real (non-simulated) discovery. Handle the first-connection **firmware/config update** (needs sufficient battery; show progress and do not let the user interrupt).
- Test matrix with Stripe test cards: success, decline, insufficient funds, cancelled by user, reader powered off mid-payment, phone Bluetooth off, backend down, amount below minimum.
- The owner taps the test card; the agent watches `adb logcat` (filtered to the app) and the Stripe API results (`stripe` CLI or API) to verify outcomes.
- Record findings in `docs/test-report.md`.

**Done when:** every row in the test matrix behaves correctly and each PaymentIntent in Stripe test mode has the expected final status.

### Phase 4 status
Done except the rows that need Stripe's physical test card: success, decline (`.05`), `call_issuer` (`.01`),
successful retry on the same PaymentIntent. See `docs/test-report.md` "Still to run". Run them **against the deployed
test-mode backend** in Phase 5, which also proves the deployment. Phase 6 must not start until they pass.

## 10. Phase 5: Deploy and distribute (still test mode)

### Additions
- **Two Cloud Run services**, not one: `ownterminal-backend-test` (test key, used by debug builds and all testing) and,
  only when going live (Phase 6), `ownterminal-backend-live` (live key). Each has its own Secret Manager secrets (`STRIPE_SECRET_KEY`,
  `STRIPE_LOCATION_ID`; the API token is since retired), so a test build can never reach the live key.
  The live service keeps the backend's `ALLOW_LIVE_KEYS=true` guard and is not created before going live.
- Secrets reach Secret Manager without being printed: from `backend/.env` via a pipe/`--data-file`, or typed by the
  owner. Never in chat, shell history, or the image.
- Any new repository or GCP resource that can be public (e.g. Artifact Registry repo) is **private**.
- Before the release build: **persist the pending PaymentIntent** (id + request) on the phone, so a retry after
  the app is killed reuses it instead of creating a new one (Phase 4 finding; today it is in memory only).
- Release build flavour/config: release APK points at the deployed URL; `reader.simulated` is ignored in release.


### Hosting decision (do this first, present findings to the owner before deploying)
Check against current Google Cloud pricing pages, not memory:
- **Cost:** Cloud Run free tier (requests, vCPU-seconds, GiB-seconds per month), whether the chosen region (prefer `europe-west2`, London) is covered, Artifact Registry free storage, Secret Manager free allowance. Expected load is tiny (tens of requests per day). A billing account is required even for free usage: set a **budget alert** (e.g. £1) before deploying.
- **Security** (original plan; the services are now private, see `docs/device-auth.md`): HTTPS-only managed URL; secret key in **Secret Manager**, mounted as env var; dedicated service account with no extra roles; `min-instances 0`, low `max-instances` (e.g. 2) to cap cost and abuse; bearer-token check in the app; request logging without secrets. Note that the service must allow unauthenticated invocation at the IAM level (the phone cannot do Google IAM), so the bearer token is the only gate; consider Cloud Armor only if abuse appears.
- **Cold starts:** a JVM Ktor service may take several seconds to start from zero. Fetch the connection token when the app opens, not when "Charge" is pressed, so the delay is hidden. If still too slow, consider a smaller runtime image or GraalVM native image, and report the trade-off rather than paying for always-on instances.

If Cloud Run fails either check, use the **fallback**:
- Run the same Docker image on a home server.
- Expose it **only on a private network** (a VPN such as WireGuard on the shop phone, which then reaches the server over HTTPS). Prefer this over exposing it to the public internet unless the owner explicitly wants public access.
- Restart policy (`--restart unless-stopped` or systemd), log rotation, and a note in `docs/deploy.md` on how to update it.

A private VPN is also a valid way to let the phone reach the backend **during development** if local networking is awkward.

### Deploy
- Deploy the backend to the chosen host, secrets via the host's secret store (Secret Manager, or a root-only env file on the home server), HTTPS only.
- Build a **release** APK/AAB with R8 enabled and a signing keystore. Generate the keystore with the owner, store it outside the repo, and ask the owner to back it up (losing it prevents future updates).
- Point the release build at the deployed backend URL; verify from the phone off the home network.
- Install on the shop phone; write a one-page, large-print user guide in `docs/user-guide.md` (turn on reader, open app, charge, what errors mean, who to call).

### Phase 5 status
Done in test mode: Cloud Run `ownterminal-backend-test` (London) with secrets in Secret Manager, a £1 budget with an automatic
kill switch (since removed; the budget now only sends emails), the pending PaymentIntent persisted on the phone, and a signed R8 release APK (keystore password typed at
build time) installed on a test phone and tested against the deployed backend, including off the home network
(test-report "Release build"). Docs: `docs/deploy.md`, `docs/user-guide.md`. Still open: the test-card rows (see Phase 4 status).

## 11. Phase 6: Go-live checklist (do NOT do without explicit owner approval)

- Switch to live keys and a **live Location**; the live Terminal Location and reader use are separate from test mode.
- Create a new restricted **live** key; rotate any test keys that were ever shared.
- Confirm receipt emails are actually delivered in live mode (test mode does not email arbitrary addresses) and that the business name/branding on receipts is correct in Dashboard settings.
- Complete the **public business details** (legal business name, customer support address, customer support email, privacy policy URL): Stripe only sends live receipts when these are set. In test mode, receipts can be sent manually from the payment's **Receipt history → ⋯ → Send receipt**.
- Do one real low-value payment and refund it in the Dashboard. Stripe keeps its processing fee on refunds, so a test
  payment is not free; declines and cancellations cost nothing. Before the first live charge, the agent must ask the
  owner for an explicit "go live" in that session, and switch back to test mode for any further development.
- First live connection may install a further reader update (live config); keep the reader above 50%.
- Confirm the Stripe account's payout and statement-descriptor settings.

## 12. Working rules for the session

- Use the owner's terminology: they are non-expert in Android; explain decisions briefly.
- Commit in small steps with clear messages; push to the remote; one phase per branch or PR if the owner wants review.
- Never commit secrets; check `git diff --staged` for keys before each commit; if a secret leaks, tell the owner immediately and rotate it.
- Never use live keys, and never run live charges, in this build phase.
- At the end of each phase, report: what was done, what was tested and how, what is still unverified, and what the owner must do next.
- If a Stripe SDK API differs from this plan, follow the current official docs and note the deviation in `docs/decisions.md`.
