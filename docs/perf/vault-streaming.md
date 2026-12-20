# Vault Streaming Benchmark (M1)

ROADMAP.md M1 acceptance: "benchmark of the vault streaming path recorded".

## What is measured

`core/storage/src/androidTest/kotlin/nook/core/storage/VaultBenchmark.kt`, opt-in:

```
adb shell am instrument -w -e nook.benchmark true -e class nook.core.storage.VaultBenchmark \
  nook.core.storage.test/androidx.test.runner.AndroidJUnitRunner
```

- 256 MiB of random bytes, streamed through 64 KiB buffers.
- **Baseline**: the same bytes written to a plain file with one fsync, then read back. This separates storage cost from
  crypto cost.
- **Vault write**: `AttachmentVault.write`, which covers AES-256-GCM-HKDF streaming encryption (Tink, 64 KiB segments),
  SHA-256 of the plaintext, fsync and atomic rename.
- **Vault read**: `openStream`, a full sequential decrypt.
- **Seek**: `openSeekable`, then 64 random 256 KiB reads (a player scrubbing).

## Results

### Run 1: 2026-12-21

Environment: Android emulator (Medium_Phone_API_36.1, x86_64, swiftshader), host Intel Core i7-12650H, Windows 11.

| Metric | Run 1 | Run 2 | Run 3 |
|---|---|---|---|
| Baseline write (MiB/s) | 675.0 | 831.4 | 754.4 |
| Baseline read (MiB/s) | 1395.2 | 1635.7 | 1058.5 |
| Vault write (MiB/s) | 270.8 | 343.7 | 345.9 |
| Vault read (MiB/s) | 336.4 | 237.9 | 260.9 |
| Seek, ms per 256 KiB read | 1.05 | 0.98 | 1.11 |

### Reading the results

- The vault runs at about 35 to 45 percent of raw file speed on this host. That is far above what any Nook use case
  needs:
  - 4K playback needs well under 10 MiB/s.
  - Importing a 1 GiB video takes about 3 to 4 seconds at these rates.
- Seeking costs about 1 ms per 256 KiB read, so scrubbing is not limited by decryption.
- Memory stays bounded at one 64 KiB segment plus one 64 KiB buffer, whatever the file size.

### Limits of these numbers

- **These are emulator figures on a desktop CPU with AES-NI.** They are not phone figures.
- On ARMv8 phones Tink uses the platform AES-GCM provider (Conscrypt), which uses the ARMv8 crypto extensions. Throughput
  there is expected to be lower, but still far above playback needs. **This is not yet verified.**
- Run the same command on the reference device matrix before M6, and add those results here.

## Follow-ups

- Record a run on a physical mid-range phone and a low-end phone (ROADMAP M6 relies on this path).
- Measure the cost of `PRAGMA cipher_memory_security = ON` on database write throughput, so the decision has numbers
  behind it. This belongs with the M5 500,000-message fixture.
