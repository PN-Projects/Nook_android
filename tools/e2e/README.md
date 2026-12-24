# Two-phone end-to-end run and egress gate

`run.py` drives two Android emulators through Nook's pairing flow over the real public MQTT brokers, using adb and
uiautomator. It also runs the **egress gate** (ADR-054): while the scenarios run, it watches every socket the app's
UID holds on both phones and fails if any endpoint is outside `config/egress/allowlist.txt`.

This is test tooling. It is never shipped and has no part in the app build.

## What it checks

| Scenario | Checks |
|---|---|
| `install` | Exact permission set; INTERNET and ACCESS_NETWORK_STATE granted; audio playback capture refused (F4); onboarding |
| `pair` | QR read by an independent decoder; **no autofill session for the invitation field** (F1); both phones reach the comparison; identical safety words; both verified; accessibility (labels, 48 dp) on every pairing screen |
| `call` | A calls, B rings and joins (runtime permission dialogs on first use), both connect over public STUN with the signed handshake, the call runs in the foreground service, B sees A's camera and microphone state, A's hang-up ends B's call and both services stop |
| `chat` | Both phones open Messages and see each other "Here now" over a quiet session without ringing (ADR-065); A's message reaches B and shows Read on A; B's reply reaches A; no safety notice. The message texts join the secrets the `logs` scan looks for |
| `attach` | M6 (ADR-068): A takes a photo with Nook's own camera and sends it; B's phone fetches nothing before the tap, then the photo arrives and opens in the in-memory viewer; neither phone adds anything to the media index; the debug build keeps no plaintext photo in its private files |
| `sticker` | M6A (ADR-070): the starter packs install; A sends a starter sticker from the tray and B receives it with no tap; A resends it from Recent; B saves it to a new pack; A makes a words sticker in the editor and sends it; no plaintext WebP, GIF or JPEG in either phone's private files (debug) and nothing in the media index |
| `logs` | The app UID's log lines since install contain no IPv4, IPv6 or hardware address, invitation, safety words, message text or Netty/HiveMQ line (D3, F9). The release build must log no transport words at all |
| `ring` | M5B (ADR-067): B turns on "Ring when Nook is closed" (the Companion Link runs as a foreground service and Settings shows its health), and a short call seeds the mailbox (its receiving keys exist only while the link is on); B then goes to the home screen. A calls: B's closed Nook shows the neutral "Incoming call" notification from the mailbox (the time after A's tap is reported against the 5 s target), opening Nook rings, and answering joins A's call under post-quantum frame keys. Turning the link off stops it and erases its receiving keys |
| `restore` | M6B part 2a (ADR-072), after `chat`: B's app data is cleared, so it starts again with a new identity. A opens Settings, "Help your partner restore", confirms the danger dialog and its screen lock, and shows a restore code (`NOOKR1:`). B joins with it, and both compare and confirm the safety words. After A's 60-second linger, B shows both chat messages again and "History restored". A shows the permanent identity-change line and "History restored" |
| `negatives` | Used, truncated, non-invitation and own invitations refused; "It does not match" stops both phones and saves nothing |
| `offline` | The joiner, offline, says "Offline." (F2); no false failure during a 20 s outage; recovery under 20 s (F3) |
| `unreachable` | With DNS broken by an unresolvable private-DNS host, the joiner says it cannot reach the helpers (F2); pairing continues once DNS works |
| `block` | A blocked phone's new invitation is refused |
| (always) | Egress gate on both phones from right after installation (before first launch) to the end of the run (F8). Only the brokers' (host, port) pairs from Brokers.kt are allowed. UDP is forbidden until pairing is confirmed; from then on (quiet chat sessions, M5) and during `call`, the STUN endpoints from IceServers.kt, WebRTC's unconnected UDP sockets and libwebrtc's default-route probe (a UDP socket connected to 8.8.8.8:53 or [2001:4860:4860::8888]:53 to learn the local address; connecting sends no packet, per the library source, not verified by capture) are allowed. This window is wider than M4's call-only window, because paired phones with Nook open keep a WebRTC session by design; where those unconnected sockets send is checked by the runtime EgressPolicy and in-process tests, not by this gate. It fails closed if it cannot read /proc/net, its reader stops, or a run that paired never saw a broker |

## Set-up

1. Two emulators, booted, with a screen-lock PIN, animations off and the screen kept on. Google Play or Google APIs
   images both work. Physical phones work for every step except reading the QR code: `FLAG_SECURE` blanks
   device-side screenshots, so the code is read from the emulator's host-side capture.
2. A Python 3.11+ virtual environment with the pinned requirements:

   ```
   python -m venv .venv-e2e
   .venv-e2e/Scripts/python -m pip install --require-virtualenv -r tools/e2e/requirements.txt
   ```

3. Environment variables:
   - `NOOK_E2E_PIN`: the emulators' screen-lock PIN. It is required, and the run reads it only from the environment.
   - For a release run, either the `NOOK_RELEASE_*` signing variables when building (CONTRIBUTING.md, ADR-052), or
     `NOOK_TEST_KS_PASS` set to the password of your local `~/.android/debug.keystore`. With the second, the run
     test-signs a temporary copy of the unsigned release APK. The password is passed to apksigner by variable name and
     never appears on a command line. apksigner runs with `JAVA_HOME`'s JDK: set it to the JDK that created the keystore
     (Android Studio's bundled one), because an older JDK cannot read a newer PKCS12 file.

## Running

```
./gradlew :app:assembleDebug :app:assembleRelease
.venv-e2e/Scripts/python tools/e2e/run.py --build debug
.venv-e2e/Scripts/python tools/e2e/run.py --build release
.venv-e2e/Scripts/python tools/e2e/run.py --build release --scenarios install,pair,logs   # the quick release gate
```

Options:
- `--serials A B` defaults to `emulator-5554 emulator-5556`.
- `--apk` installs a specific file.

The run reinstalls the app, which deletes its data on both devices.

The run prints a line per check and writes `build/e2e/report-<build>.md`. It exits 0 only when every check passed.

## Secrets

Invitations and safety words are test secrets, but the run still treats them as secrets:
- They stay in memory and are never printed. Screen text in failure messages has them removed.
- The QR image is written to a private temporary directory and deleted as soon as it has been read.
- UI dumps go to shell-private /data/local/tmp, never shared storage.
- `adb shell input text` does put the invitation on the device and host command lines while it types; use test devices only.
- The only thing done with them is checking that they never appear in the app's log.

## Limits

- **Sampling.** The egress gate reads `/proc/net` about five times a second, so a connection that opens and closes
  within roughly 200 ms can be missed. The broker connections are long-lived and always seen. The runtime
  EgressPolicy and the idle-traffic smoke test are the other layers.
- **Matching by address.** The gate matches endpoints by the addresses the host machine resolves for the broker names,
  plus the port. An unknown address triggers a fresh lookup before it counts as a violation.
- **DNS.** Android charges the resolver's sockets to the app's UID, so the gate sees DNS queries. They are allowed only to
  the resolvers the device reports (`dumpsys connectivity`); DNS to any other address fails the run. The names looked up
  are not visible.
- **Device settings.** `offline` and `unreachable` change Wi-Fi, mobile data and private DNS on phone B. The run
  restores their previous values. A private-DNS change left by an interrupted run is undone at the next start. Run it
  on test devices only.
- **Requirements.** The requirements are pinned by version, not by hash.
- **Copy changes.** The scenarios find screens by their English text. When copy in `feature:pairing` or
  `feature:onboarding` changes, update `nook_e2e/flows.py` to match.
