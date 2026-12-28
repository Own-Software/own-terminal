# Deploying and releasing

How the backend runs on Google Cloud, how to update it, how the overspend protection works, and how to build and
install the release app. Commands are shown for **test** (`ownterminal-backend-test`); a live service
`ownterminal-backend-live` (only if you go live, Phase 6 in `PLAN.md`) works the same way with `live` in the names (see "Live service" below).

## What is deployed

| Thing | Name | Notes |
|-------|------|-------|
| GCP project | `YOUR_PROJECT_ID` | Region `europe-west2` (London) for everything |
| Backend | Cloud Run `ownterminal-backend-test` | `https://ownterminal-backend-test-PROJECT_NUMBER.europe-west2.run.app`; min 0 / max 2 instances, 1 vCPU, 512 MiB, 30 s timeout, startup CPU boost |
| Backend (live) | Cloud Run `ownterminal-backend-live` | `https://ownterminal-backend-live-PROJECT_NUMBER.europe-west2.run.app`; SA `ownterminal-backend-live@…`, secrets `ownterminal-live-*`, `ALLOW_LIVE_KEYS=true`; private, same auth settings as test with the live names (see "Live service") |
| Runtime identity | SA `ownterminal-backend-test@…` | No project roles; only `secretAccessor` on its 2 secrets |
| Secrets | `ownterminal-test-stripe-secret-key`, `ownterminal-test-stripe-location-id` | Secret Manager, stored in London only, mounted as env vars `STRIPE_SECRET_KEY`, `STRIPE_LOCATION_ID`. The static API token's secrets are deleted, test and live |
| Auth settings (test) | env vars `AUTH_AUDIENCE`, `ALLOWED_INVOKERS` | Not secret. `AUTH_AUDIENCE` = the service URL above; `ALLOWED_INVOKERS` = `ownterminal-test-invoker@YOUR_PROJECT_ID.iam.gserviceaccount.com` |
| Images | Artifact Registry `ownterminal` (Docker) | Private. Cleanup policy keeps the newest 3 versions per image (`infra/ar-cleanup-policy.json`) |
| Build uploads | Bucket `YOUR_PROJECT_ID-build-staging` | Public access prevented; objects deleted after 7 days |
| Builder | SA `ownterminal-builder@…` | Log writer, storage object viewer, Artifact Registry writer on `ownterminal` only |
| Budget | "ownterminal £1 (email alerts)" | £1/month, this project only; emails at 50/100/500 % to billing admins. Nothing is stopped automatically |
| Kill switch | none | **Not deployed** (removed 2026-12-17). The code is still in `infra/budget-killswitch`; see "Optional: automatic kill switch" |

**Two gates.** Google lets a request through only with a valid ID token for an allowed invoker (see "How access works"
below). The backend then checks `Authorization: Bearer`
itself and accepts either:

- a **Google ID token** (`AUTH_AUDIENCE` + `ALLOWED_INVOKERS` set): signature against Google's certs, `iss`
  `https://accounts.google.com`, `aud` = `AUTH_AUDIENCE` exactly, not expired, `email_verified`, `email` in
  `ALLOWED_INVOKERS` (case-insensitive). Principal `invoker:<service account name>`.
- the **legacy static token** (`API_TOKEN`, only while it is mounted; for migrating old apps). Principal `legacy`.
  Neither deployed service has it any more.

Startup refuses no auth method at all, and `AUTH_AUDIENCE` without `ALLOWED_INVOKERS`; it logs one line such as
`auth: id-token (1 invokers), legacy-token: off`. Every failure is 401; each refusal logs one line
`auth rejected: provider=<google-id|legacy-token> reason=<code>` and never the token or the email. Codes: `aud`,
`iss`, `expired`, `no-exp`, `alg`, `sig`, `stripped` (Cloud Run removed the signature, i.e. the token came only via
`X-Serverless-Authorization`), `malformed`, `certs-unavailable` (Google's certs couldn't be fetched),
`email-unverified`, `not-allowed`, `mismatch` (wrong legacy token). Accepted calls show the principal in the request
line, e.g. `POST /connection_token -> 200 (invoker:ownterminal-test-invoker)`. The rate limit (30/min) is per principal.

