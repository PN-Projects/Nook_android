"""The app's screens as steps: unlock, onboarding, invitation, join, comparison, removal.

Screen text comes from the string resources of feature:onboarding and feature:pairing; when copy changes there, it
changes here. Invitation text and safety words stay in memory and are never printed or written to disk.
"""
from __future__ import annotations

import glob
import os
import tempfile
import time

from .adb import Device, remember_secret

HOME_TITLE = "Bring your partner in"
# ADR-074: a verified pair's home is the conversation; Our space is one tap away in its header.
CHAT_MORE = "More options"
SPACE_TITLE = "Our space"
SPACE_BACK = "Back to the conversation"


def is_chat(d: Device) -> bool:
    return d.find(desc=CHAT_MORE) is not None


def is_paired_home(d: Device) -> bool:
    return is_chat(d) or d.find(text=SPACE_TITLE) is not None
COMPARE_TITLE = "Compare your safety words"
JOINING_TITLE = "Reaching your partner"
OFFLINE_NOTICE = "Offline. Pairing continues"
HELPERS_NOTICE = "reach Nook"  # "Can't reach Nook's connection helpers yet." (apostrophes vary in dumps)


class App:
    def __init__(self, package: str, pin: str):
        self.package = package
        self.pin = pin

    def launch(self, d: Device, timeout: float = 20) -> None:
        """Brings Nook to the front and passes the app lock (the system credential screen) when it appears."""
        # The ordinary launcher alias (ADR-112): MainActivity itself is not exported.
        d.sh(f"input keyevent 224; wm dismiss-keyguard; am start -W -n {self.package}/nook.app.Launcher "
             ">/dev/null")
        end = time.time() + timeout
        clear = 0
        while time.time() < end and clear < 2:
            time.sleep(1.2)
            nodes = d.nodes()
            if d.find(desc="PIN area", nodes=nodes) is not None:
                d.type_text(self.pin)
                d.key(66)
                clear = 0
                time.sleep(2)
            elif d.find(text="Unlock to continue.", nodes=nodes) is not None:
                # Nook's own lock screen with no system prompt up (it was dismissed, or the app restarted): ask again.
                d.tap_text("Unlock")
                clear = 0
                time.sleep(1.5)
            elif any(n.get("package") == self.package for n in nodes):
                clear += 1  # The prompt can appear just after the app's first frame: look twice.
            else:
                clear = 0

    def install(self, d: Device, apk: str) -> None:
        d.adb("uninstall", self.package, check=False)
        d.adb("install", "-r", apk, timeout=300)

    def onboard(self, d: Device) -> None:
        self.launch(d)
        d.tap_text("Continue")
        d.tap_text("Make my keys")
        time.sleep(2)
        d.tap_text("Start")
        d.wait(text=HOME_TITLE, timeout=20)

    def home(self, d: Device) -> bool:
        """The app's home: the pairing home, or, once paired, the conversation or Our space (ADR-074)."""
        self.launch(d)
        for _ in range(4):
            if d.find(text=HOME_TITLE) is not None or is_paired_home(d):
                return True
            # "It does not match" ends a comparison a scenario left open (it saves nothing).
            for label in ("Back", "Cancel", "Start again", "Continue", "It does not match"):
                if d.find(text=label) is not None:
                    d.tap_text(label)
                    break
            else:
                d.key(4)
                time.sleep(1)
                self.launch(d)
            time.sleep(1)
        return d.find(text=HOME_TITLE) is not None or is_paired_home(d)

    def to_chat(self, d: Device) -> bool:
        """The conversation, the paired home (ADR-074): from Our space by its Back, otherwise from a fresh launch."""
        if is_chat(d):
            return True
        if d.find(text=SPACE_TITLE) is None:
            self.home(d)
        if d.find(desc=SPACE_BACK) is not None:
            d.tap_text(SPACE_BACK)
        for attempt in range(2):
            try:
                d.wait(desc=CHAT_MORE, timeout=20)
                return True
            except TimeoutError:
                if attempt == 1 or d.find(text="Unlock to continue.") is None:
                    raise
            self.launch(d)  # The lock came back after launch returned (a slow system prompt): pass it again.
        return False

    def to_settings(self, d: Device) -> None:
        """Settings: the conversation header's overflow, or Our space's header (an unverified pair's home)."""
        if not is_paired_home(d):
            self.home(d)
        if is_chat(d):
            d.tap_text(CHAT_MORE)
        d.tap_text("Settings")

    def leave(self, d: Device) -> None:
        d.key(3)  # HOME: Nook locks behind it
        time.sleep(3)

    def in_foreground(self, d: Device) -> bool:
        return self.package in d.sh("dumpsys window | grep -m1 mCurrentFocus", check=False)


