# Phone sign-in: setting up, enrolling and revoking phones

For the merchant or whoever hosts the backend. Placeholders: `<project>`, `<target>` (`test` or `live`), `<kid>` (a
phone's key id). Commands run in your own terminal on the computer that has `infra/ownterminal.conf` (copy
`infra/ownterminal.conf.example`). The details and Google names are in [deploy.md](deploy.md).

## How sign-in works

There is no password or shared secret in the app. Each phone makes its own key inside the Android Keystore (it never
leaves the phone). The app signs a short note with it, swaps the note at Google for a Google ID token, and sends that
token to the payment server. Google lets a request through only if the token belongs to the allowed invoker service
account; everything else is refused before it reaches the server and is not billed. The token lasts about an hour and
is renewed in the background.

## One-off: set up the pool

```bash
infra/device-auth.sh setup test    # or live (asks first)
```

This creates the pool and the invoker service account for that target; running it again changes nothing. The backend
service itself must be private and have `AUTH_AUDIENCE` and `ALLOWED_INVOKERS` set (deploy.md, "One-time setup").

## Enrol a phone

Install the app, open it once (this creates the key), then:

```bash
infra/mode.sh enrol <target> [IP:PORT]      # reads the key over adb (Wireless debugging) and asks before allowing it
infra/mode.sh open <target>                 # lets the invoker service account call the server
```

The new phone works about 70-90 seconds after `enrol` finishes. Enrolling the same phone twice changes nothing.
**At most 8 phones per target** (Google's limit); a 9th is refused.

### From a new computer

Enrolling needs no Android build and no Stripe key, only `git`, `python3`, `adb` and `gcloud` (Linux, or WSL on Windows):

```bash
git clone <this repository> && cd <the folder>
cp infra/ownterminal.conf.example infra/ownterminal.conf     # then set PROJECT=<project> in it
gcloud auth login                                    # the Google account that owns the project
infra/mode.sh devices live                           # check: lists the enrolled phones
```

On the phone: install the release APK and open the app once. Then turn on Developer options → Wireless debugging (same
Wi-Fi as the computer) and choose "Pair device with pairing code":

```bash
adb pair IP:PAIRING_PORT                             # the address and code in the pairing window
infra/mode.sh enrol live IP:PORT                     # the other port, on the main Wireless debugging screen
adb disconnect                                       # before the next phone
```

## List and revoke

```bash
infra/mode.sh devices <target>              # enrolled keys, whether each may sign in, slots used (max 8)
infra/mode.sh revoke <target> <kid>         # remove one phone (asks first; live: type 'revoke live')
infra/mode.sh status                        # is each backend OPEN, CLOSED or PUBLIC
```

After `revoke`, Google refuses new tokens for that phone within seconds, but **a token it already holds works for up to
1 hour**. A revoked phone also **keeps the Stripe reader session it already has** until the app restarts or the reader
reconnects; revoking stops new connections, not a connected reader. To cut every phone off
from the server at once, use the emergency stop below.

## Emergency stop

```bash
infra/mode.sh close <target>                # nobody can call the server; closing live asks you to type 'close live'
infra/mode.sh open <target>                 # undo
```

Phones see "Our payment server isn't working" until you open it again (about 1.5 minutes either way).

## Lost, replaced or reinstalled phones

- **Lost or replaced phone:** `revoke` its key (this also frees its slot), then enrol the new phone.
- **Uninstalling the app or "Clear storage" deletes the phone's key.** The phone then makes a new key and shows that it
  isn't set up; enrol it again, and revoke the old key.
- Enrolling needs the phone connected over adb (USB or Wireless debugging); turn Wireless debugging off afterwards.

## Timings

Opening or closing a service: about 1-1.5 minutes. A new phone: about 70-90 seconds after `enrol`. Revoke: new tokens
refused within seconds; tokens already issued up to 1 hour.
