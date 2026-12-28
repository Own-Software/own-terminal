# Own Terminal

Own Terminal: a simple Android card-payment app for a **BBPOS WisePad 3** Bluetooth reader using **Stripe Terminal** (UK, GBP),
plus a tiny Kotlin/Ktor backend that holds the Stripe secret key.

**Test mode only** until you explicitly decide to go live (you run your own Stripe account and your own backend). See [`PLAN.md`](PLAN.md) for scope and phases.

| Path | What |
|------|------|
| `backend/` | Ktor service: `GET /health`, `POST /connection_token` (Google ID token from the phone's device key, see [device auth](docs/device-auth.md)). JDK 17, Gradle. |
| `android/` | Android app (Kotlin, Jetpack Compose, Stripe Terminal SDK 6.0.0). |
| `docs/` | [Dev setup](docs/dev-setup.md), [device auth](docs/device-auth.md) (enrol and revoke phones), [decisions](docs/decisions.md), test report, deploy and user guides. |

## Quick start (development)

```bash
# Backend
cp backend/.env.example backend/.env   # fill in rk_test_ key, AUTH_AUDIENCE, ALLOWED_INVOKERS
cd backend && ./gradlew test run

# Android (phone connected over adb, see docs/dev-setup.md)
cp android/local.properties.example android/local.properties   # fill in
adb reverse tcp:8080 tcp:8080
cd android && ./gradlew installDebug
```

Contributions are welcome: see [`CONTRIBUTING.md`](CONTRIBUTING.md) (signed commits are required).

Secrets (`backend/.env`, `android/local.properties`, keystores) are gitignored and must never be committed.

## License

Licensed under the Apache License 2.0, see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE).

Own Terminal is independent software. It is not affiliated with or endorsed by Stripe. "Stripe", "Stripe Terminal" and
"WisePad 3" are trademarks of their respective owners.