## Costs (checked 2026-11-17 on the official pricing pages)

All free at our usage. The free allowances are per **billing account** (shared with any other project on it):
Cloud Run 180,000 vCPU-s, 360,000 GiB-s and 2 M requests per month (a money discount at Tier 1 prices; London is Tier
2, so a little less goes further); Artifact Registry 0.5 GB; Secret Manager 6 active secret versions and 10,000 reads;
Cloud Build 2,500 build-minutes. Watch the **6 secret versions**: test uses 2, live uses 2. When rotating a
secret, **destroy** the old version (disabled versions still count).

## Switching between test and live: `infra/mode.sh`

Run in your own terminal (it may ask for the keystore password and needs the phone for installs and enrolment).
It reads the project, region and resource names from `infra/ownterminal.conf` (gitignored; copy
`infra/ownterminal.conf.example` and set `PROJECT`). The pool and invoker service account must exist first:
`infra/device-auth.sh setup test|live` (one-off).

```bash
infra/mode.sh status [--no-phone]          # each backend: PUBLIC / OPEN (phones: n/8) / CLOSED, invoker IAM check,
                                           # last kill-switch event, app version on the phone (skip with --no-phone)
infra/mode.sh devices test                 # enrolled phone keys, whether each may sign in, slots used (max 8)
infra/mode.sh enrol test [IP:PORT]         # read the phone's public key over adb and allow it (asks first)
infra/mode.sh enrol test --debug           # the debug app's key (test pool only)
infra/mode.sh enrol test --jwk-file F      # a key from a file in the same format (tests, or a phone without adb)
infra/mode.sh revoke test <KID>            # remove a phone's key and binding (asks first; live: type 'revoke live')
infra/mode.sh open test                    # let enrolled phones call the backend (adds the invoker service account)
infra/mode.sh open test --public           # also let ANYONE call it (allUsers): migration only, live asks first
infra/mode.sh close test                   # nobody may call it; closing live asks first (type 'close live')
infra/mode.sh switch live <IP:PORT>  # build live APK, open live, install, offer to enrol, close test
infra/mode.sh switch test <IP:PORT>  # build test APK, open test, install, offer to enrol, close live (asks)
infra/mode.sh install live [IP:PORT]       # install the already-built APK; refuses a build for the wrong target
```

**How access works.** Each backend is a private Cloud Run service. A phone holds its own key in the Android Keystore,
signs a 5-minute JWT, swaps it at Google STS (Workload Identity Federation, pool `ownterminal-<target>-devices`, provider
`phones` holding the uploaded public keys), gets an ID token for `ownterminal-<target>-invoker@…`, and sends it in
`X-Serverless-Authorization` (checked by Cloud Run) and `Authorization` (checked by the backend). Google refuses
everything else before it reaches the backend (not billed).