def capture_invitation(d: Device) -> str:
    """The "camera pointed at the screen" path: the emulator's host-side capture, decoded by zxing-cpp.

    FLAG_SECURE blanks in-device screenshots, so this needs an emulator. The image holds the invitation, so it lives
    in a private temporary directory that is deleted as soon as the code is read.
    """
    if not d.is_emulator():
        raise RuntimeError("QR capture needs an emulator (FLAG_SECURE blanks device screenshots)")
    import zxingcpp  # noqa: PLC0415 - optional dependency, only for this step
    from PIL import Image  # noqa: PLC0415

    with tempfile.TemporaryDirectory(prefix="nook-e2e-") as out:
        d.adb("emu", "screenrecord", "screenshot", out)
        time.sleep(1.5)
        shots = glob.glob(os.path.join(out, "*.png"))
        if not shots:
            return ""
        with Image.open(shots[0]) as image:
            found = zxingcpp.read_barcodes(image)
        code = found[0].text if found else ""
        remember_secret(code)
        return code


def start_invitation(app: App, d: Device) -> str:
    d.tap_text("Invite my partner")
    d.wait(text="Your invitation", timeout=20)
    return capture_invitation(d)


def enter_invitation(d: Device, code: str) -> None:
    d.tap_text("I have an invitation")
    d.tap_node(d.wait(text="Invitation", timeout=20))
    time.sleep(0.4)
    # A busy emulator drops keys from one long `input text`: type in chunks and check the field holds all of it.
    for _ in range(3):
        for i in range(0, len(code), 24):
            d.type_text(code[i:i + 24])
            time.sleep(0.3)
        time.sleep(0.6)
        typed = next((n.get("text") for n in d.nodes() if (n.get("text") or "").startswith(code[:6])), "")
        if typed == code:
            break
        d.sh("input keyevent KEYCODE_MOVE_END " + " ".join(["KEYCODE_DEL"] * (len(typed) + 8)), check=False)
        time.sleep(0.6)
    d.key(4)  # close the keyboard
    time.sleep(0.4)


def safety_words(d: Device) -> str | None:
    n = d.find(desc="Safety words:", contains=True)
    words = (n.get("content-desc") or "").split(":", 1)[1].strip() if n is not None else None
    remember_secret(words)
    return words


def wait_compare(devices: list[Device], t0: float, timeout: float = 150) -> dict[str, float]:
    end = time.time() + timeout
    seen: dict[str, float] = {}
    while time.time() < end and len(seen) < len(devices):
        for d in devices:
            if d.serial not in seen and d.find(text=COMPARE_TITLE) is not None:
                seen[d.serial] = time.time() - t0
        time.sleep(1)
    return seen


def remove_partner(app: App, d: Device, block: bool = False) -> bool:
    app.launch(d)
    if not is_paired_home(d):
        return d.find(text=HOME_TITLE) is not None
    app.to_settings(d)
    d.tap_text("Remove partner")
    d.tap_text("Remove and block" if block else "Remove")
    return d.wait(text=HOME_TITLE, timeout=20) is not None
