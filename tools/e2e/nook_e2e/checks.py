"""Device-side checks used by the runner: installation and manifest facts, autofill, logcat and accessibility."""
from __future__ import annotations

import ipaddress
import re
from contextlib import contextmanager
from typing import Iterator

from .adb import BOUNDS, Device

# Exactly what the merged manifest may request (config/manifest/permission-allowlist.txt), as dumpsys shows them.
EXPECTED_PERMISSIONS = {
    "android.permission.INTERNET",
    "android.permission.ACCESS_NETWORK_STATE",
    "android.permission.USE_BIOMETRIC",
    "android.permission.USE_FINGERPRINT",
    # In-app updates (ADR-057): an app-op the person grants in system settings; never granted by installation.
    "android.permission.REQUEST_INSTALL_PACKAGES",
    # Calls (M4, ADR-061): microphone and camera are asked when the person first calls; the rest are install-time.
    "android.permission.RECORD_AUDIO",
    "android.permission.CAMERA",
    "android.permission.MODIFY_AUDIO_SETTINGS",
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_MICROPHONE",
    "android.permission.FOREGROUND_SERVICE_CAMERA",
    # Call quality (M4A, ADR-063): Wi-Fi and CPU locks held only while a call is active.
    "android.permission.WAKE_LOCK",
    # Chat (M5, FR-CHAT-9): the neutral "New message" notification, asked when chat first opens.
    "android.permission.POST_NOTIFICATIONS",
    # Companion Link (M5B, ADR-067): its foreground service type, and the full-screen "Incoming call" notification.
    "android.permission.FOREGROUND_SERVICE_REMOTE_MESSAGING",
    "android.permission.USE_FULL_SCREEN_INTENT",
    # Ringing and alerts while Nook is closed (ADR-083): ring vibration, and the Companion Link after a reboot.
    "android.permission.VIBRATE",
    "android.permission.RECEIVE_BOOT_COMPLETED",
    # Delivery hold (ADR-084): its foreground service type, for at most two minutes after Nook leaves the screen.
    "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
    # Capture Shield (ADR-101): Android 14's screenshot and Android 15's recording callbacks; normal, install-time.
    "android.permission.DETECT_SCREEN_CAPTURE",
    "android.permission.DETECT_SCREEN_RECORDING",
    # Live location, part 1 (ADR-106): asked step by step at the first share, while in use only (never background
    # location); the typed permission of the visible location service.
    "android.permission.ACCESS_FINE_LOCATION",
    "android.permission.ACCESS_COARSE_LOCATION",
    "android.permission.FOREGROUND_SERVICE_LOCATION",
}
IPV4 = re.compile(r"(?<![\d.])(?:\d{1,3}\.){3}\d{1,3}(?![\d.])")
HEX_TOKEN = re.compile(r"(?<![\w:.])[0-9a-f:]{2,39}(?![\w:.])", re.IGNORECASE)
MAC = re.compile(r"(?<![\w:])(?:[0-9a-f]{2}:){5}[0-9a-f]{2}(?![\w:])", re.IGNORECASE)


def has_ipv6_or_mac(text: str) -> bool:
    """True if [text] holds an IPv6 address (any valid form, checked by ipaddress) or a MAC address."""
    if MAC.search(text):
        return True
    for token in HEX_TOKEN.findall(text):
        if token.count(":") < 2 or set(token) == {":"}:
            continue
        try:
            ipaddress.IPv6Address(token)
            return True
        except ValueError:
            continue
    return False
# Text that must never reach the app's log lines (CLAUDE.md rule 2, TEST_REPORT D3 and F9). The release build logs
# nothing of its own, so there any transport word is a leak; the debug build may name its own (redacted) events.
LOG_MARKERS = ("io.netty", "hivemq", "NOOK1:")
RELEASE_MARKERS = ("mqtt", "broker", "netty")


def requested_permissions(d: Device, package: str) -> set[str]:
    dump = d.sh(f"dumpsys package {package}")
    section = dump.split("requested permissions:", 1)[1] if "requested permissions:" in dump else ""
    perms = set()
    for line in section.splitlines()[1:]:
        if not line.startswith("      "):
            break
        perms.add(line.strip().split(":")[0])
    return {p for p in perms if not p.endswith(".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")}


def granted(d: Device, package: str, permission: str) -> bool:
    return f"{permission}: granted=true" in d.sh(f"dumpsys package {package}")


