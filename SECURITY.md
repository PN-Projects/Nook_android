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

## Check that a download is genuine

Official releases are signed with one key. Its certificate SHA-256 is:

Release signing certificate SHA-256: `c5616f5d3a5c439e240c8272617f5f591fe64e010c58cc18db4127e074d8313d`

To check an APK before the first install, run `apksigner verify --print-certs Nook-<version>-<abi>.apk` (from
the Android SDK build-tools; every APK of a release, universal or per ABI, carries the same signer). The line `Signer #1 certificate SHA-256 digest` must show exactly this value. The
`SHA256SUMS.txt` file on the release page proves only that the download is intact, not who made it. After the first
install, Android and Nook's updater check the signature of every update for you. In the app, Settings → About this
copy shows the signing certificate of the running copy (a convenience: a copy that isn't Nook's could show anything).
[docs/INSTALL.md](docs/INSTALL.md) walks through every step. Each release also attaches a CycloneDX software bill of
materials (`Nook-<version>-sbom.cdx.json`) of its release build.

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
- `main` accepts changes only through pull requests that pass three required checks and are approved by a code
  owner. Administrators can bypass that ruleset through a pull request, which skips both the review and the
  required checks. The bypass exists because a lone maintainer can't approve their own pull requests.
- The release pipeline re-runs the full `verify` gate on the released commit, in the same job that signs. It doesn't
  re-run the Version guard, and it runs `verify` as defined on `main`, so a change merged
  through the bypass could alter it. Required reviewers on the `release` environment would close this gap. They are
  not enabled yet: see ADR-056.
- Release tags (`v*`) are protected by a ruleset with no bypass list: no one can update or delete them, not even
  administrators, while the ruleset is active.
- The signing key is kept in the encrypted secrets of the `release` environment, which only workflows running on
  `main` can read, and in the maintainer's offline backup. The key is created on the maintainer's workstation, and
  the upload script tells the maintainer to remove that copy once the backup exists.
- The certificate's SHA-256 is pinned in `config/release/signing-cert-sha256.txt`. The pipeline refuses to publish an
  APK signed by any certificate other than the one committed there on `main`.
- The key is decoded only in the release job, outside the source tree, and deleted afterwards. Gradle signs the APK
  in that job, so the key is present while the build and its dependencies run. Dependency checksums are verified
  and no shared build cache is used, which limits but does not remove this risk ([ADR-058](docs/DECISIONS.md)).
- Ordinary local builds are signed with a separate key, so they cannot update an official install. A maintainer can
  build an officially signed APK locally only with the official key restored from the offline backup.
- Every release publishes `SHA256SUMS.txt` and states the signing certificate's SHA-256, which is also shown above.
- The app verifies an update before it asks you to install it:
  - the size and SHA-256 from the release manifest;
  - the package name and the version;
  - that it is signed by the same key as the installed app.
- Android enforces the signature check again when it installs, and you always confirm installs yourself.
- If the signer differs, the app refuses the update and treats it as a security event.

Known residual risks are listed in ADR-056 and ADR-057: maintainer account compromise, unrestricted tag creation,
and a manifest that is authenticated only by TLS.
