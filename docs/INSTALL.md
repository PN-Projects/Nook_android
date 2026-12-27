# Installing Nook

This guide is for you, the partner who was sent a link to Nook. It shows how to install it, and how to check that
the copy you have is the real one before you trust it with anything private. Nook isn't on the Play Store, so this
check is worth the five minutes.

> Nook is early software and hasn't had an independent security audit yet. Read "What works today" in the
> README before you rely on it.

## 1. What you need

- An Android phone with **Android 8.0 or newer**.
- Your partner, with Nook on their phone too. You pair the two phones once, and after that Nook only ever talks to
  that one phone.
- Optional, for the strongest check: a computer with the Android SDK build-tools (for `apksigner`).

## 2. Download the right file

Open the [latest release](https://github.com/PN-Projects/Nook_android/releases/latest) and download **one** of these:

| File | Pick it when |
|---|---|
| `Nook-<version>-universal.apk` | You aren't sure. It works on every supported phone. |
| `Nook-<version>-arm64-v8a.apk` | Your phone is from the last several years (almost all are 64-bit ARM). Smaller download. |
| `Nook-<version>-armeabi-v7a.apk` | An older 32-bit phone. |
| `Nook-<version>-x86_64.apk` | An emulator on a computer. |

All of them are the same app, signed with the same key. If you pick one your phone can't run, Android says it can't
be installed; nothing breaks. The 32-bit `armeabi-v7a` APK may install on a 64-bit phone that still runs 32-bit apps,
where it works but more slowly. Either way the next update inside the app switches to the right file for your phone
by itself.

Download only from that release page. A copy someone sends you in a chat or by email could be anything.

## 3. Check that the download is intact (SHA256SUMS)

The release page also has `SHA256SUMS.txt`. It lists a checksum for every file on the page, so you can see that the
file arrived whole and unchanged. It does not prove who made the file: for that, see step 4.

On a computer, put the APK and `SHA256SUMS.txt` in the same folder, then:

- **Linux:** `sha256sum --check --ignore-missing SHA256SUMS.txt`
- **macOS:** `shasum -a 256 --check --ignore-missing SHA256SUMS.txt`
- **Windows (PowerShell):** `(Get-FileHash .\Nook-<version>-universal.apk -Algorithm SHA256).Hash.ToLower()`, then
  find the same value next to the file's name in `SHA256SUMS.txt`.

Linux and macOS print `OK` next to the file name. Any other result means the download is damaged or changed: delete
it and download it again from the release page.

## 4. Check who signed it (the fingerprint)

Every official Nook APK is signed with one key. Its certificate SHA-256 fingerprint is:

```
c5616f5d3a5c439e240c8272617f5f591fe64e010c58cc18db4127e074d8313d
```

The same value is in [SECURITY.md](../SECURITY.md) and on every release page. Check that all three agree.

All three come from the same place, Nook's GitHub repository: someone who took over that repository or account could
change all three together. So also compare it once with a copy that did not come from there, for example the
fingerprint your partner reads to you on a call from their installed Nook (Settings > About this copy), or one you
received earlier through another channel.

### Before installing: with apksigner (strongest)

`apksigner` comes with the Android SDK build-tools (in `<sdk>/build-tools/<version>/`). Run:

```
apksigner verify --print-certs Nook-<version>-universal.apk
```

Look for this line, and compare every character:

```
Signer #1 certificate SHA-256 digest: c5616f5d3a5c439e240c8272617f5f591fe64e010c58cc18db4127e074d8313d
```

There must be exactly one signer (`Number of signers: 1` with `--verbose`). If the value differs, or `apksigner`
reports an error, **don't install it**. Tell your partner, and download again from the release page.

### After installing: in the app

Open Nook, then **Settings → About this copy**. It shows the signing certificate of the copy that is running, in
groups of four characters (`c561 6f5d 3a5c …`), and says **"Signed with the official Nook release key."** when it
matches.

This is a convenience, not a replacement for the check above: a copy that isn't Nook's could print anything on its
own screen. Its value is in catching a mix-up, for example a test build installed by mistake.

### Why this only matters once

Android remembers the key that signed an app. Every later update must be signed with the same key, or Android
refuses to install it, and Nook's own updater checks the key again before it hands an update to Android. So the
first install is the one to check carefully.

## 5. Install

1. Open the downloaded APK on your phone.
2. Android asks once whether your browser or file manager may install apps. Allow it for this install. You can turn
   it off again afterwards in Android's settings ("Install unknown apps").
3. Open Nook and follow the steps. It makes this phone's keys and locks with your phone's own screen lock, then
   offers to pair.

## 6. Pair with your partner

One of you invites, the other joins, either by scanning a QR code side by side or by sending the invitation through
another app. Then both phones show a few words. Compare them with each other, out loud on a call or in person. Tap
"It matches" only if every word is the same on both phones; otherwise tap "It does not match" and nothing is saved. That comparison is what makes sure no one sits in the
middle.

## 7. Optional: a plain app icon

In **Settings → Quick lock and discretion → Plain app icon**, Nook can show itself on your home screen under a
plain name with a plain icon instead of its own. It opens exactly the same app. Some home screens remove the
shortcut when this changes, so you may need to add it to your home screen again.

## 8. Updates

Official releases can check for new versions once a day. Nook asks first, and you can change it in **Settings →
App updates**. An update is downloaded only when you tap **Update**, checked against its checksum and the signing
key, and then Android asks you to confirm.

## If something doesn't match

Don't install, and don't pair. Delete the file, tell your partner, and download it again from the release page. If
the fingerprint on the release page itself differs from the one in this guide and in SECURITY.md, something is
wrong with the page: report it as described in SECURITY.md.
