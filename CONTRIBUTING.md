# Contributing to Own Terminal

Thank you for helping. This file is short on purpose.

## Build and test

See [`docs/dev-setup.md`](docs/dev-setup.md) for the toolchain and how to run everything. In short:

```bash
cd android && ./gradlew testDebugUnitTest verifyRoborazziDebug
cd backend && ./gradlew test
```

Please run the tests before you open a pull request. If you change a screen, re-record the screenshots with
`./gradlew recordRoborazziDebug` and look at the new images.

## License

Your contributions are licensed under the Apache License 2.0, the same as the project (inbound = outbound, section 5
of the license). Do not contribute code you do not have the right to license that way.

## Rules

- **Test mode only.** Never use live Stripe keys or take real payments from development or tests.
- **Never commit secrets:** `.env` files, `local.properties`, keystores, API tokens, Stripe keys.
- **No personal data in the repo:** no real names, email addresses, device serials or phone models, network
  addresses, cloud project ids, or real PaymentIntent ids. Use placeholders.

## Signed commits are required

Every commit on `main` must be signed with a key that is registered on the author's GitHub account as a **signing**
key, and the commit email must be a verified email on that account. Unsigned commits will not be merged.

Set up SSH signing:

```bash
ssh-keygen -t ed25519 -a 100 -C "you@example.com signing" -f ~/.ssh/id_ed25519_signing
git config gpg.format ssh
git config user.signingkey ~/.ssh/id_ed25519_signing.pub
git config commit.gpgsign true
git config tag.gpgsign true
```

Then:

1. Add the public key on GitHub: Settings, SSH and GPG keys, New SSH key, key type **Signing key**.
2. To verify signatures locally, create an allowed-signers file:

   ```bash
   echo "you@example.com $(cat ~/.ssh/id_ed25519_signing.pub)" >> ~/.config/git/allowed_signers
   git config --global gpg.ssh.allowedSignersFile ~/.config/git/allowed_signers
   ```

3. Check a commit: `git log --show-signature -1`.

A hardware key (`ssh-keygen -t ed25519-sk`) is even better, because the private key cannot be copied off the device.
GPG signing is also accepted if you prefer it.

## AI-assisted commits

If an AI tool helped write a commit, add a `Co-Authored-By:` trailer naming the tool, for example
`Co-Authored-By: Name of the tool <noreply@example.com>`. You are still responsible for the change and must sign it.
