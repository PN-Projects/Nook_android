---
name: secure-crypto-storage
description: Implement or modify cryptography, key management, pairing secrets, the SAS, the encrypted database, the attachment vault, app lock, backup export and wipe in Nook. Use for any change in core:crypto or core:storage or anything handling secrets.
---

# Secure Crypto and Storage Playbook

## Read first
docs/SECURITY_AND_THREAT_MODEL.md (all), docs/DATA_MODEL.md.

## Rules
- Compose vetted libraries only; never invent primitives or protocols beyond the documented design.
- Secrets live in dedicated closable types that zero memory, hide their contents from string conversion, and refuse serialization.
- Constant-time comparison for secrets and authenticators.
- All randomness from the secure random source behind an interface, with a seeded fake for tests.
- Nonce and counter management: per-direction monotonic counters, new key epoch per connection, tests that prove no reuse across reconnects and restarts.

## Procedure
1. Identity: generate at first run; wrap private keys with a Keystore key (hardware-backed, StrongBox when present); store only wrapped blobs.
2. Derivations: use domain-separated labels for every derived key (pair topic, room topic, session keys, SAS, backup key); freeze test vectors for each.
3. Database: random 256-bit key wrapped by the Keystore; optional authentication-required wrapping key; open with the encrypted engine; verify encryption by an instrumented test that reads the raw file.
4. Attachments: stream through a bounded buffer using streaming AEAD; per-file random key stored in the database; random file names; overwrite then delete on removal.
5. Lock: lock on background after the configured delay; clear in-memory keys and caches on lock; require fresh authentication to unwrap when configured.
6. Backup: passphrase through Argon2id with conservative parameters; authenticated container with version header; restore validates everything before replacing any data; atomic swap.
7. Wipe: delete keys first, then database and files (overwrite then remove), clear preferences, confirm nothing remains by test.

## Checklist
- No secret in logs, exceptions, crash records, or notifications.
- Known-answer tests and property tests exist for every new derivation.
- Storage operations typed-error on failure and never leave partial files.
- Failure to decrypt leads to a safe error state, never to plaintext fallback.

## Pitfalls
Reusing a nonce after a crash; storing derived keys unwrapped; leaving temporary plaintext files during transfers or exports; comparing authenticators with ordinary equality; catching and ignoring authentication failures.
