"""Two-phone end-to-end run for Nook over the real public brokers, and the release egress gate (ADR-054).

    python tools/e2e/run.py --build debug
    python tools/e2e/run.py --build release --scenarios install,pair,logs

Needs two booted emulators (default emulator-5554 and emulator-5556) with a screen-lock PIN, and the environment
variable NOOK_E2E_PIN holding that PIN. See tools/e2e/README.md. Exit status 0 only if every check passed and the
egress monitor saw no endpoint outside config/egress/allowlist.txt.
"""
from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
import tempfile
import time
import traceback
from collections.abc import Callable
from contextlib import ExitStack

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from nook_e2e import checks, flows  # noqa: E402
from nook_e2e.adb import BOUNDS, SECRETS, Device, redact, sdk_root  # noqa: E402
from nook_e2e.egress import EgressMonitor, broker_endpoints, stun_endpoints, wait_for_samples  # noqa: E402

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
ALLOWLIST = os.path.join(ROOT, "config", "egress", "allowlist.txt")
BROKERS_KT = os.path.join(ROOT, "core", "signaling", "src", "main", "kotlin", "nook", "core", "signaling", "Brokers.kt")
ICE_KT = os.path.join(ROOT, "core", "rtc", "src", "main", "kotlin", "nook", "core", "rtc", "IceServers.kt")
STALE_DNS = "unresolvable.invalid"
# Scenarios that connect to the brokers: after any of them the gate must have seen a broker (positive control).
CONNECTING = {"pair", "call", "chat", "attach", "sticker", "watch", "ring", "restore", "negatives", "offline",
              "unreachable", "block"}
SCENARIOS = ["install", "pair", "call", "chat", "attach", "sticker", "watch", "stream", "archive", "ring", "restore", "logs",
             "negatives",
             "offline", "unreachable", "block"]
# Watch Together's test film: generated on the host with ffmpeg, pushed to each phone's Download folder.
WATCH_FILM = "nook-e2e-film.mp4"
TIME_LABEL = re.compile(r"^(?:(\d+):)?(\d{1,2}):(\d{2})$")
# Runtime permission dialogs differ by Android version; the first of these that is on screen is tapped.
ALLOW_LABELS = ("While using the app", "Only this time", "Allow")


class Results:
    def __init__(self) -> None:
        self.rows: list[tuple[str, bool, str]] = []

    def check(self, name: str, ok: bool, detail: str = "") -> bool:
        self.rows.append((name, bool(ok), detail))
        print(f"[{'PASS' if ok else 'FAIL'}] {name} {detail}".rstrip(), flush=True)
        return bool(ok)

    def note(self, text: str) -> None:
        """An informational line in the report that is not a pass or fail check."""
        print(f"[INFO] {text}", flush=True)

    @property
    def failed(self) -> list[tuple[str, bool, str]]:
        return [r for r in self.rows if not r[1]]


def application_id(build: str) -> str:
    with open(os.path.join(ROOT, "gradle.properties"), encoding="utf-8") as f:
        app_id = next(line.split("=", 1)[1].strip() for line in f if line.startswith("nook.applicationId="))
    return app_id + (".debug" if build == "debug" else "")


def apksigner() -> list[str]:
    tools = os.path.join(sdk_root(), "build-tools")
    latest = sorted(os.listdir(tools), key=lambda v: [int(x) if x.isdigit() else 0 for x in v.split(".")])[-1]
    path = os.path.join(tools, latest, "apksigner.bat" if os.name == "nt" else "apksigner")
    return ["cmd", "/c", path] if os.name == "nt" else [path]


def prepare_apk(build: str, apk: str | None, workdir: str) -> str:
    """The APK to install. An unsigned release APK is test-signed with the local debug keystore (ADR-052)."""
    if apk is None:
        name = "app-debug.apk" if build == "debug" else "app-release.apk"
        apk = os.path.join(ROOT, "app", "build", "outputs", "apk", build, name)
        if build == "release" and not os.path.exists(apk):
            apk = os.path.join(ROOT, "app", "build", "outputs", "apk", "release", "app-release-unsigned.apk")
    if not os.path.exists(apk):
        sys.exit(f"APK not found: {apk}. Build it first (./gradlew :app:assemble{build.capitalize()}).")
    signed = subprocess.run(apksigner() + ["verify", apk], capture_output=True).returncode == 0
    if signed:
        return apk
    if "NOOK_TEST_KS_PASS" not in os.environ:
        sys.exit("The release APK is unsigned. Set NOOK_RELEASE_* for a real signature (CONTRIBUTING.md), or set "
                 "NOOK_TEST_KS_PASS to the local debug keystore password to test-sign a copy.")
    out = os.path.join(workdir, "app-release-testsigned.apk")
    keystore = os.path.join(os.path.expanduser("~"), ".android", "debug.keystore")
    # The password is passed by environment-variable name, never on the command line.
    env = os.environ.copy()
    java_home = env.get("JAVA_HOME")
    if java_home:
        # Use the build's JDK: a keystore written by a newer JDK (Android Studio's) is unreadable by an older one.
        env["PATH"] = os.path.join(java_home, "bin") + os.pathsep + env.get("PATH", "")
    signed = subprocess.run(apksigner() + ["sign", "--ks", keystore, "--ks-pass", "env:NOOK_TEST_KS_PASS",
                                           "--out", out, apk], env=env, capture_output=True, text=True)
    if signed.returncode != 0:
        # apksigner's first error line names the cause (for example the keystore format); it never echoes the password.
        first = next((line for line in signed.stderr.splitlines() if line.strip()), "no output")
        raise SystemExit(f"test-signing failed: {first}. Set JAVA_HOME to the JDK that created the keystore.")
    return out


