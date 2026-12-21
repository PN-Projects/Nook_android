# Security policy

Nook handles the most private data two people share, so security reports get priority over everything else.

## Reporting a vulnerability

**Please do not open a public issue.** Report privately through GitHub:
[Security → Report a vulnerability](https://github.com/PN-Projects/Nook_android/security/advisories/new).

Include the version (Settings → Updates), the device and Android version, the steps to reproduce and the impact you
expect. Do not include anyone's real messages, media, invitation text or addresses; a description or a test pair
is enough.

What to expect:

- An acknowledgement within 7 days.
- An assessment, and a fix plan for confirmed issues, as soon as we can. Nook is a small volunteer project, so we
  cannot promise fixed timelines.
- Credit in the release notes if you would like it.
- Fixes ship as a normal release. Installed copies are offered the update in the app.

## Supported versions

Only the latest release is supported. Nook is pre-1.0 and has had **no independent security audit**. The threat
model is [docs/SECURITY_AND_THREAT_MODEL.md](docs/SECURITY_AND_THREAT_MODEL.md). Its section 3 lists what Nook does
not defend against, for example a fully compromised phone or a partner who records the screen with another device.

## In scope

- Cryptography: pairing, safety numbers, the ratchets, the session layer and the encrypted storage.
- Any network contact outside the egress allowlist in [config/egress/allowlist.txt](config/egress/allowlist.txt).
- Private content reaching logs, notifications, recents, backups, shared storage or caches.
- The in-app updater ([core/update](core/update)): installing anything that is not an official release signed with
  Nook's key.
- The release pipeline ([.github/workflows](.github/workflows)): anything that lets a pull request or fork
  influence a signed release.

## How releases are protected

- Releases are built, verified and signed only by CI, from `main` ([ADR-056](docs/DECISIONS.md)).
- `main` accepts changes only through pull requests that pass every required check, and a code owner must approve
  them. Administrators can bypass the review, which a lone maintainer needs.
- The release pipeline re-runs the full `verify` gate on the released commit before anything is signed. That gate is
  the one defined on `main`, so a change merged through the bypass could alter the gate itself. Required reviewers
  on the `release` environment would close this gap. They are not enabled yet: see ADR-056.
- Release tags (`v*`) are protected by a ruleset with no bypass list: no one can update or delete them, not even
  administrators, while the ruleset is active.
- The signing key is kept in the encrypted secrets of the `release` environment, which only workflows running on
  `main` can read, and in the maintainer's offline backup. The key is created on the maintainer's workstation, and
  the upload script tells the maintainer to remove that copy once the backup exists.
- The certificate's SHA-256 is pinned in `config/release/signing-cert-sha256.txt`, and the pipeline refuses to publish
  an APK signed by any other certificate.
- The key is decoded only in a signing job that checks out no repository code and runs only `zipalign` and
  `apksigner`, and it is deleted afterwards.
- Local builds are signed with a separate key, so they cannot update an official install.
- Every release publishes `SHA256SUMS.txt` and states the signing certificate's SHA-256. The fingerprint is also in
  the README, so you can check a first install with `apksigner verify --print-certs`.
- The app verifies an update before it asks you to install it:
  - the size and SHA-256 from the release manifest;
  - the package name and the version;
  - that it is signed by the same key as the installed app.
- Android enforces the signature check again when it installs, and you always confirm installs yourself.
- If the signer differs, the app refuses the update and treats it as a security event.

Known residual risks are listed in ADR-056 and ADR-057: maintainer account compromise, unrestricted tag creation,
and a manifest that is authenticated only by TLS.
