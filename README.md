<div align="center">

# Nook

### A private space for just the two of you.

Calls, chat, a private photo vault and movie nights, shared between two phones and no one else.

[![Latest release](https://img.shields.io/github/v/release/PN-Projects/Nook_android?label=download&color=c2185b)](https://github.com/PN-Projects/Nook_android/releases/latest)
![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3ddc84)
[![License: AGPL-3.0](https://img.shields.io/badge/license-AGPL--3.0-blue)](LICENSE)
![Free, no ads](https://img.shields.io/badge/free-no%20ads-success)

*Made with ♥ by **PN-Projects***

</div>

---

## 💞 What is Nook?

Nook is a free app for couples. You install it on your phone, your partner installs it on theirs, and you pair
the two phones once. After that, Nook connects only those two phones.

- **No accounts.** No phone number, no email, no sign-up.
- **No company in the middle.** Your phones talk to each other directly. Nothing you share is stored on a server.
- **No ads and no tracking.** Nook doesn't collect analytics or usage data, and it never shows ads.

## 🚧 What works today

Nook is **early and still being built**. This version has the foundation:

| | |
|---|---|
| 🔐 **App lock** | Nook opens only after your PIN or fingerprint. |
| 🤝 **Pairing** | Pair your phone with your partner's using an invitation. |
| 🗣️ **Safety words** | You both check four matching words, so you know you're really connected to each other. |
| 🗄️ **Encrypted storage** | Everything Nook keeps on your phone is encrypted. |
| 🔄 **Updates** | Nook can tell you when a new version is out and install it for you. |

**Coming next:** voice and video calls, chat, a private vault for photos and videos, watching movies together,
and more. Each one will arrive in a normal update.

> [!IMPORTANT]
> Nook hasn't had an independent security audit yet. Please don't rely on it for anything sensitive until
> version 1.0.

## 📥 Install

1. On your phone, open the [**latest release**](https://github.com/PN-Projects/Nook_android/releases/latest).
2. Download the file whose name ends in `-universal.apk`.
3. Open it. Android asks once whether your browser or file manager may install apps: allow it.
4. Your partner does the same on their phone. You both need **Android 8.0 or newer**.

Nook isn't on the Play Store. Download it only from this page. Want to make sure your copy is genuine? The
[install guide](docs/INSTALL.md) walks you through it: which file to pick (the release also has smaller APKs for
each kind of phone), the checksums, the signing fingerprint, and **Settings → About this copy** in the app. See also
[how to check a download](SECURITY.md#check-that-a-download-is-genuine).

## 🔄 Updates

Nook can check for new versions once a day. The first time, it asks whether you want that, and you can change
your mind any time in **Settings → Updates**.

When an update is ready, Nook shows it inside the app and downloads it only when you tap **Update**. Before
anything is installed, Nook checks that the update really comes from us, and Android asks you to confirm. If
something doesn't match, Nook refuses the update and tells you.

The check goes to GitHub, where Nook is published. GitHub can see your internet address and which version of
Nook you have, but nothing you share in Nook.

## 🔒 Your privacy, in plain words

- Only your partner's phone can read what you share. Anything that helps the two phones find each other only
  passes along scrambled data.
- Nook keeps no copy of your things anywhere else: no cloud, no backups, no gallery.
- Private screens can't be captured by screenshots or screen recording.
- Nook connects only to a short, fixed list of internet services. Every new version is checked to make sure it
  stays that way.

**What Nook can't do.** It can't protect a phone that already has spyware on it. It can't stop someone from
filming the screen with another device. It also can't hide from your internet provider that your two phones
are connected. The full details are in our [security notes](docs/SECURITY_AND_THREAT_MODEL.md).

## ❓ Questions

**Is Nook really free?** Yes. No ads, no subscriptions and no in-app purchases. It's open source, so anyone can
check what it does.

**Can I use it with more than one person?** No. Nook is built for exactly two people.

**What if I lose my phone?** Nook is locked with your PIN or fingerprint. Restoring your history from your
partner's phone is planned for a later version.

**Does it work on iPhone?** Not at the moment. Nook is Android only.

## 💬 Help and feedback

- Found a bug or have an idea? [Open an issue](https://github.com/PN-Projects/Nook_android/issues/new/choose).
  Please don't include real messages, photos or invitation text.
- Found a security problem? Please [report it privately](SECURITY.md) instead.

## 🛠️ For developers

Nook is open source, and contributions are welcome. Start with [CONTRIBUTING.md](CONTRIBUTING.md). The full
specification is in [docs/](docs), and how releases are built and signed is in
[docs/RELEASING.md](docs/RELEASING.md).

## 📄 License

Nook is free software under the [GNU Affero General Public License v3.0 or later](LICENSE).