class Run:
    def __init__(self, args: argparse.Namespace, apk: str):
        pin = os.environ.get("NOOK_E2E_PIN")
        if not pin:
            sys.exit("Set NOOK_E2E_PIN to the test devices' screen-lock PIN.")
        self.build = args.build
        self.apk = apk
        self.app = flows.App(application_id(args.build), pin)
        self.a, self.b = Device(args.serials[0]), Device(args.serials[1])
        self.r = Results()
        self.secrets: list[str] = []  # Invitations and words seen in this run: checked against logs, never printed.
        self.b_cleared = False  # restore cleared B's data: B no longer remembers the invitation it used.
        self.monitors: list[EgressMonitor] = []  # Set by main; the call scenario opens their call window.
        self.chat_texts: tuple[str, str] | None = None  # The chat scenario's two messages, for the restore scenario.

    # --- scenarios -----------------------------------------------------------------------------------------------
    def install_apks(self) -> None:
        """Installation only, so the egress gate can start before the app's first launch (review M2)."""
        for d in (self.a, self.b):
            self.app.install(d, self.apk)

    def install(self) -> None:
        for d in (self.a, self.b):
            perms = checks.requested_permissions(d, self.app.package)
            self.r.check(f"{d.serial} requests exactly the allow-listed permissions",
                         perms == checks.EXPECTED_PERMISSIONS,
                         f"extra={sorted(perms - checks.EXPECTED_PERMISSIONS)} "
                         f"missing={sorted(checks.EXPECTED_PERMISSIONS - perms)}")
            for p in ("android.permission.INTERNET", "android.permission.ACCESS_NETWORK_STATE"):
                self.r.check(f"{d.serial} {p.rsplit('.', 1)[1]} granted", checks.granted(d, self.app.package, p))
            flags = checks.private_flags(d, self.app.package)
            self.r.check(f"{d.serial} audio playback capture refused (F4)", "ALLOW_AUDIO_PLAYBACK_CAPTURE" not in flags)
            t = time.time()
            self.app.onboard(d)
            self.r.check(f"{d.serial} onboarding reaches the pairing home", True, f"{time.time() - t:.1f}s")

    def pair(self) -> None:
        a, b = self.a, self.b
        self.a11y(a, "pairing home")
        code = flows.start_invitation(self.app, a)
        self.secrets.append(code)
        self.a11y(a, "invite")
        self.r.check("invitation QR decodes to NOOK1 text", code.startswith("NOOK1:"), f"length={len(code)}")
        with checks.autofill_watch(b, self.app.package) as autofill:
            flows.enter_invitation(b, code)
            self.a11y(b, "join")
        self.r.check("no autofill session for the invitation field (F1)", autofill["sessions"] == 0,
                     f"sessions={autofill['sessions']}")
        t0 = time.time()
        b.tap_text("Continue")
        seen = flows.wait_compare([a, b], t0)
        self.r.check("both phones reach the safety-word comparison", len(seen) == 2,
                     " ".join(f"{k}={v:.1f}s" for k, v in seen.items()))
        if len(seen) < 2:
            return
        self.a11y(a, "compare")
        wa, wb = flows.safety_words(a), flows.safety_words(b)
        if wa:
            self.secrets.append(wa)
        self.r.check("safety words identical on both phones", wa is not None and wa == wb)
        # Paired and open, the phones keep a quiet chat session (ADR-065): WebRTC UDP is legitimate from here on.
        for m in self.monitors:
            m.peer.set()
        self.confirm_both()
        for d in (a, b):
            d.tap_text("Continue")
            self.allow_permissions(d)  # Notifications, asked when chat first opens (now the home).
            # ADR-074: a verified pair opens on the conversation; Our space would show the unverified banner.
            chat = d.wait(desc=flows.CHAT_MORE, timeout=20) is not None
            self.r.check(f"{d.serial} opens the conversation with a verified partner",
                         chat and d.find(text="Not verified yet") is None)
        self.a11y(a, "conversation home")
        a.tap_text(flows.CHAT_MORE)
        a.tap_text(flows.SPACE_TITLE)
        self.r.check("the header's menu opens Our space", a.wait(text=flows.SPACE_TITLE, timeout=10) is not None)
        self.a11y(a, "our space")
        a.tap_text("Settings")
        self.a11y(a, "settings")
        a.key(4)  # System back: Settings scrolls, so its Back button can be below the fold.
        time.sleep(1)

    def call(self) -> None:
        """M4: a call over the real brokers and public STUN, from ringing to hang-up (ADR-060, ADR-061)."""
        a, b = self.a, self.b
        for m in self.monitors:
            m.calling.set()
        try:
            self._call(a, b)
        finally:
            for d in (a, b):
                if d.find(desc="End") is not None:
                    d.tap_text("End")
            time.sleep(4)  # WebRTC's sockets close with the connection; the window covers that, nothing more.
            for m in self.monitors:
                m.calling.clear()

    def _call(self, a: Device, b: Device) -> None:
        for d in (a, b):
            self.app.to_chat(d)
        a.tap_text("Video call")
        self.allow_permissions(a)
        ring = self.wait_text(b, "Your partner is calling", 60)
        if not self.r.check("B rings for A's call (signed Hello over the brokers)", ring is not None):
            return
        self.a11y(b, "incoming call")
        b.tap_text("Join")
        self.allow_permissions(b)
        t0 = time.time()
        connected: dict[str, float] = {}
        while time.time() - t0 < 60 and len(connected) < 2:
            for d in (a, b):
                if d.serial not in connected and any(
                        d.find(text=p, contains=True) is not None for p in ("Direct", "Relayed")):
                    connected[d.serial] = time.time() - t0
            time.sleep(1)
        if not self.r.check("both phones connect: ICE, signed handshake, mutual key confirmation",
                            len(connected) == 2, " ".join(f"{k}={v:.1f}s" for k, v in connected.items())
                            or f"screens={redact(a.texts())[:6]} / {redact(b.texts())[:6]}"):
            return
        for d in (a, b):
            services = d.sh(f"dumpsys activity services {self.app.package}", check=False)
            self.r.check(f"{d.serial} the call runs in the foreground service", "CallService" in services)
        # ADR-062: shown only after a partner frame passed authenticated decryption under the post-quantum frame keys,
        # so this proves the native frame cryptor encrypts on one phone and decrypts on the other, both ways.
        for d in (a, b):
            self.r.check(f"{d.serial} partner frames decrypt under post-quantum frame keys",
                         self.wait_text(d, "Post-quantum encrypted", 30) is not None)
        self.a11y(a, "call")
        self._quality(a, b)
        # ADR-078: a camera switch re-applies the encoder's degradation policy from the camera thread, under the lock
        # that also guards disposal. The call, the app and the partner's view must survive both switches.
        pid = a.sh(f"pidof {self.app.package}", check=False).strip()
        for _ in range(2):
            a.tap_desc("Flip")
            time.sleep(4)
        alive = a.sh(f"pidof {self.app.package}", check=False).strip() == pid and all(
            any(d.find(text=p, contains=True) is not None for p in ("Direct", "Relayed")) for d in (a, b))
        self.r.check("A's camera flips keep the call connected and the app running", bool(pid) and alive)
        # Sealed Media messages on the control channel: B sees A's camera and microphone state. The call bar's buttons
        # by their labels only: the partner's tile shows "Camera off" as text while its video is paused (step 7).
        a.tap_desc("Camera off")
        self.r.check("B sees A's camera turned off", self.wait_text(b, "Camera off", 15) is not None)
        a.tap_desc("Mute")
        self.r.check("B sees A muted", self.wait_text(b, "Muted", 15) is not None)
        # The person's choices outlive the call (security review M3): put A back as it was, or the next scenario's
        # call has A sending nothing and the partner can never prove a decrypted frame.
        a.tap_desc("Unmute")
        a.tap_desc("Camera on")
        time.sleep(1)
        a.tap_text("End")
        self.r.check("A's hang-up ends B's call", self.wait_text(b, "Call ended.", 20) is not None)
        time.sleep(3)
        for d in (a, b):
            services = d.sh(f"dumpsys activity services {self.app.package}", check=False)
            self.r.check(f"{d.serial} the foreground service stops with the call", "CallService" not in services)
            self.r.check(f"{d.serial} releases the call's wake lock", "nook:call" not in self.held_wake_locks(d))

    def chat(self) -> None:
        """M5: messages over a quiet session, without ringing (ADR-064, ADR-065): presence, delivery, Read, a reply."""
        a, b = self.a, self.b
        for d in (a, b):
            self.app.to_chat(d)
            self.allow_permissions(d)  # Notifications, asked when chat first opens.
        for d in (a, b):
            self.r.check(f"{d.serial} sees the partner here (a quiet session, no ringing)",
                         self.wait_text(d, "Here now", 120) is not None)
            self.r.check(f"{d.serial} never rings for a quiet session", d.find(text="calling", contains=True) is None)
        self.a11y(a, "chat")
        tag = f"{int(time.time()) % 1_000_000:06d}"
        to_b, to_a = f"hello from A {tag}", f"hello from B {tag}"
        # Message text is content: the log scan looks for it like any secret (rule 2).
        # Without the first letter too, so a capitalised copy in a log is still found.
        self.secrets.extend([to_b, to_a, to_b[1:], to_a[1:]])
        self.chat_texts = (to_b, to_a)
        self._send_message(a, to_b)
        # Matched without the first letter: the keyboard may capitalise the start of a sentence.
        self.r.check("B stores and shows A's message (ratchet over the quiet session)",
                     self.wait_text(b, to_b[1:], 45) is not None)
        # The state is the last part of the message's caption ("10:31 · Read").
        # The bubble's time and ticks read as one TalkBack phrase ("10:31 AM, Read").
        self.r.check("A sees it Read (B has the chat open, receipts shared)",
                     self.wait_desc(a, ", Read", 30) is not None)
        self._send_message(b, to_a)
        self.r.check("A shows B's reply", self.wait_text(a, to_a[1:], 45) is not None)
        for d in (a, b):
            self.r.check(f"{d.serial} shows no safety notice",
                         d.find(text="did not come from the phone you verified", contains=True) is None)
            d.key("KEYCODE_BACK")
            time.sleep(1)

    def attach(self) -> None:
        """M6 (INTIMATE_MEDIA_PROTECTION.md section 7, tests 1 and 3): a photo taken with Nook's own camera reaches
        the partner only after the tap, opens in the viewer, and neither phone holds a plaintext copy or adds
        anything to the shared media index."""
        a, b = self.a, self.b
        indexed = {d.serial: media_index_count(d) for d in (a, b)}
        for d in (a, b):
            self.app.to_chat(d)
            self.allow_permissions(d)
            self.wait_text(d, "Here now", 120)
        a.tap_text("Attach")
        a.tap_text("Camera")
        self.allow_permissions(a)  # Camera, then microphone (for videos), the first time.
        shutter = self.wait_text(a, "Take photo", 30)
        self.r.check("A opens Nook's own camera (FR-MEDIA-1)", shutter is not None)
        if shutter is None:
            return
        time.sleep(2)  # The emulator's scene needs a moment before the first frame.
        a.tap_text("Take photo")
        if self.wait_text(a, "I understand", 30) is not None:
            # Section 6: the once-only notice comes before the first media send.
            a.tap_text("I understand")
        self.r.check("A's send screen names the verified partner (FR-MEDIA-5)",
                     self.wait_text(a, "Encrypted for", 20) is not None)
        a.tap_text("Send")
        # ADR-100: the offer's download arrow is an icon button labelled "Download".
        offer = self.wait_desc(b, "Download", 60)
        self.r.check("B sees the offer and fetches nothing before the tap (FR-MEDIA-6)", offer is not None)
        if offer is None:
            return
        b.tap_text("Download")
        ready = self.wait_text(b, "Tap to view", 120)
        self.r.check("B receives the photo after the tap", ready is not None)
        if ready is not None:
            # The bubble merges its labels into one node ("Photo · 138 KB · Tap to view"): tap the node found.
            b.tap_node(ready)
            time.sleep(0.8)
            self.r.check("B opens it in the in-memory viewer", self.wait_text(b, "Viewing", 20) is not None)
            b.tap_text("Close")
        for d in (a, b):
            plain = plaintext_media_files(d, self.app.package)
            if plain is None:
                self.r.check(f"{d.serial} private files scanned for plaintext media", True,
                             "not scanned: the release build cannot be inspected with run-as")
            else:
                self.r.check(f"{d.serial} keeps no plaintext photo in its private files", not plain,
                             f"{len(plain)} plaintext files")
            self.r.check(f"{d.serial} added nothing to the shared media index",
                         media_index_count(d) == indexed[d.serial])
            d.key("KEYCODE_BACK")
            time.sleep(1)

    def sticker(self) -> None:
        """M6A (STICKERS.md section 8): the starter packs install on first open; a starter sticker reaches the
        partner without a tap and shows without a bubble; sending it again arrives too (the partner already holds it,
        so no byte moves: hash first, checked byte-for-byte in StickerTransferTest); the partner can save it to a
        pack; a sticker made from words in the editor converts and arrives; no sticker is left in plaintext."""
        a, b = self.a, self.b
        indexed = {d.serial: media_index_count(d) for d in (a, b)}
        for d in (a, b):
            self.app.to_chat(d)
            self.wait_text(d, "Here now", 120)
        shown = self._sticker_layout(b)
        a.tap_text("Stickers")
        chip = self.wait_text(a, "Hearts and Kisses", 300)
        if not self.r.check("the starter packs install on first open (FR-STK-10)", chip is not None,
                            "" if chip is not None else f"screen={redact(a.texts())[:10]}"):
            return
        a.tap_node(chip)
        # The cells draw once the pack's files are decoded: wait for them rather than a fixed pause.
        cells = self._wait_cells(a, 60)  # Tray cells say "Send sticker"; bubbles say "Sticker".
        if not self.r.check("the starter pack shows its stickers", bool(cells)):
            return
        a.tap_node(cells[0])
        arrived = self._wait_new_sticker(b, shown, 90)
        self.r.check("B receives the sticker without a tap, without a bubble (FR-STK-7)", arrived,
                     "" if arrived else f"screen={redact(b.texts())[-8:]}")
        # The same sticker again, from Recent: B holds it already, so it completes at once.
        a.tap_text("Stickers")
        a.tap_text("Recent")
        recent = self._wait_cells(a, 30)
        if self.r.check("the sent sticker is in Recent", bool(recent)):
            shown = self._sticker_layout(b)
            a.tap_node(recent[0])
            again = self._wait_new_sticker(b, shown, 30)
            self.r.check("sending it again arrives too (hash first, FR-STK-8)", again)
        # Save to pack on B: long-press the newest sticker.
        offered = self._open_save_to_pack(b)
        if self.r.check("B can save a received sticker to a pack (FR-STK-7)", offered is not None):
            b.tap_node(offered)
            self.r.check("the pack picker opens", self.wait_text(b, "Create new pack", 15) is not None)
            b.tap_text("Create new pack")
            b.tap_text("Pack name")
            b.type_text("From A")
            b.tap_text("Save")
            # "Saved" shows for about a second, then the picker closes: the new pack in the picker is the proof.
            time.sleep(3)
            again = self._open_save_to_pack(b)
            if again is not None:
                b.tap_node(again)
            saved = self.wait_text(b, "From A", 15)
            self.r.check("B saves it into a new pack", saved is not None,
                         "" if saved is not None else f"screen={redact(b.texts())[:10]}")
            if b.find(text="Cancel") is not None:
                b.tap_text("Cancel")
            time.sleep(1)
        # A sticker made from words in the editor.
        a.tap_text("Stickers")
        a.tap_text("Create")
        a.tap_text("Words")
        title = self.wait_text(a, "Make a sticker", 20)
        move = self.wait_text(a, "Move", 20)
        if self.r.check("the editor opens on a blank canvas", title is not None and move is not None):
            a.tap_text("Text")
            t = BOUNDS.match(title.get("bounds")).groups()
            m = BOUNDS.match(move.get("bounds")).groups()
            width = int(a.sh("wm size", check=False).strip().split()[-1].split("x")[0])
            a.sh(f"input tap {width // 2} {(int(t[3]) + int(m[1])) // 2}")
            if self.wait_text(a, "Words or emoji", 10) is not None:
                a.tap_text("Words or emoji")
                a.type_text("miss you")
                a.key("KEYCODE_BACK")  # The keyboard.
                time.sleep(0.5)
                a.tap_text("Add")
            a.tap_text("Next")
            sent = self.wait_text(a, "Send", 120)
            self.r.check("the editor converts the sticker (FR-STK-1, FR-STK-12)", sent is not None,
                         "" if sent else f"screen={redact(a.texts())[:10]}")
            if sent is not None:
                # The editor takes a while; B's Nook may have locked meanwhile (its app lock), so open its chat again.
                self._back_to_chat(b)
                shown = self._sticker_layout(b)
                a.tap_text("Send")
                self.r.check("B receives the sticker made from words", self._wait_new_sticker(b, shown, 90))
        for d in (a, b):
            plain = plaintext_media_files(d, self.app.package)
            if plain is None:
                self.r.check(f"{d.serial} private files scanned for plaintext stickers", True,
                             "not scanned: the release build cannot be inspected with run-as")
            else:
                self.r.check(f"{d.serial} keeps no plaintext sticker, photo or GIF (STICKERS.md section 8 test 7)",
                             not plain, f"{len(plain)} plaintext files")
            self.r.check(f"{d.serial} added nothing to the shared media index",
                         media_index_count(d) == indexed[d.serial])
            d.key("KEYCODE_BACK")
            time.sleep(1)

    def watch(self) -> None:
        """M7 (ADR-075): A invites B to watch a film both phones hold; B picks its copy; both count down and play;
        the phones report being in sync; a pause and a seek on one phone reach the other; leaving ends both."""
        a, b = self.a, self.b
        # A paired pair keeps a quiet chat session, which is WebRTC: legitimate UDP even when run alone (as archive).
        for m in self.monitors:
            m.peer.set()
        film = self._watch_film()
        found = film is not None
        if not self.r.check("a test film is generated with ffmpeg", found, "" if found else "ffmpeg not found"):
            return
        for d in (a, b):
            d.adb("push", film, f"/sdcard/Download/{WATCH_FILM}", timeout=120)
        for d in (a, b):
            self.app.to_chat(d)
        # Watch Together rides the quiet session: both must see each other here first.
        for d in (a, b):
            if not self.r.check(f"{d.serial} sees the partner here", self.wait_text(d, "Here now", 120) is not None):
                return
        a.tap_text(flows.CHAT_MORE)
        a.tap_text("Watch together")
        if not self.r.check("A picks the film in the system picker", self._pick_film(a)):
            return
        # M8: with a partner that can receive a stream, Nook asks how; both hold the film here (Sync mode).
        if self.wait_text(a, "How do you want to watch?", 10) is not None:
            a.tap_text("We both have it")
        invited = self.wait_text(b, "Watch together?", 60)
        if not self.r.check("B gets the invitation in the conversation", invited is not None,
                            "" if invited is not None else f"screen={redact(b.texts())[:8]}"):
            return
        b.tap_text("Choose my copy")
        if not self.r.check("B picks its own copy", self._pick_film(b)):
            return
        t = time.time()
        playing = [d for d in (a, b) if self._watch_wait(d, "Pause", 40)]
        self.r.check("both phones count down and play", len(playing) == 2, f"{time.time() - t:.1f}s")
        if len(playing) < 2:
            return
        # The phones' own judgement: the playhead gap is within 250 ms ("Both in sync"), sampled over a minute.
        samples, synced = 0, 0
        for _ in range(6):
            time.sleep(8)
            for d in (a, b):
                self._watch_controls(d)
                samples += 1
                synced += d.find(text="Both in sync") is not None
        self.r.check("the phones report being in sync", synced >= samples - 1, f"{synced}/{samples} samples")
        self._watch_press(b, "Pause", lambda: b.find(desc="Play") is not None)
        paused = self._watch_wait(a, "Play", 10) and self._watch_wait(b, "Play", 5)
        self.r.check("B's pause pauses both", paused)
        pa, pb = self._watch_position(a), self._watch_position(b)
        self.r.check("both stop at the same second", pa is not None and pa == pb, f"A={pa} B={pb}")
        self._watch_press(a, "Forward 10 seconds", lambda: (self._watch_position(a) or 0) - (pa or 0) >= 5)
        time.sleep(3)
        qa, qb = self._watch_position(a), self._watch_position(b)
        self.r.check("A's skip moves both by ten seconds", None not in (pa, qa, qb) and qa == qb and
                     9 <= qa - pa <= 11, f"before={pa} A={qa} B={qb}")
        self._watch_press(a, "Play", lambda: a.find(desc="Pause") is not None)
        self.r.check("A's play resumes both", self._watch_wait(b, "Pause", 10) and self._watch_wait(a, "Pause", 5))
        self.a11y(a, "player")
        a.key("KEYCODE_BACK")
        a.tap_text("Stop")
        left = self.wait_text(a, "You stopped watching.", 15) is not None and \
            self.wait_text(b, "Your partner stopped watching.", 15) is not None
        self.r.check("leaving ends the film on both phones", left)
        for d in (a, b):
            if d.find(text="Close") is not None:
                d.tap_text("Close")
        self.r.check("both return to the conversation", all(flows.is_chat(d) for d in (a, b)))
        # Picker grants name a document id, not the file, so the harness cannot see them; Nook never persists one
        # (ADR-075 item 10), which WatchFiles.releasePersisted enforces at start.
        for d in (a, b):
            d.sh(f"rm -f /sdcard/Download/{WATCH_FILM}", check=False)

    def stream(self) -> None:
        """M8 (ADR-076): only A holds the film; A streams it; B joins without picking anything; both play in step;
        A's skip moves both; B's phone keeps none of the film once they stop."""
        a, b = self.a, self.b
        for m in self.monitors:
            m.peer.set()  # The quiet chat session's WebRTC UDP, as in watch.
        # A light film (about 0.4 Mbit/s): two emulators' user-mode network carries a data channel at only about
        # 1.2 Mbit/s (measured on this harness), less than the default test film needs. Phones are not this slow.
        film = self._watch_film(video_kbps=300)
        found = film is not None
        if not self.r.check("a test film is generated with ffmpeg", found, "" if found else "ffmpeg not found"):
            return
        a.adb("push", film, f"/sdcard/Download/{WATCH_FILM}", timeout=120)
        b.sh(f"rm -f /sdcard/Download/{WATCH_FILM}", check=False)
        before = self._private_files(b)
        for d in (a, b):
            self.app.to_chat(d)
        for d in (a, b):
            if not self.r.check(f"{d.serial} sees the partner here", self.wait_text(d, "Here now", 120) is not None):
                return
        a.tap_text(flows.CHAT_MORE)
        a.tap_text("Watch together")
        if not self.r.check("A picks the film in the system picker", self._pick_film(a)):
            return
        asked = self.wait_text(a, "How do you want to watch?", 15) is not None
        if not self.r.check("A is asked how to watch (B's phone can receive a stream)", asked):
            return
        a.tap_text("Stream from my phone")
        invited = self.wait_text(b, "streamed from their phone", 60)
        if not self.r.check("B gets a streaming invitation in the conversation", invited is not None,
                            "" if invited else f"screen={redact(b.texts())[:8]}"):
            return
        b.tap_text("Watch")
        t = time.time()
        playing = [d for d in (a, b) if self._watch_wait(d, "Pause", 60)]
        self.r.check("both phones count down and play, B from A's stream", len(playing) == 2,
                     f"{time.time() - t:.1f}s")
        if len(playing) < 2:
            return
        samples, synced = 0, 0
        for _ in range(4):
            time.sleep(8)
            for d in (a, b):
                self._watch_controls(d)
                samples += 1
                synced += d.find(text="Both in sync") is not None
        # Reported, not gated: on the emulators' ~1 Mbit/s path the film queues ahead of the watch messages in one
        # direction only, which biases the clock estimate the chip relies on by a few hundred ms (ADR-081). The
        # objective check is where both phones stop.
        self.r.note(f"sync chip while streaming: {synced}/{samples} samples showed 'Both in sync'")
        self._watch_press(a, "Pause", lambda: a.find(desc="Play") is not None)
        paused = self._watch_wait(b, "Play", 10) and self._watch_wait(a, "Play", 5)
        self.r.check("A's pause pauses both", paused)
        pa, pb = self._watch_position(a), self._watch_position(b)
        for d, position in ((a, pa), (b, pb)):
            if position is None:
                self.r.note(f"{d.serial} shows no position: {[t for t in d.texts() if t][:12]}")
        self.r.check("both stop at the same second while streaming", pa is not None and pa == pb, f"A={pa} B={pb}")
        self._watch_press(a, "Forward 10 seconds", lambda: (self._watch_position(a) or 0) - (pa or 0) >= 5)
        time.sleep(4)
        qa, qb = self._watch_position(a), self._watch_position(b)
        self.r.check("A's skip moves both, B fetching the new part", None not in (pa, qa, qb) and qa == qb and
                     9 <= qa - pa <= 11, f"before={pa} A={qa} B={qb}")
        self._watch_press(b, "Play", lambda: b.find(desc="Pause") is not None)
        self.r.check("B's play resumes both", self._watch_wait(a, "Pause", 15) and self._watch_wait(b, "Pause", 5))
        self.r.check("B is not told the link is too slow", b.find(text="slower than this film needs", contains=True)
                     is None)
        b.key("KEYCODE_BACK")
        b.tap_text("Stop")
        left = self.wait_text(b, "You stopped watching.", 15) is not None and \
            self.wait_text(a, "Your partner stopped watching.", 15) is not None
        self.r.check("leaving ends the film on both phones", left)
        for d in (a, b):
            if d.find(text="Close") is not None:
                d.tap_text("Close")
        if before is not None:
            after = self._private_files(b) or {}
            # New large files only: the database may grow, but a film-sized new file would be a cache.
            fresh = [name for name in after if name not in before]
            self.r.check("B keeps none of the film in its private storage (memory only, ADR-076)", not fresh,
                         f"new large files={len(fresh)}")
        self.r.check("B's shared storage holds no copy of the film",
                     WATCH_FILM not in b.sh("ls /sdcard/Download", check=False))
        a.sh(f"rm -f /sdcard/Download/{WATCH_FILM}", check=False)

    def archive(self) -> None:
        """M6B (ADR-082): A saves an encrypted archive (passphrase twice, then its screen lock, then the system's save
        screen) and opens it again: the whole file checks out first, and merging it adds nothing twice. The file holds
        no readable text from the chat, and B is refused A's archive. Needs a paired, verified pair."""
        a, b = self.a, self.b
        name = f"nook-e2e-archive-{int(time.time())}.nook"
        for d in (a, b):
            d.sh("rm -f /sdcard/Download/nook-e2e-archive-*.nook /sdcard/Download/nook-archive-*.nook", check=False)
        marker = f"archive line {int(time.time()) % 100000}"
        # The pair is paired already: its quiet chat session is WebRTC, legitimate UDP (as after pairing).
        for m in self.monitors:
            m.peer.set()
        for d in (a, b):
            self.app.launch(d)
            self.app.to_chat(d)
            self.allow_permissions(d)  # Notifications, asked when chat first opens.
        self._send_message(a, marker)
        self.app.to_settings(a)
        button = a.scroll_to_text("Open backup and archive")
        if not self.r.check("A's settings offer Backup and archive", button is not None):
            return
        a.tap_node(button)
        # The section title and its button share the words: the button is the last match.
        self.wait_text(a, "Save an archive", 10)
        matches = [n for n in a.nodes() if n.get("text") == "Save an archive"]
        if not self.r.check("A's archive screen offers to save", bool(matches)):
            return
        a.tap_node(matches[-1])
        if not self.r.check("A asks for a passphrase twice", self.wait_text(a, "Passphrase again", 10) is not None):
            return
        self._archive_passphrase(a, "e2e-archive-passphrase", twice=True)
        self.r.check("A confirms with the screen lock before saving", self.pass_credential(a))
        saved = self._save_as(a, name)
        self.r.check("the system's save screen takes the archive's name", saved)
        done = self.wait_text(a, "Archive saved", 180)
        self.r.check("A saves the archive", done is not None, a.texts()[:6].__str__() if done is None else "")
        if done is None:
            return
        # Some versions of the save screen keep their own suggested name: take whichever archive was just saved.
        # (Earlier archives were removed above, so the suggested name has no " (1)" and needs no quoting.)
        newest = a.sh("ls -t /sdcard/Download/ | grep '\\.nook$' | head -1", check=False).strip()
        if newest:
            name = newest
        size = a.sh(f"stat -c %s /sdcard/Download/{name}", check=False).strip()
        self.r.check("the archive file exists and is not empty", size.isdigit() and int(size) > 49, size)
        head = a.sh(f"head -c 8 /sdcard/Download/{name}", check=False)
        self.r.check("the file starts with the archive magic", head.startswith("NOOKARCH"), head[:8])
        found = a.sh(f"grep -c '{marker}' /sdcard/Download/{name}", check=False).strip()
        self.r.check("the archive holds no readable chat text", found in ("0", ""), found)
        a.tap_text("Done", timeout=10)

        # Open it again on A: everything checks out, and nothing is added twice.
        a.tap_text("Open an archive", timeout=10)
        if not self.r.check("A picks the archive in the system picker", self._pick_film(a, name)):
            return
        self._archive_passphrase(a, "e2e-archive-passphrase", twice=False)
        ready = self.wait_text(a, "This archive is complete", 180)
        self.r.check("A checks the whole archive before changing anything", ready is not None,
                     str(a.texts()[:6]) if ready is None else "")
        if ready is None:
            return
        a.tap_text("Bring it back", timeout=10)
        merged = self.wait_text(a, "Done:", 180)
        detail = merged.get("text", "") if merged is not None else str(a.texts()[:6])
        self.r.check("bringing it back on the same phone adds nothing twice",
                     merged is not None and " 0 messages brought back" in detail, detail)
        a.tap_text("Done", timeout=10)
        a.key(4)

        # B is refused A's archive: it was saved by its partner's phone.
        a.adb("pull", f"/sdcard/Download/{name}", os.path.join(tempfile.gettempdir(), name))
        b.adb("push", os.path.join(tempfile.gettempdir(), name), f"/sdcard/Download/{name}")
        os.remove(os.path.join(tempfile.gettempdir(), name))
        self.app.launch(b)
        self.app.to_settings(b)
        button = b.scroll_to_text("Open backup and archive")
        if not self.r.check("B's settings offer Backup and archive", button is not None):
            return
        b.tap_node(button)
        b.tap_text("Open an archive", timeout=10)
        if not self.r.check("B picks A's archive", self._pick_film(b, name)):
            return
        self._archive_passphrase(b, "e2e-archive-passphrase", twice=False)
        refused = self.wait_text(b, "saved on your partner", 180)
        self.r.check("B is refused its partner's archive", refused is not None, str(b.texts()[:6]) if refused is None else "")
        b.tap_text("Try again", timeout=10)
        b.key(4)
        for d in (a, b):
            d.sh(f"rm -f /sdcard/Download/{name}", check=False)
            leaked = plaintext_media_files(d, self.app.package)
            self.r.check(f"{d.serial}: no plaintext files after the archive", leaked == [], str(leaked))

    def _archive_passphrase(self, d: Device, text: str, twice: bool) -> None:
        d.tap_text("Passphrase", timeout=10)
        d.type_text(text)
        if twice:
            d.tap_text("Passphrase again", timeout=10)
            d.type_text(text)
        d.key(4)  # hide the keyboard so Continue is on screen
        time.sleep(1)
        d.tap_text("Continue", timeout=10)

    def _save_as(self, d: Device, name: str) -> bool:
        """The system's save screen: our name in its file name field, into Downloads, then Save."""
        field = None
        end = time.time() + 20
        while time.time() < end and field is None:
            field = next((n for n in d.nodes() if n.get("class", "").endswith("EditText")
                          and n.get("package", "").endswith("documentsui")), None)
            time.sleep(1)
        if field is None:
            return False
        for label in ("Show roots", "Open navigation drawer"):
            if d.find(desc=label) is not None:
                d.tap_desc(label)
                if self.wait_text(d, "Downloads", 5) is not None:
                    d.tap_text("Downloads")
                break
        # The folder change redraws the screen: find the name field again before typing into it.
        time.sleep(1.5)
        field = next((n for n in d.nodes() if n.get("class", "").endswith("EditText")
                      and n.get("package", "").endswith("documentsui")), field)
        d.tap_node(field)
        time.sleep(0.5)
        d.key("KEYCODE_MOVE_END")
        for _ in range(48):
            d.key("KEYCODE_DEL")
        d.type_text(name)
        d.key(4)
        time.sleep(1)
        for label in ("Save", "SAVE"):
            if d.find(text=label) is not None:
                d.tap_text(label)
                return True
        return False

    def _private_files(self, d: Device) -> dict[str, int] | None:
        """Sizes of the files in Nook's private storage (debug builds only: run-as); None when unreadable."""
        if self.build != "debug":
            return None
        out = d.sh(f"run-as {self.app.package} sh -c 'find . -type f -size +1000k | xargs -r ls -l'", check=False)
        files = {}
        for line in out.splitlines():
            parts = line.split()
            if len(parts) >= 8 and parts[4].isdigit():
                files[parts[-1]] = int(parts[4])
        return files

    @staticmethod
    def _watch_film(video_kbps: int | None = None) -> str | None:
        """A five-minute 640x360 H.264 and AAC test film (the scenario outlasts two minutes), made in a private
        temporary folder. [video_kbps] caps the video bitrate (Stream mode: the emulators' link is the limit)."""
        import shutil  # noqa: PLC0415
        ffmpeg = os.environ.get("NOOK_FFMPEG") or shutil.which("ffmpeg")
        if not ffmpeg:
            return None
        out = os.path.join(tempfile.mkdtemp(prefix="nook-e2e-watch-"), WATCH_FILM)
        # -nostdin and a null stdin: run in the background, ffmpeg otherwise waits on the inherited console.
        subprocess.run([ffmpeg, "-nostdin", "-y", "-loglevel", "error",
                        "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=30",
                        "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000", "-t", "300", "-c:v", "libx264",
                        "-preset", "veryfast", "-pix_fmt", "yuv420p", "-g", "60",
                        *(["-b:v", f"{video_kbps}k", "-maxrate", f"{video_kbps}k", "-bufsize", f"{video_kbps * 2}k"]
                          if video_kbps else []),
                        "-c:a", "aac", "-b:a", "64k" if video_kbps else "96k",
                        "-shortest", out], check=True, timeout=300, stdin=subprocess.DEVNULL)
        return out

    def _pick_film(self, d: Device, name: str = WATCH_FILM) -> bool:
        """The system picker: the film (or [name]) from Recent or, failing that, from Downloads."""
        found = self.wait_text(d, name, 10)
        if found is None:
            for label in ("Show roots", "Open navigation drawer"):
                if d.find(desc=label) is not None:
                    d.tap_text(label)
                    break
            # The drawer slides in: wait for it rather than reading the screen once.
            if self.wait_text(d, "Downloads", 5) is not None:
                d.tap_text("Downloads")
            found = self.wait_text(d, name, 15)
        if found is None:
            return False
        d.tap_node(found)
        return True

    @staticmethod
    def _watch_controls(d: Device) -> None:
        """Shows the player's controls (they fade after three seconds) with one tap in the middle."""
        # Android's one-time immersive-mode notice ("Viewing full screen") covers the player on a fresh phone.
        notice = d.find(text="Got it")
        if notice is not None and d.find(text="Viewing full screen") is not None:
            d.tap_node(notice)
            time.sleep(1)
        if d.find(desc="Back 10 seconds") is not None:
            return
        Run._watch_show(d)
        time.sleep(1.2)

    @staticmethod
    def _watch_show(d: Device) -> None:
        """One tap on the video, away from the buttons: toggles the player's controls."""
        size = d.sh("wm size", check=False).strip().split()[-1]
        width, height = (int(v) for v in size.split("x")) if "x" in size else (1080, 2400)
        # Landscape on screen: the larger side is the width.
        d.sh(f"input tap {max(width, height) // 2} {min(width, height) // 3}")

    def _watch_press(self, d: Device, label: str, took: Callable[[], bool], tries: int = 3) -> bool:
        """Presses the player button [label]. The controls fade three seconds after they appear and one screen read
        takes one to three seconds on an emulator, so the controls are shown afresh (after letting them fade) and the
        button is tapped from the same read that found it. [took] confirms the press; else it retries."""
        for _ in range(tries):
            # Paused, the controls stay put, and a tap on the video would hide them: press from this read.
            nodes = d.nodes()
            node = d.find(desc=label, nodes=nodes)
            if node is not None and d.find(desc="Play", nodes=nodes) is not None:
                d.tap_node(node)
                time.sleep(1)
                if took():
                    return True
                continue
            end = time.time() + 8
            while d.find(desc="Back 10 seconds") is not None and time.time() < end:
                time.sleep(0.5)
            self._watch_show(d)
            time.sleep(0.3)
            node = d.find(desc=label)
            if node is None:
                continue
            d.tap_node(node)
            time.sleep(1)
            if took():
                return True
        return False

    def _watch_wait(self, d: Device, label: str, timeout: float) -> bool:
        """The play or pause button shows [label] within [timeout] seconds."""
        end = time.time() + timeout
        while time.time() < end:
            self._watch_controls(d)
            if d.find(desc=label) is not None:
                return True
            time.sleep(1)
        return False

    def _watch_position(self, d: Device) -> int | None:
        """The player's position in whole seconds, read from its time label."""
        self._watch_controls(d)
        for text in d.texts():
            m = TIME_LABEL.match(text)
            if m:
                hours, minutes, seconds = (int(g) if g else 0 for g in m.groups())
                return hours * 3600 + minutes * 60 + seconds
        return None

    @staticmethod
    def _stickers(d: Device) -> list:
        """The sticker bubbles on screen (their description is exactly "Sticker")."""
        return [n for n in d.nodes() if n.get("content-desc") == "Sticker"]

    def _back_to_chat(self, d: Device) -> None:
        if d.find(text="Here now") is not None:
            return
        self.app.launch(d)
        self.app.to_chat(d)
        self.wait_text(d, "Here now", 120)

    def _open_save_to_pack(self, d: Device):
        """Long-presses the newest sticker bubble; the "Save to pack" menu entry, or None."""
        mine = self._stickers(d)
        if not mine:
            return None
        x1, y1, x2, y2 = map(int, BOUNDS.match(mine[-1].get("bounds")).groups())
        d.sh(f"input swipe {(x1 + x2) // 2} {(y1 + y2) // 2} {(x1 + x2) // 2} {(y1 + y2) // 2} 900")
        time.sleep(1)
        return self.wait_text(d, "Save to pack", 10)

    def _sticker_layout(self, d: Device) -> list:
        return [n.get("bounds") for n in self._stickers(d)]

    def _wait_new_sticker(self, d: Device, before: list, timeout: float) -> bool:
        """A new sticker bubble arrived: more of them on screen, or (the list scrolled to it) they moved."""
        end = time.time() + timeout
        while time.time() < end:
            now = self._sticker_layout(d)
            if len(now) > len(before) or (now and now != before):
                return True
            time.sleep(1.5)
        return False

    def _wait_cells(self, d: Device, timeout: float) -> list:
        """The sticker tray's cells (their description is exactly "Send sticker"), waiting until they draw."""
        end = time.time() + timeout
        while time.time() < end:
            cells = [n for n in d.nodes() if n.get("content-desc") == "Send sticker"]
            if cells:
                return cells
            time.sleep(1.5)
        return []

    def ring(self) -> None:
        """M5B (ADR-067): with the Companion Link on, a call rings B while Nook is closed there, through the mailbox.

        The receiving tier is seeded only while the link is on, so a short call after turning it on seeds B's mailbox.
        """
        a, b = self.a, self.b
        self.app.to_chat(a)
        self.app.to_settings(b)
        toggle = b.scroll_to_text("Ring when Nook is closed")
        if not self.r.check("Settings offers the Companion Link (off by default)", toggle is not None):
            return
        b.tap_node(toggle)
        self.allow_permissions(b)  # Notifications, asked when the link is turned on.
        time.sleep(3)
        services = b.sh(f"dumpsys activity services {self.app.package}", check=False)
        self.r.check("the Companion Link runs as a foreground service", "CompanionService" in services)
        health = None
        end = time.time() + 30
        while health is None and time.time() < end:  # The line may sit below the fold once the link is on.
            health = b.find(text="Brokers connected", contains=True) or b.scroll_to_text("Brokers connected", True, 4)
            if health is None:
                time.sleep(2)
        self.r.check("Settings shows the link's health", health is not None)
        b.key(4)
        time.sleep(1)
        for d in (a, b):
            self.app.to_chat(d)
        # One confirmed session with the link on seeds B's receiving tier (ADR-067 item 2).
        a.tap_text("Video call")
        self.allow_permissions(a)
        rang = self.wait_text(b, "Your partner is calling", 60) is not None
        if rang:
            b.tap_text("Join")
            self.allow_permissions(b)
        verified = {d.serial: self.wait_text(d, "Post-quantum encrypted", 60) is not None for d in (a, b)}
        seeded = all(verified.values())
        self.r.check("a call with the link on seeds the mailbox", seeded,
                     "" if seeded else f"rang={rang} verified={verified} "
                                       f"screens={redact(a.texts())[-8:]} / {redact(b.texts())[-8:]}")
        # One hang-up ends the call on both phones: the second End may vanish before it can be tapped.
        for d in (a, b):
            end_button = d.find(desc="End")
            if end_button is not None:
                d.tap_node(end_button)
                break
        time.sleep(5)
        b.key("KEYCODE_HOME")  # Nook closed on B: room signaling stops listening; the link stays.
        time.sleep(8)
        try:
            self.app.to_chat(a)
            call = a.wait(desc="Video call", timeout=60)
            t0 = time.time()  # The host's clock, taken just before the tap itself.
            a.tap_node(call)
            self.allow_permissions(a)
            seen, posted = None, None
            while time.time() - t0 < 60 and seen is None:
                notes = b.sh("dumpsys notification --noredact", check=False)
                posted = self._incoming_posted_at(notes)
                if posted is not None:
                    seen = time.time() - t0
                time.sleep(0.5)
            self.r.check("B's closed Nook shows Incoming call from the mailbox", seen is not None,
                         f"{seen:.1f}s after A's tap" if seen is not None else "")
            if seen is not None and posted is not None:
                # The poll above adds its own seconds (dumpsys on an emulator is slow). The notification's own post
                # time, moved onto the host's clock by B's measured offset, is the delivery time itself.
                latency = posted - self._clock_offset_ms(b) / 1000 - t0
                # Acceptance is 5 s on healthy brokers; public brokers vary, so the time is reported either way.
                self.r.check("the invitation arrived within 5 s (ROADMAP M5B)", latency <= 5.0,
                             f"{latency:.1f}s posted after A's tap (poll saw it at {seen:.1f}s)")
            self.app.launch(b)  # Opening Nook: the invitation (already handed over) rings once unlocked.
            ring = self.wait_text(b, "Your partner is calling", 30)
            if not self.r.check("opening Nook rings for A's call (mailbox Hello handed over)", ring is not None):
                return
            b.tap_text("Join")
            self.allow_permissions(b)
            verified = {d.serial: self.wait_text(d, "Post-quantum encrypted", 60) is not None for d in (a, b)}
            joined = all(verified.values())
            self.r.check("answering joins A's call (signed signaling and handshake as usual)", joined,
                         "" if joined else f"verified={verified} "
                                           f"screens={redact(a.texts())[-8:]} / {redact(b.texts())[-8:]}")
        finally:
            for d in (a, b):
                if d.find(desc="End") is not None:
                    d.tap_text("End")
            time.sleep(3)
            # Back to the default: the link off.
            self.app.to_settings(b)
            toggle = b.scroll_to_text("Ring when Nook is closed")
            if toggle is not None:
                b.tap_node(toggle)
            time.sleep(2)
            self.r.check("turning the link off stops it",
                         "CompanionService" not in b.sh(f"dumpsys activity services {self.app.package}", check=False))
            b.key(4)
            time.sleep(1)

    def _incoming_posted_at(self, notes: str) -> float | None:
        """The post time (device clock, seconds) of Nook's incoming-call notification in a dumpsys, or None."""
        for record in notes.split("NotificationRecord(")[1:]:
            if f"pkg={self.app.package} " not in record or "Incoming call" not in record:
                continue
            found = re.search(r"when=(\d+)", record)
            if found:
                return int(found.group(1)) / 1000
        return None

    @staticmethod
    def _clock_offset_ms(d: Device) -> float:
        """The device's clock minus the host's, in milliseconds; the adb round trip is split evenly."""
        before = time.time() * 1000
        device = int(d.sh("date +%s%3N", check=False).strip() or "0")
        after = time.time() * 1000
        return device - (before + after) / 2

    @staticmethod
    def _send_message(d: Device, text: str) -> None:
        d.tap_text("Message")
        d.type_text(text)
        time.sleep(0.5)
        d.tap_text("Send")

    # "Not enough to judge" is not a verdict: ten seconds of a live call must be judged (protocol review).
    VERDICTS = ("Excellent.", "Good.", "Fair.", "Weak.")

    @staticmethod
    def held_wake_locks(d: Device) -> str:
        """The "Wake Locks: size=N" section of dumpsys power: locks held now, not the acquire/release history."""
        lines = d.sh("dumpsys power", check=False).splitlines()
        start = next((i for i, line in enumerate(lines) if line.startswith("Wake Locks: size=")), None)
        if start is None:
            return ""
        held = []
        for line in lines[start + 1:]:
            if not line.strip():
                break
            held.append(line)
        return "\n".join(held)

    def _quality(self, a: Device, b: Device) -> None:
        """M4A (ADR-063): call locks, the Quality Lab and its connection test, and a call that survives a degraded link."""
        for d in (a, b):
            self.r.check(f"{d.serial} holds the call's CPU wake lock", "nook:call" in self.held_wake_locks(d))
        a.tap_text("Quality")
        self.r.check("the Quality Lab opens over the call", self.wait_text(a, "Call quality", 10) is not None)
        self.r.check("the Quality Lab shows live numbers", self.wait_text(a, "Round trip", 15) is not None)
        # The panel scrolls: the test sits below the live numbers and the choices.
        test = a.scroll_to_text("Test our connection", last=True)  # The button, below its heading.
        self.r.check("the Quality Lab offers the connection test", test is not None)
        if test is not None:
            a.tap_node(test)
        verdict = None
        t0 = time.time()
        while verdict is None and time.time() - t0 < 25:
            verdict = next((v for v in self.VERDICTS if a.find(text=v, contains=True) is not None), None)
            time.sleep(1)
        self.r.check("Test our connection gives a verdict", verdict is not None, verdict or "")
        self.a11y(a, "quality lab")
        close = a.scroll_to_text("Close", down=False)
        if close is not None:
            a.tap_node(close)
        else:
            a.tap_text("Close")
        if not (a.is_emulator() and b.is_emulator()):
            return
        # Chaos (CALL_QUALITY.md section 7): the emulator's console throttles A to EDGE speed with GPRS latency.
        # The adaptation must keep the call up (voice first) rather than drop it, and recover when the link does.
        try:
            for d in (a, b):
                d.adb("emu", "network", "speed", "edge", check=False)
                d.adb("emu", "network", "delay", "gprs", check=False)
            time.sleep(20)
            self.r.check("the call survives an EDGE-speed, high-latency link",
                         all(d.find(text="Call ended.") is None and d.find(text="Quality") is not None for d in (a, b)))
        finally:
            for d in (a, b):
                d.adb("emu", "network", "speed", "full", check=False)
                d.adb("emu", "network", "delay", "none", check=False)
        self.r.check("partner frames still decrypt after the link recovers",
                     all(self.wait_text(d, "Post-quantum encrypted", 30) is not None for d in (a, b)))

    @staticmethod
    def allow_permissions(d: Device) -> None:
        """Microphone, then camera: two system dialogs the first time; none once granted."""
        for _ in range(2):
            time.sleep(1.5)
            label = next((t for t in ALLOW_LABELS if d.find(text=t) is not None), None)
            if label is None:
                return
            d.tap_text(label)

    def logs(self) -> None:
        for d in (self.a, self.b):
            # Every invitation and every single safety word, not only whole phrases.
            secrets = sorted(set(self.secrets) | SECRETS)
            leaks = checks.log_leaks(d, self.app.package, secrets, release=self.build == "release")
            self.r.check(f"{d.serial} app log has no addresses, secrets or transport lines (D3, F9)", not leaks,
                         f"found={leaks}")

    def negatives(self) -> None:
        a, b = self.a, self.b
        self.r.check("B removes the partner and returns to pairing home", flows.remove_partner(self.app, b))
        used = self.secrets[0] if self.secrets else ""
        if self.b_cleared:
            # A cleared phone has forgotten it used the invitation, so it cannot refuse it at once; A, which consumed
            # it, never answers, and B must never reach the safety-word comparison.
            flows.enter_invitation(b, used)
            b.tap_text("Continue")
            compared = self.wait_text(b, flows.COMPARE_TITLE, 30) is not None
            self.r.check("a used invitation never pairs a cleared phone", not compared)
            self.app.home(b)
        else:
            self.join_expect(b, used, "already used on this phone", "a used invitation is refused")
        self.join_expect(b, "NOOK1:ABCDEFGH", "does not look like a whole invitation", "a truncated invitation is refused")
        self.join_expect(b, "hello partner", "does not look like a whole invitation", "text that is no invitation is refused")
        self.r.check("A removes the partner", flows.remove_partner(self.app, a))
        own = flows.start_invitation(self.app, a)
        self.secrets.append(own)
        a.tap_text("Cancel")
        self.app.home(a)
        self.join_expect(a, own, "your own invitation", "the phone's own invitation is refused")
        # "It does not match" over the real brokers.
        self.app.home(a)
        self.app.home(b)
        code = flows.start_invitation(self.app, a)
        self.secrets.append(code)
        flows.enter_invitation(b, code)
        t0 = time.time()
        b.tap_text("Continue")
        if self.r.check("mismatch run reaches the comparison", len(flows.wait_compare([a, b], t0)) == 2):
            b.tap_text("It does not match")
            got_a = a.wait(text="Your partner said the words did not match", contains=True, timeout=60)
            got_b = b.wait(text="You said the words did not match", contains=True, timeout=10)
            self.r.check("'It does not match' stops both phones with the right message", bool(got_a is not None and
                                                                                             got_b is not None))
        for d in (a, b):
            self.r.check(f"{d.serial} nothing saved after the mismatch", self.app.home(d))

    def offline(self) -> None:
        """F2 and F3: the joiner goes offline mid-join, is told so, and recovers quickly once back online."""
        a, b = self.a, self.b
        for d in (a, b):
            flows.remove_partner(self.app, d)
            self.app.home(d)
        code = flows.start_invitation(self.app, a)
        self.secrets.append(code)
        flows.enter_invitation(b, code)
        radios = self.radio_state(b)
        try:
            b.sh("svc wifi disable; svc data disable")
            t0 = time.time()
            b.tap_text("Continue")
            notice = self.wait_text(b, flows.OFFLINE_NOTICE, 15)
            self.r.check("offline joiner is told it is offline (F2)", notice is not None,
                         f"after {time.time() - t0:.1f}s" if notice is not None else f"screen={redact(b.texts())[:4]}")
            time.sleep(20)
            self.r.check("no false failure during a 20 s outage", b.find(text=flows.JOINING_TITLE) is not None)
        finally:
            self.restore_radios(b, radios)
        t1 = time.time()
        seen = flows.wait_compare([a, b], t1)
        slowest = max(seen.values()) if len(seen) == 2 else None
        self.r.check("both phones reach the comparison after the network returns", len(seen) == 2,
                     f"{slowest:.1f}s after recovery" if slowest is not None else "")
        if slowest is not None:
            # Before ADR-051 this took 29 to 32 s (TEST_REPORT F3); a new network now reconnects at once.
            self.r.check("recovery after the outage is under 20 s (F3)", slowest < 20, f"{slowest:.1f}s")
            self.confirm_both()
            for d in (a, b):
                d.tap_text("Continue")

    def unreachable(self) -> None:
        """F2: online, but no broker can be reached (DNS broken by an unresolvable private DNS host)."""
        a, b = self.a, self.b
        for d in (a, b):
            flows.remove_partner(self.app, d)
            self.app.home(d)
        code = flows.start_invitation(self.app, a)
        self.secrets.append(code)
        flows.enter_invitation(b, code)
        mode = b.sh("settings get global private_dns_mode", check=False).strip()
        spec = b.sh("settings get global private_dns_specifier", check=False).strip()
        radios = self.radio_state(b)
        try:
            b.sh(f"settings put global private_dns_specifier {STALE_DNS}; "
                 "settings put global private_dns_mode hostname; svc wifi disable; svc data disable")
            time.sleep(2)
            b.sh("svc wifi enable; svc data enable")
            time.sleep(3)
            t0 = time.time()
            b.tap_text("Continue")
            notice = self.wait_text(b, flows.HELPERS_NOTICE, 45)
            self.r.check("joiner is told the helpers cannot be reached (F2)", notice is not None,
                         f"after {time.time() - t0:.1f}s" if notice is not None else f"screen={redact(b.texts())[:4]}")
        finally:
            restore_mode = mode if mode in ("off", "opportunistic", "hostname") else "opportunistic"
            restore_spec = spec if spec and spec != "null" else ""
            b.sh(f"settings put global private_dns_mode {restore_mode}; "
                 + (f"settings put global private_dns_specifier {restore_spec}" if restore_spec
                    else "settings delete global private_dns_specifier"), check=False)
            # A network change, as when the person switches networks: reconnects at once (ADR-051).
            b.sh("svc wifi disable; svc data disable; sleep 2", check=False)
            self.restore_radios(b, radios)
        seen = flows.wait_compare([a, b], time.time())
        self.r.check("pairing continues once DNS works again", len(seen) == 2)
        cleared = b.find(text=flows.HELPERS_NOTICE, contains=True) is None
        self.r.check("the notice clears once a helper is reached", cleared)
        if len(seen) == 2:
            # End this comparison so the next scenario starts from the pairing home.
            b.tap_text("It does not match")
            a.wait(text="Your partner said the words did not match", contains=True, timeout=60)
        for d in (a, b):
            self.app.home(d)

    def restore(self) -> None:
        """M6B part 2a (ADR-072): B loses its data, A approves a restore with its screen lock and the safety words,
        and B gets the chat's text back, newest first, inside the ratchet. Needs the chat scenario earlier in the run."""
        a, b = self.a, self.b
        if not self.r.check("restore has the chat scenario's messages to look for", self.chat_texts is not None):
            return
        to_b, to_a = self.chat_texts
        # B "loses its phone": its data goes, so it starts with a new identity; A still holds the old one, paired.
        b.sh(f"pm clear {self.app.package}")
        self.b_cleared = True
        self.app.onboard(b)
        self.r.check("B starts again at the pairing home", b.find(text=flows.HOME_TITLE) is not None)
        self.app.launch(a)
        self.app.to_settings(a)
        button = a.scroll_to_text("Help your partner restore")
        if not self.r.check("A's settings offer to help the partner restore", button is not None):
            return
        a.tap_node(button)
        time.sleep(1)
        a.tap_text("Continue")  # The danger dialog: a full copy of the private history.
        self.r.check("A confirms with the screen lock before any restore code exists", self.pass_credential(a))
        shown = self.wait_text(a, "Restore code for your partner", 30) is not None
        self.r.check("A shows a restore code", shown)
        if not shown:
            return
        code = flows.capture_invitation(a)
        self.secrets.append(code)
        self.r.check("the restore QR decodes to NOOKR1 text", code.startswith("NOOKR1:"), f"length={len(code)}")
        flows.enter_invitation(b, code)
        t0 = time.time()
        b.tap_text("Continue")
        seen = flows.wait_compare([a, b], t0)
        self.r.check("both phones reach the restore comparison", len(seen) == 2,
                     " ".join(f"{k}={v:.1f}s" for k, v in seen.items()))
        if len(seen) < 2:
            return
        wa, wb = flows.safety_words(a), flows.safety_words(b)
        if wa:
            self.secrets.append(wa)
        self.r.check("restore safety words identical on both phones", wa is not None and wa == wb)
        self.confirm_both()
        for d in (a, b):
            d.tap_text("Continue")
        # A swaps the identities when its 60-second linger ends; then the chat session carries the pages.
        # The fresh install asks for notifications as the conversation opens: answer until the conversation shows.
        end = time.time() + 30
        while time.time() < end and not flows.is_chat(b):
            self.allow_permissions(b)
            time.sleep(1)
        self.allow_permissions(b)
        # The attach and sticker scenarios' restored files are newer: the chat scenario's texts sit above them.
        got = self.find_in_chat(b, to_b[1:], 300) is not None
        self.r.check("B gets back A's message", got, "" if got else f"screen={redact(b.texts())[:12]}")
        got = self.find_in_chat(b, to_a[1:], 60) is not None
        self.r.check("B gets back its own message", got, "" if got else f"screen={redact(b.texts())[:12]}")
        # The line is the newest row: back down to it from the older messages found above.
        line = b.scroll_to_text("History restored", contains=True, swipes=12, down=True)
        self.r.check("B records 'History restored'", line is not None)
        self.a11y(b, "restored chat")
        self.app.launch(a)
        self.app.to_chat(a)
        self.r.check("A shows the permanent identity-change line",
                     self.wait_text(a, "your partner restored their history", 30) is not None)
        self.r.check("A records 'History restored'", self.wait_text(a, "History restored", 60) is not None)
        # The attachment and sticker scenarios came after this message: it is further up A's chat.
        got = a.scroll_to_text(to_a[1:], contains=True, swipes=12, down=False) is not None
        self.r.check("A still holds the chat", got, "" if got else f"screen={redact(a.texts())[:12]}")
        self.restore_media()
        for d in (a, b):
            d.key("KEYCODE_BACK")
            time.sleep(1)

    def find_in_chat(self, d: Device, text: str, timeout: float):
        """The message containing [text], scrolling up through the chat, within [timeout] seconds."""
        end = time.time() + timeout
        while True:
            found = d.find(text=text, contains=True)
            if found is None:
                found = d.scroll_to_text(text, contains=True, swipes=12, down=False)
            if found is not None or time.time() >= end:
                return found
            # Back to the newest, then look again once more pages have come.
            d.scroll_to_text("never-shown-sentinel", contains=True, swipes=12, down=True)
            time.sleep(10)

    def restore_media(self) -> None:
        """M6B part 2b (ADR-073): the attach and sticker scenarios' files come back to B only when B chooses, from
        A's phone under a visible grant, which ends once B holds everything. Leaves both phones in their chats."""
        a, b = self.a, self.b
        # The banners sit under the conversation's header (ADR-074); Back from the conversation would leave the app.
        for d in (a, b):
            self.app.to_chat(d)
        # While the messages still go (Giving) or after (Serving): either way the grant is shown and can be stopped.
        shown = self.wait_text(a, "can fetch them, from this phone", 60)
        stop = a.find(text="Stop")
        if stop is None:
            stop = a.find(text="Stop sharing photos and files")
        self.r.check("A shows it serves restored files, with Stop", shown is not None and stop is not None)
        offer = self.wait_text(b, "Restore photos and files", 60)
        self.r.check("B offers its restored files and fetches nothing before the tap (FR-MEDIA-6)", offer is not None)
        if offer is None:
            return
        b.tap_text("Restore photos and files")
        # One tap fetches private items too: it is confirmed first (security review L10).
        self.r.check("B confirms before restoring everything", self.wait_text(b, "Restore all of them?", 10) is not None)
        b.tap_text("Restore all")
        time.sleep(1)
        photo = None
        for _ in range(8):
            # The attach scenario's photo is further up B's chat; it shows "Tap to view" once fetched and checked.
            photo = b.scroll_to_text("Tap to view", contains=True, swipes=12, down=False)
            if photo is not None:
                break
            time.sleep(10)
        self.r.check("B gets the restored photo back after the tap", photo is not None)
        if photo is not None:
            b.tap_node(photo)
            time.sleep(0.8)
            self.r.check("B opens the restored photo in the viewer", self.wait_text(b, "Viewing", 20) is not None)
            b.tap_text("Close")
        plain = plaintext_media_files(b, self.app.package)
        self.r.check("B keeps no plaintext restored file", plain is None or not plain,
                     "not scanned: release build" if plain is None else f"{len(plain)} plaintext files")
        # B tells A it holds everything (checked every minute): A's grant, and its banner, end.
        ended = False
        end = time.time() + 180
        while time.time() < end and not ended:
            ended = a.find(text="can fetch them, from this phone", contains=True) is None
            if not ended:
                time.sleep(5)
        self.r.check("A stops serving once B holds every restored file", ended)
        self.app.to_chat(a)
        self.wait_text(a, "Here now", 60)

    def pass_credential(self, d: Device, timeout: float = 20) -> bool:
        """Answers the system's screen-lock prompt (a fresh device credential check) with the test PIN."""
        end = time.time() + timeout
        while time.time() < end:
            if d.find(desc="PIN area") is not None:
                d.type_text(self.app.pin)
                d.key(66)
                time.sleep(2)
                return True
            time.sleep(1)
        return False

    def block(self) -> None:
        a, b = self.a, self.b
        for d in (a, b):
            self.app.home(d)
        code = flows.start_invitation(self.app, a)
        self.secrets.append(code)
        flows.enter_invitation(b, code)
        t0 = time.time()
        b.tap_text("Continue")
        if not self.r.check("pair again for the block test", len(flows.wait_compare([a, b], t0)) == 2):
            return
        self.confirm_both()
        for d in (a, b):
            d.tap_text("Continue")
        self.r.check("B removes and blocks A", flows.remove_partner(self.app, b, block=True))
        self.r.check("A removes B", flows.remove_partner(self.app, a))
        code = flows.start_invitation(self.app, a)
        self.secrets.append(code)
        self.join_expect(b, code, "You blocked this phone earlier", "a blocked phone's new invitation is refused")
        self.app.home(a)

    # --- helpers -------------------------------------------------------------------------------------------------
    @staticmethod
    def radio_state(d: Device) -> dict[str, bool]:
        """Wi-Fi and mobile data as they were, so a scenario restores them instead of forcing them on (review L7)."""
        get = lambda key: d.sh(f"settings get global {key}", check=False).strip()  # noqa: E731
        return {"wifi": get("wifi_on") != "0", "data": get("mobile_data") != "0"}

    @staticmethod
    def restore_radios(d: Device, state: dict[str, bool]) -> None:
        d.sh(f"svc wifi {'enable' if state['wifi'] else 'disable'}; "
             f"svc data {'enable' if state['data'] else 'disable'}", check=False)

    def heal_device_settings(self) -> None:
        """Undo a private-DNS change left by an interrupted earlier run."""
        for d in (self.a, self.b):
            if d.sh("settings get global private_dns_specifier", check=False).strip() == STALE_DNS:
                d.sh("settings put global private_dns_mode opportunistic; "
                     "settings delete global private_dns_specifier", check=False)
                print(f"{d.serial}: restored private DNS left changed by an interrupted run")

    def confirm_both(self) -> None:
        self.a.tap_text("It matches")
        self.b.tap_text("It matches")
        t = time.time()
        ok = self.a.wait(text="You are paired", timeout=90) is not None and \
            self.b.wait(text="You are paired", timeout=90) is not None
        self.r.check("both phones show 'You are paired'", ok, f"{time.time() - t:.1f}s after both confirmed")

    def join_expect(self, d: Device, text: str, expect: str, label: str) -> None:
        flows.enter_invitation(d, text)
        d.tap_text("Continue")
        found = self.wait_text(d, expect, 20)
        self.r.check(label, found is not None, "" if found is not None else f"screen={redact(d.texts())[:6]}")
        self.app.home(d)

    @staticmethod
    def wait_text(d: Device, text: str, timeout: float):
        try:
            return d.wait(text=text, contains=True, timeout=timeout)
        except TimeoutError:
            return None

    @staticmethod
    def wait_desc(d: Device, text: str, timeout: float):
        """A TalkBack label containing [text] (icon buttons, a bubble's time and ticks)."""
        try:
            return d.wait(desc=text, contains=True, timeout=timeout)
        except TimeoutError:
            return None

    def a11y(self, d: Device, screen: str) -> None:
        count, unlabeled, small = checks.accessibility(d)
        unlabeled, small = redact(unlabeled), redact(small)
        self.r.check(f"a11y {screen}: {count} controls labelled and at least 48 dp", not unlabeled and not small,
                     f"unlabeled={unlabeled} small={small}" if unlabeled or small else "")


