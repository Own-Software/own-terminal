# Project: Own Terminal, a WisePad 3 payment app (Stripe Terminal, UK)

Read `PLAN.md` first; it is the source of truth for scope, architecture, phases and rules.

Hard rules:
- Stripe **test mode only** unless the owner explicitly approves going live.
- Never commit secrets (`.env`, `local.properties`, keystores). Never put the Stripe secret key in the app.
- Amounts are integer pence, currency `gbp`.
- Android app in `android/` (Kotlin, Compose), backend in `backend/`, docs in `docs/`.
- Verify Stripe Terminal SDK APIs against current official docs before using them.
- Testing on a real test phone (adb, screenshots, recordings): use the `device-test` skill (`.claude/skills/device-test/`).
- Keep personal data out of the repo: no real names, emails, device serials or models of real phones, network
  hostnames or addresses, cloud project ids or numbers, real PaymentIntent ids. Use placeholders.