def private_flags(d: Device, package: str) -> str:
    m = re.search(r"privateFlags=\[([^\]]*)\]", d.sh(f"dumpsys package {package}"))
    return m.group(1) if m else ""


@contextmanager
def autofill_watch(d: Device, package: str) -> Iterator[dict]:
    """Counts autofill sessions the system opens for [package] while the block runs (TEST_REPORT F1).

    Uses the autofill service's own verbose log; the previous level is restored afterwards. The log is read from a
    start time instead of being cleared, so later log checks still see everything. Positive control, checked by hand
    on 2026-12-21: the Settings search field opens sessions that this count sees.
    """
    previous = d.sh("cmd autofill get log_level", check=False).strip() or "off"
    d.sh("cmd autofill set log_level verbose", check=False)
    since = d.device_time()
    result = {"sessions": 0}
    try:
        yield result
    finally:
        log = d.logcat(since=since)
        result["sessions"] = sum(1 for line in log.splitlines()
                                 if package in line and re.search(r"startSession|onFillRequest|requestAutofill", line))
        d.sh(f"cmd autofill set log_level {previous if previous in ('off', 'debug', 'verbose') else 'off'}",
             check=False)


def log_leaks(d: Device, package: str, secrets: list[str], release: bool) -> list[str]:
    """Kinds of forbidden content in every log line of the app's UID since install; never the content itself."""
    uid = d.uid_of(package)
    if uid is None:
        return ["app not installed; log not checked"]
    found = []
    text = d.logcat(uid=uid)
    if not text.strip():
        return ["no log lines read for the app (cannot confirm the check ran)"]
    lower = text.lower()
    for marker in LOG_MARKERS + (RELEASE_MARKERS if release else ()):
        if marker.lower() in lower and f"marker '{marker}'" not in found:
            found.append(f"marker '{marker}'")
    if IPV4.search(text):
        found.append("an IPv4 address")
    if has_ipv6_or_mac(text):
        found.append("an IPv6 or hardware address")
    if any(secret_in_log(s, text) for s in secrets):
        found.append("a pairing secret")
    return found


def secret_in_log(secret: str, text: str) -> bool:
    """Invitations and the whole safety-word phrase are looked for in every line of the app's process. A single
    safety word is looked for as a whole word in Nook's own lines (tag "Nook/"): the words are ordinary English, and
    framework lines in the same process ("driver", "started", "androidx.window") made the old substring check fail
    at random. Only Nook ever holds the words, so its own lines are where one could leak."""
    if not secret:
        return False
    if " " in secret or len(secret) > SINGLE_WORD_MAX:
        return secret in text
    own = "\n".join(line for line in text.splitlines() if " Nook/" in line)
    return re.search(r"(?<![A-Za-z])" + re.escape(secret) + r"(?![A-Za-z])", own, re.IGNORECASE) is not None


SINGLE_WORD_MAX = 24


def accessibility(d: Device) -> tuple[int, list[str], list[str]]:
    """Clickables, those without a label, and those under 48 dp (Material guidance; WCAG 2.5.5 is advisory)."""
    min_px = int(48 * d.density_scale()) - 2  # rounding tolerance
    nodes = d.nodes()
    clickables = [n for n in nodes if n.get("clickable") == "true" and not n.get("package", "").startswith(
        "com.android")]
    # A control cut off by a scrolling list's edge reports only its visible part: its size is not measured there.
    lists = [tuple(map(int, BOUNDS.match(n.get("bounds")).groups())) for n in nodes if n.get("scrollable") == "true"]

    def clipped(y1: int, y2: int) -> bool:
        return any(top <= y1 <= top + 1 or bottom - 1 <= y2 <= bottom for (_, top, _, bottom) in lists)

    unlabeled, small = [], []
    for n in clickables:
        x1, y1, x2, y2 = map(int, BOUNDS.match(n.get("bounds")).groups())
        label = (n.get("text") or n.get("content-desc") or "").strip()
        if not label:
            label = " ".join((c.get("text") or c.get("content-desc") or "") for c in n.iter("node")).strip()
        if not label:
            unlabeled.append(n.get("class") or "?")
        if ((x2 - x1) < min_px or (y2 - y1) < min_px) and not clipped(y1, y2):
            small.append(f"{(label[:20] or n.get('class'))} {x2 - x1}x{y2 - y1}px")
    return len(clickables), unlabeled, small