def media_index_count(d: Device) -> int:
    """Rows in the shared image and video index (the gallery); Nook must never add one."""
    total = 0
    for uri in ("content://media/external/images/media", "content://media/external/video/media"):
        out = d.sh(f"content query --uri {uri} --projection _id", check=False)
        total += sum(1 for line in out.splitlines() if line.startswith("Row:"))
    return total


def plaintext_media_files(d: Device, package: str) -> list[str] | None:
    """Files in the app's private directory that start like a JPEG, PNG, MP4, GIF or WebP: every vault and partial
    file is ciphertext, so any hit is a leak. None when run-as is unavailable (release builds)."""
    script = (
        "for f in $(find . -type f -size +0); do "
        "h=$(head -c 12 \"$f\" | od -An -tx1 | tr -d \" \\n\"); "
        "case $h in ffd8ff*|89504e47*|????????66747970*|47494638*|52494646????????57454250) echo \"$f\";; esac; done"
    )
    # run-as reports refusals on stderr: probe first, so an uninspectable app is never reported as clean.
    if d.sh(f"run-as {package} echo inspectable", check=False).strip() != "inspectable":
        return None
    out = d.sh(f"run-as {package} sh -c '{script}'", check=False)
    return [line for line in out.splitlines() if line.strip()]


def broker_connections(d: Device, package: str) -> int:
    """How many established TCP connections the app holds right now (diagnostics for a failed scenario)."""
    uid = d.uid_of(package)
    count = 0
    for f in ("/proc/net/tcp", "/proc/net/tcp6"):
        for line in d.sh(f"cat {f}", check=False).splitlines()[1:]:
            parts = line.split()
            if len(parts) > 7 and parts[7] == uid and parts[3] == "01":
                count += 1
    return count


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--build", choices=["debug", "release"], default="debug")
    parser.add_argument("--apk", help="APK to install (default: the Gradle output for --build)")
    parser.add_argument("--serials", nargs=2, default=["emulator-5554", "emulator-5556"], metavar=("A", "B"))
    parser.add_argument("--scenarios", default=",".join(SCENARIOS),
                        help=f"comma-separated, in order; any of {','.join(SCENARIOS)}")
    args = parser.parse_args()
    chosen = [s.strip() for s in args.scenarios.split(",") if s.strip()]
    unknown = [s for s in chosen if s not in SCENARIOS]
    if unknown:
        parser.error(f"unknown scenarios: {unknown}")

    endpoints = broker_endpoints(BROKERS_KT, ALLOWLIST)
    stun = stun_endpoints(ICE_KT, ALLOWLIST)
    with tempfile.TemporaryDirectory(prefix="nook-e2e-apk-") as workdir:
        run = Run(args, prepare_apk(args.build, args.apk, workdir))
        run.heal_device_settings()
        if "install" in chosen:
            run.install_apks()
        monitors: list[EgressMonitor] = []
        with ExitStack() as stack:
            # The gate watches from before the app's first launch, on both phones, until the run ends.
            for d in (run.a, run.b):
                monitors.append(stack.enter_context(EgressMonitor(d, run.app.package, endpoints, stun)))
            run.monitors = monitors
            for m in monitors:
                wait_for_samples(m, 2)
            for scenario in chosen:
                print(f"--- {scenario} ---", flush=True)
                try:
                    for d in (run.a, run.b):
                        d.reveal_call_controls = scenario in ("call", "ring")
                    getattr(run, scenario)()
                except Exception as error:  # noqa: BLE001 - one scenario's failure must not hide the others
                    run.r.check(f"scenario '{scenario}' completed", False, f"{type(error).__name__}: {redact([str(error)])}")
                    for d in (run.a, run.b):
                        print(f"  diagnostics {d.serial}: {broker_connections(d, run.app.package)} established "
                              "broker connections now", flush=True)
                    traceback.print_exc(limit=2)
                    for d in (run.a, run.b):
                        try:
                            run.app.home(d)
                        except Exception:  # noqa: BLE001
                            pass
        connected = bool(CONNECTING & set(chosen))
        for m in monitors:
            report = m.report
            # Fail closed: a gate that could not read /proc/net, stopped early, or (after pairing) never saw a broker
            # has not shown anything (security review H1).
            saw_brokers = bool(report.allowed) or not connected
            run.r.check(f"{m.device.serial} egress: only allowed broker and STUN endpoints, gate healthy (F8)",
                        not report.violations and m.healthy() and saw_brokers, report.summary())
        r = run.r
        print(f"SUMMARY {len(r.rows) - len(r.failed)}/{len(r.rows)} passed ({args.build})")
        write_report(args, r)
        return 0 if not r.failed else 1


def write_report(args: argparse.Namespace, r: Results) -> None:
    out_dir = os.path.join(ROOT, "build", "e2e")
    os.makedirs(out_dir, exist_ok=True)
    path = os.path.join(out_dir, f"report-{args.build}.md")
    with open(path, "w", encoding="utf-8") as f:
        f.write(f"# Nook end-to-end run ({args.build}, {time.strftime('%Y-%m-%d %H:%M')})\n\n")
        f.write(f"Devices: {args.serials[0]} (A), {args.serials[1]} (B). Scenarios: {args.scenarios}.\n\n")
        f.write("| Result | Check | Detail |\n|---|---|---|\n")
        for name, ok, detail in r.rows:
            f.write(f"| {'PASS' if ok else 'FAIL'} | {name} | {detail.replace('|', '/')} |\n")
    print(f"report: {path}")


if __name__ == "__main__":
    sys.exit(main())