- **Enrol** (`enrol`) uploads the phone's public key to the provider (the first enrol creates the provider) and lets
  that key's subject impersonate the invoker service account (`roles/iam.workloadIdentityUser` for
  `principal://…/ownterminal-<target>-devices/subject/<kid>`). Enrolling the same phone twice changes nothing. At most 8
  keys per target (Google's limit); a 9th is refused. Measured: the new phone works ~70-90 s after `enrol` finishes.
- **Revoke** (`revoke`) re-uploads the key list without the key, then removes the binding. Google refuses new tokens
  for that key within seconds (measured ~3 s), but an ID token it already holds keeps working **up to 1 hour**. Use
  `close` to stop every phone at once. Revoking the last key disables the provider instead (an empty key list can't
  be uploaded); the next `enrol` re-enables it with just the new key.
- `enrol` and `revoke` re-upload the whole key list, so only one of them runs per target at a time: a second one
  stops at once (`flock` on `${XDG_RUNTIME_DIR:-/tmp}/ownterminal-keys-<project>-<target>.lock`; this computer only).
- **Open** (`open`) gives `roles/run.invoker` to the target's invoker service account only. It warns if `allUsers`
  is still there; to drop it: `close` then `open`. `--public` is only for migrating apps that still
  use the static token; neither service needs it.
- **Close** (`close`) removes **every** member of `roles/run.invoker` and `roles/run.servicesInvoker` (phones,
  `allUsers`, anyone else), exactly what the optional budget kill switch removes. Measured: a phone that already had a token
  was refused ~1.5 min after `close` (opening took ~1.5 min too; in earlier tests removing `allUsers` took ~30 s and
  re-adding it ~10 s).
- `open` and `close` warn when the service was deployed with `--no-invoker-iam-check`: Cloud Run then lets anyone
  call it whatever its IAM policy says, so neither they nor the kill switch can lock it (`close` then doesn't say
  CLOSED). The warning gives the command that turns the check back on.
- **Status** shows `PUBLIC` for `allUsers`/`allAuthenticatedUsers` or a service deployed with
  `--no-invoker-iam-check` (Cloud Run then ignores IAM), `OPEN (phones: n/8)` when the invoker service account may
  call it (n = keys that can sign in now), `CLOSED` when nobody may.

What Google answers (useful when the app can't connect): no token → 403; a token that isn't a Google ID token (e.g.
the old static token alone in `Authorization`) → 401; both from Google's own error page, never the backend. A key not
(or no longer) in the provider → STS 400 `invalid_grant` ("Error connecting to the given credential's issuer"); a
disabled provider → STS 400 `invalid_target`; a key whose binding is missing or not yet active → `generateIdToken`
403 `PERMISSION_DENIED`.

**Enrol file** (what the app writes to `<external files>/enrol/<target>.jwk.json`, and what `--jwk-file` reads;
`<target>` is `test`, `live` or `debug`). One JSON object with exactly these members:

```json
{"version": 1, "target": "test", "model": "Test Phone", "securityLevel": "STRONGBOX", "appVersion": "0.3.0-test",
 "jwk": {"kty": "EC", "crv": "P-256", "alg": "ES256", "use": "sig", "kid": "test-phone-0123456789",
         "x": "<43 base64url chars>", "y": "<43 base64url chars>"}}
```

`model` is `Build.MODEL`; `securityLevel` is `STRONGBOX`, `TEE` or `SOFTWARE` (software keys are refused for live);
`jwk` is the public key only. `kid` = slug of the model (lowercase, each run of other characters → `-`, trimmed, at
most 29 chars) + `-` + the first 10 characters of the key's RFC 7638 SHA-256 thumbprint written in lowercase hex
(the thumbprint's digest bytes, not its base64url form). `mode.sh`
recomputes and checks all of it (`infra/jwks.py`, tests: `python3 -m unittest -v infra/test_jwks.py`). The kid is
also the JWT `sub` and the principal's subject.

Add `--keep-other` to `switch` to leave the other backend open (e.g. to test with a debug build while the phone stays
live). The phone needs Wireless debugging on for installs and `enrol` (see `docs/dev-setup.md`); turn it off again
afterwards.

Tests for the scripts, with a stub `gcloud` (nothing reaches Google, no phone needed): `bash infra/test_scripts.sh`.
They cover `lib.sh` reading `ownterminal.conf` as data (never running it) and refusing unknown or missing keys,
`check_names`, `open`/`close` failing loudly at every step (also when called as `switch` calls `close`), the invoker
IAM check warning, `revoke` with a bad key list, the enrol/revoke lock, and `bash -n` on every script.

## Budget and overspend

- The £1/month budget sends **emails only** (50/100/500 %, billing admins). **Nothing stops spending automatically**,
  and billing data arrives hours late.
- Both services are private: Google refuses requests without a valid ID token before they reach the container, and
  doesn't bill them. Each service is limited to 2 instances.
- Emergency stop by hand: `infra/mode.sh close test` or `infra/mode.sh close live` (asks you to type 'close live').
  It removes every invoker, so no phone can connect. Undo it with `infra/mode.sh open test|live`.

## Optional: automatic kill switch

**Not deployed.** It protected the services while they were public. This section applies only if you deploy it
yourself ("One-time setup" below).

- When the month's **actual** spend on this project reaches the budget (£1), the function removes **every** invoker
  binding (`roles/run.invoker` and `roles/run.servicesInvoker`, whatever the member: `allUsers`, invoker service
  accounts, users) from every Cloud Run service whose name starts with `ownterminal-backend-`. The app then gets HTTP 403
  and can't connect ("Can't reach the payment server"). Requests refused at that level are not billed. Nothing is
  deleted. It reads and writes the IAM policy as version 3, so conditional bindings don't block it.
- It can't lock a service whose invoker IAM check is turned off (`--no-invoker-iam-check`): such a service is public
  whatever its IAM policy says. The function then logs `KILL SWITCH: <service> is public with IAM check off; cannot
  lock by IAM` at ERROR. Fixing that needs `run.services.update`, which the switch deliberately doesn't have.
- Billing data arrives with a delay of hours, so the switch trips a little **after** £1, not exactly at it.
- Budget messages keep arriving all month. If you restore access in the same month without raising the budget, the
  switch trips again at the next message. Raise the budget first (Console → Billing → Budgets & alerts), or wait
  for the 1st of the month.

How to tell it fired: the budget emails, the app can't connect, and

```bash
gcloud logging read 'resource.labels.service_name="budget-killswitch" AND textPayload:"KILL SWITCH"' \
  --project YOUR_PROJECT_ID --freshness=7d --format='value(timestamp,textPayload)'
```

Restore access (after finding out *why* it cost money). The switch removed every invoker and logged, for each service,
what it removed: the lines `KILL SWITCH: <service>: removed <role>: <member>, <member>; ...` in the log command above
(one per service; a conditional binding shows `(if '<condition title>')` after the role). Re-add each member listed
there. For enrolled phones that's the invoker service account:

```bash
infra/mode.sh open test                    # adds ownterminal-test-invoker@… as roles/run.invoker
infra/mode.sh open test --public           # only if the service was also public (allUsers; migration only)
```

By hand, the public one alone is:

```bash
gcloud run services add-iam-policy-binding ownterminal-backend-test --region=europe-west2 \
  --project=YOUR_PROJECT_ID --member=allUsers --role=roles/run.invoker
```

Emergency stop by hand (same effect as the kill switch on that service: every invoker removed):

```bash
infra/mode.sh close test                   # closing live asks you to type 'close live'
```

Test the kill switch on the test service only (it really locks it; restore afterwards with `infra/mode.sh open test`):

```bash
gcloud pubsub topics publish budget-alerts --project YOUR_PROJECT_ID \
  --message='{"budgetDisplayName":"TEST","costAmount":2,"budgetAmount":1,"currencyCode":"GBP","onlyService":"ownterminal-backend-test"}'
```

A message with `onlyService` only ever locks the one service it names, whatever its `budgetDisplayName` (so a
mistyped `TEST` can't lock everything); real budget notifications never carry the field. The name must start with
`ownterminal-backend-` and match an existing service exactly; if it is wrong, or a `TEST` message has no `onlyService`, the
function logs an error and locks **nothing**. Real budget messages lock every `ownterminal-backend-*` service. Only
project owners can publish to the topic.

Unit tests for its logic: `cd infra/budget-killswitch && python3 -m unittest -v test_main`.

## Updating the backend

From the repo root. Docker isn't needed locally; the image is built by Cloud Build in London.

```bash
P=YOUR_PROJECT_ID; R=europe-west2
IMG=$R-docker.pkg.dev/$P/ownterminal/backend:$(git rev-parse --short HEAD)
(cd backend && ./gradlew test)
(cd backend && gcloud meta list-files-for-upload . )   # check: no .env, no build/
(cd backend && gcloud builds submit . --project=$P --region=$R --config=../infra/cloudbuild-backend.yaml \
  --substitutions=_IMAGE=$IMG \
  --service-account=projects/$P/serviceAccounts/ownterminal-builder@$P.iam.gserviceaccount.com \
  --gcs-source-staging-dir=gs://$P-build-staging/source)
gcloud run deploy ownterminal-backend-test --image=$IMG --region=$R --project=$P
```

`gcloud run deploy` with only `--image` keeps all other settings (secrets, env vars, scaling, service account).
`backend/.gcloudignore` keeps `.env` and build output out of the upload. The auth env vars were added once (2026-11-24) with
`--update-env-vars=AUTH_AUDIENCE=$U,ALLOWED_INVOKERS=ownterminal-test-invoker@$P.iam.gserviceaccount.com`.

Check after every deploy (tokens never printed). The service is private, so without a Google ID token everything,
`/health` included, gets **403 from Google** before reaching the backend:

```bash
U=https://ownterminal-backend-test-PROJECT_NUMBER.europe-west2.run.app
curl -s -o /dev/null -w '%{http_code}\n' -X POST $U/connection_token  # 403 (Google)
gcloud logging read 'resource.labels.service_name="ownterminal-backend-test" AND jsonPayload.message:"auth:"' \
  --project YOUR_PROJECT_ID --freshness=10m --format='value(jsonPayload.message)'   # auth: id-token (1 invokers), legacy-token: off
```

End to end, with the test service open (`infra/mode.sh open test`, ~1-1.5 min) and an enrolled key, these were the
results on 2026-11-24 (a throwaway key, since removed): ID token in both `Authorization` and `X-Serverless-Authorization`
→ 200 `pst_test_…`; ID token in XSA + legacy token in `Authorization` → 200 (the old app's path); ID token in XSA +
an ID token with the wrong audience, or junk, in `Authorization` → **401 from the backend** (`reason=aud` /
`reason=mismatch`); ID token in XSA only → 401 from the backend; ID token in `Authorization` only → 200 (Cloud Run
passed it on with its signature). Close afterwards (`infra/mode.sh close test`).

Logs: `gcloud logging read 'resource.labels.service_name="ownterminal-backend-test"' --project YOUR_PROJECT_ID --limit 50`.
The backend never logs keys, tokens, emails or card data.

Rollback: `gcloud run services update-traffic ownterminal-backend-test --region=$R --project=$P --to-revisions=<previous>=100`
(`gcloud run revisions list --service=ownterminal-backend-test --region=$R --project=$P` lists them). A revision from before
2026-11-24 ignores `AUTH_AUDIENCE`/`ALLOWED_INVOKERS` and accepts only the legacy token.

## Changing a secret

Never type or paste secrets on the command line; pipe them. Example: a new Stripe test key placed in `backend/.env`:

```bash
P=YOUR_PROJECT_ID
sed -n 's/^STRIPE_SECRET_KEY=//p' backend/.env | tr -d '\n' \
  | gcloud secrets versions add ownterminal-test-stripe-secret-key --data-file=- --project $P
gcloud secrets versions list ownterminal-test-stripe-secret-key --project $P
gcloud secrets versions destroy <OLD_VERSION> --secret=ownterminal-test-stripe-secret-key --project $P
gcloud run deploy ownterminal-backend-test --image=<CURRENT_IMAGE> --region=europe-west2 --project=$P   # new instances read :latest
```

There is no API token secret: the app signs in with the phone's key.

## One-time setup (already done; for rebuilding from scratch)

The organisation enforces "no automatic roles for default service accounts", so every job has its own service account.
In order: enable APIs (`run`, `artifactregistry`, `secretmanager`, `cloudbuild`, `billingbudgets`, `cloudbilling`,
`iam`, `cloudresourcemanager`); `gcloud config set billing/quota_project
YOUR_PROJECT_ID`; create the Artifact Registry repo + cleanup policy, staging bucket (`--uniform-bucket-level-access
--public-access-prevention`, lifecycle `infra/staging-lifecycle.json`), the service accounts and bindings listed in the table above,
and the budget:

```bash
gcloud billing budgets create --billing-account=$(gcloud billing accounts list --format="value(name)" --limit=1) --display-name="ownterminal £1 (email alerts)" \
  --budget-amount=1GBP --filter-projects=projects/YOUR_PROJECT_ID \
  --threshold-rule=percent=0.5 --threshold-rule=percent=1.0 --threshold-rule=percent=5.0
```

(No Pub/Sub rule: the default notification goes to billing admins by email.)

Optional, the kill switch (not deployed today). It also needs the APIs `pubsub`, `cloudfunctions` and `eventarc`; the
Pub/Sub topic `budget-alerts`; `--notifications-rule-pubsub-topic=projects/YOUR_PROJECT_ID/topics/budget-alerts` on the
budget; and a service account `budget-killswitch` with a custom role `ownterminalKillSwitch` (list/get Cloud Run
services, get/set their IAM policy). The function (from `infra/budget-killswitch`):

```bash
P=YOUR_PROJECT_ID; R=europe-west2; SA=iam.gserviceaccount.com
gcloud functions deploy budget-killswitch --gen2 --runtime=python313 --region=$R --project=$P --source=. \
  --entry-point=on_budget --trigger-topic=budget-alerts \
  --service-account=budget-killswitch@$P.$SA --trigger-service-account=budget-killswitch@$P.$SA \
  --build-service-account=projects/$P/serviceAccounts/ownterminal-builder@$P.$SA \
  --docker-repository=projects/$P/locations/$R/repositories/ownterminal \
  --no-allow-unauthenticated --max-instances=1 --memory=256Mi \
  --set-env-vars=TARGET_PROJECT=$P,TARGET_REGION=$R,SERVICE_PREFIX=ownterminal-backend-,KILL_AT_FRACTION=1.0
gcloud run services add-iam-policy-binding budget-killswitch --region=$R --project=$P \
  --member=serviceAccount:budget-killswitch@$P.$SA --role=roles/run.invoker
```

Gotchas met: the trigger needed `roles/eventarc.eventReceiver` on the function's SA, and
`roles/serviceusage.serviceUsageConsumer` on the Cloud Functions service agent
(`service-PROJECT_NUMBER@gcf-admin-robot.iam.gserviceaccount.com`).

Backend service: secrets created with `--replication-policy=user-managed --locations=europe-west2 --data-file=-`
(piped from `backend/.env`). The service is **private** from the first deploy. Its auth settings need its URL, which
exists only after that deploy, so it takes two steps: step 1 sets a placeholder audience (the backend refuses to start
without an auth method), step 2 the real one. `T=test`; for live `T=live`, and add `,ALLOW_LIVE_KEYS=true` to step 1's
`--set-env-vars` (a second `--set-env-vars` would replace the first).

```bash
P=YOUR_PROJECT_ID; R=europe-west2; SA=iam.gserviceaccount.com; T=test
# 1. Deploy, private (no allUsers).
gcloud run deploy ownterminal-backend-$T --image=$IMG --region=$R --project=$P \
  --service-account=ownterminal-backend-$T@$P.$SA \
  --set-secrets=STRIPE_SECRET_KEY=ownterminal-$T-stripe-secret-key:latest,STRIPE_LOCATION_ID=ownterminal-$T-stripe-location-id:latest \
  --min-instances=0 --max-instances=2 --cpu=1 --memory=512Mi --timeout=30 --cpu-boost \
  --ingress=all --no-allow-unauthenticated --labels=app=ownterminal,env=$T \
  --set-env-vars=AUTH_AUDIENCE=https://placeholder.invalid,ALLOWED_INVOKERS=ownterminal-$T-invoker@$P.$SA
# 2. Its URL as the token audience (the https://<service>-<project number>.<region>.run.app form, which the app
#    calls), and the invoker service account as the only allowed caller. --update-env-vars keeps the others.
U=$(gcloud run services describe ownterminal-backend-$T --region=$R --project=$P \
  --format='value(metadata.annotations."run.googleapis.com/urls")' | python3 -c 'import json, sys; print(json.loads(sys.stdin.read())[0])')
echo "$U"   # check: https://ownterminal-backend-$T-PROJECT_NUMBER.europe-west2.run.app
gcloud run services update ownterminal-backend-$T --region=$R --project=$P \
  --update-env-vars=AUTH_AUDIENCE=$U,ALLOWED_INVOKERS=ownterminal-$T-invoker@$P.$SA
```

Then the phone side (see "How access works"): `infra/device-auth.sh setup $T` (pool and invoker service account),
`infra/mode.sh enrol $T [IP:PORT]` (the phone's key), and `infra/mode.sh open $T` (lets the invoker service account
call the backend).

## Release app

### Keystore

a `.jks` file, for example `~/ownterminal-keys/ownterminal-release.jks` (PKCS12, alias `ownterminal`, RSA 4096, valid ~27 years), outside the repo.
`android/release.sh` prints the signing certificate's SHA-256 after each build; note it down.
**The password is not stored anywhere on the development machine**; it is typed for each release build. Keep the `.jks` file and the
password backed up separately (e.g. password manager + USB stick). Without both, updates can't be installed over the
existing app: it would have to be uninstalled, which clears its saved data.

### Build

`android/local.properties` (gitignored) needs `release.backend.url`, the phone sign-in settings
`release.auth.provider`, `release.auth.issuer` and `release.auth.invokerSa` (the test pool's; live builds use
`release.live.*`, see `android/local.properties.example` and `docs/dev-setup.md` "Phone sign-in"), `release.storeFile`,
`release.keyAlias`; `release.stripe.locationId` defaults to `stripe.locationId`. No API token: the app has none. After
installing a build on a phone for the first time, enrol its key (`infra/mode.sh enrol test`). Then, **in your own
terminal**:

```bash
android/release.sh
```

It asks for the keystore password, checks it, runs the unit tests and builds
`android/app/build/outputs/apk/release/app-release.apk` (R8 on, physical reader only, HTTPS-only), and prints the
signing certificate. A plain `./gradlew assembleRelease` refuses to build. Bump `versionCode` in
`android/app/build.gradle.kts` for each release you install over an older one.

### Install on the phone

Wireless debugging on the phone (see `docs/dev-setup.md`), then:

```bash
adb install -r android/app/build/outputs/apk/release/app-release.apk
```

`-r` keeps the app's data (including a saved unfinished payment). The debug app (`uk.ownterminal.app.debug`) is a separate
app and can be removed with `adb uninstall uk.ownterminal.app.debug` before the phone is handed over.

## Live service (Phase 6, optional)

`ownterminal-backend-live` is created only after the owner approves going live. It is a separate private service with its
own SA `ownterminal-backend-live@…`, its own two secrets (`ownterminal-live-*`, live restricted key piped from
`backend/.env.live`), `ALLOW_LIVE_KEYS=true`, and the same `AUTH_AUDIENCE`/`ALLOWED_INVOKERS` settings as test, with the
live URL and `ownterminal-live-invoker@…`. Phones are enrolled with `infra/mode.sh enrol live`, and the service is opened
with `infra/mode.sh open live`. Phones that aren't enrolled can't connect: there is no static token and no public access.
