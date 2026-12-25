"""adb and uiautomator driver for the Nook end-to-end runs (test tooling, never shipped).

Nothing here prints invitation text or safety words: screen dumps used in failure messages drop any string that
looks like an invitation, and callers keep secrets in memory only.
"""
from __future__ import annotations

import os
import re
import shutil
import subprocess
import time
import xml.etree.ElementTree as ET
from typing import Iterable

BOUNDS = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")


def sdk_root() -> str:
    for var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        if os.environ.get(var):
            return os.environ[var]
    local = os.environ.get("LOCALAPPDATA")
    if local:
        return os.path.join(local, "Android", "Sdk")
    return os.path.join(os.path.expanduser("~"), "Android", "Sdk")


def adb_path() -> str:
    exe = "adb.exe" if os.name == "nt" else "adb"
    candidate = os.path.join(sdk_root(), "platform-tools", exe)
    return candidate if os.path.exists(candidate) else (shutil.which("adb") or exe)


ADB = adb_path()


# Secrets seen during the run (invitations, safety words). Kept in memory only, to keep them out of any output.
SECRETS: set[str] = set()


def remember_secret(value: str | None) -> None:
    if value:
        SECRETS.add(value)
        SECRETS.update(w for w in value.split() if len(w) > 2)


def redact(texts: Iterable[str]) -> list[str]:
    """Screen text for failure messages, without invitations or safety words (review L6)."""
    def secret(t: str) -> bool:
        return "NOOK1" in t or "Safety words" in t or any(s in t for s in SECRETS)
    return [t[:60] for t in texts if t and not secret(t)]


class Device:
    def __init__(self, serial: str):
        self.serial = serial
        # In a call scenario: the controls fade over the partner's video (ADR-085) except Cover; a read that finds
        # them hidden taps the video once to bring them back, so every check sees the whole call screen.
        self.reveal_call_controls = False

    # --- raw adb -------------------------------------------------------------------------------------------------
    def adb(self, *args: str, check: bool = True, timeout: int = 120) -> str:
        r = subprocess.run([ADB, "-s", self.serial, *args], capture_output=True, text=True, timeout=timeout,
                           encoding="utf-8", errors="replace")
        if check and r.returncode != 0:
            raise RuntimeError(f"{self.serial}: adb {args[0]} failed: {r.stderr.strip()[:200]}")
        return r.stdout

    def sh(self, cmd: str, check: bool = True, timeout: int = 120) -> str:
        return self.adb("shell", cmd, check=check, timeout=timeout)

    def popen_shell(self, cmd: str) -> subprocess.Popen:
        return subprocess.Popen([ADB, "-s", self.serial, "shell", cmd], stdout=subprocess.PIPE,
                                stderr=subprocess.DEVNULL, text=True, encoding="utf-8", errors="replace")

    # --- device facts --------------------------------------------------------------------------------------------
    def uid_of(self, package: str) -> str | None:
        # The filter is a substring match (".debug" and ".test" packages also match): pick the exact line.
        out = self.sh(f"cmd package list packages -U {package}", check=False)
        m = re.search(rf"^package:{re.escape(package)} uid:(\d+)\s*$", out, re.MULTILINE)
        return m.group(1) if m else None

    def pid_of(self, package: str) -> str | None:
        out = self.sh(f"pidof {package}", check=False).strip()
        return out.split()[0] if out else None

    def density_scale(self) -> float:
        m = re.search(r"(\d+)\s*$", self.sh("wm density", check=False).strip())
        return int(m.group(1)) / 160 if m else 2.625

    def is_emulator(self) -> bool:
        return self.serial.startswith("emulator-")

    # --- UI ------------------------------------------------------------------------------------------------------
    def dump(self) -> ET.Element:
        for _ in range(5):
            # Shell-private storage, not /sdcard: the dump holds screen text (review L6).
            out = self.sh("uiautomator dump /data/local/tmp/nook_ui.xml >/dev/null 2>&1; "
                          "cat /data/local/tmp/nook_ui.xml; rm -f /data/local/tmp/nook_ui.xml", check=False)
            if "<hierarchy" in out:
                return ET.fromstring(out[out.index("<hierarchy"):])
            time.sleep(1)
        raise RuntimeError(f"{self.serial}: uiautomator dump failed")

    def nodes(self) -> list[ET.Element]:
        nodes = list(self.dump().iter("node"))
        if self.reveal_call_controls and self._call_controls_hidden(nodes):
            size = self.sh("wm size", check=False).strip().split()[-1]
            width, height = (int(v) for v in size.split("x")) if "x" in size else (1080, 2400)
            self.sh(f"input tap {width // 2} {height // 2}", check=False)
            time.sleep(0.5)
            nodes = list(self.dump().iter("node"))
        return nodes

    @staticmethod
    def _call_controls_hidden(nodes: list[ET.Element]) -> bool:
        """The call screen with only Cover showing: its End button (and the rest) faded over the video."""
        return any(n.get("text") == "Cover" for n in nodes) and not any(n.get("content-desc") == "End" for n in nodes)

    def texts(self) -> list[str]:
        return [n.get("text") or n.get("content-desc") for n in self.nodes()
                if (n.get("text") or n.get("content-desc"))]

    def find(self, text: str | None = None, desc: str | None = None, contains: bool = False,
             nodes: list[ET.Element] | None = None) -> ET.Element | None:
        for n in nodes if nodes is not None else self.nodes():
            for attr, want in (("text", text), ("content-desc", desc)):
                if want is None:
                    continue
                got = n.get(attr) or ""
                if (want in got) if contains else (got == want):
                    return n
        return None

    def wait(self, text: str | None = None, desc: str | None = None, contains: bool = False,
             timeout: float = 60) -> ET.Element:
        end = time.time() + timeout
        while time.time() < end:
            n = self.find(text, desc, contains)
            if n is not None:
                return n
            time.sleep(1)
        raise TimeoutError(f"{self.serial}: '{text or desc}' not shown in {timeout:.0f}s; "
                           f"screen: {redact(self.texts())[:10]}")

    def tap_node(self, n: ET.Element) -> None:
        x1, y1, x2, y2 = map(int, BOUNDS.match(n.get("bounds")).groups())
        self.sh(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")

    def tap_text(self, text: str, contains: bool = False, timeout: float = 60) -> None:
        """Taps the control showing [text], or an icon button whose label is [text] (ADR-074)."""
        self.tap_node(self.wait(text=text, desc=text, contains=contains, timeout=timeout))
        time.sleep(0.8)

    def tap_desc(self, label: str, timeout: float = 60) -> None:
        """Taps the icon button labelled [label] only, never a text that reads the same (a partner's status)."""
        self.tap_node(self.wait(desc=label, timeout=timeout))
        time.sleep(0.8)

    def scroll_to_text(self, text: str, contains: bool = False, swipes: int = 8, down: bool = True,
                       last: bool = False) -> ET.Element | None:
        """Scrolls a vertical list (down: towards its end) until [text] is on screen; None if it never appears.
        [last] picks the last match on screen, for a button that repeats a heading's words."""
        size = self.sh("wm size", check=False).strip().split()[-1]
        width, height = (int(v) for v in size.split("x")) if "x" in size else (1080, 2400)
        for _ in range(swipes + 1):
            nodes = self.nodes()
            matches = [n for n in nodes if self.find(text=text, contains=contains, nodes=[n]) is not None]
            if matches and (not last or len(matches) > 1):
                return matches[-1] if last else matches[0]
            x = width // 2
            # The lower part of the screen: a banner pinned above a list (ADR-074) does not scroll with it.
            start, end = (height * 8 // 10, height * 4 // 10) if down else (height * 4 // 10, height * 8 // 10)
            self.sh(f"input swipe {x} {start} {x} {end} 300", check=False)
            time.sleep(0.8)
        return None

    def key(self, code: int | str) -> None:
        self.sh(f"input keyevent {code}")

    def type_text(self, s: str) -> None:
        # `input text` needs spaces escaped; the command line is visible to other shell users of a test device only.
        self.sh("input text " + s.replace(" ", "%s"))

    # --- logs ----------------------------------------------------------------------------------------------------
    def logcat_clear(self) -> None:
        self.adb("logcat", "-c", check=False)

    def device_time(self) -> str:
        """The device clock in logcat's -T format, to read logs since a moment without clearing them."""
        return self.sh("date +'%m-%d %H:%M:%S.000'", check=False).strip()

    def logcat(self, uid: str | None = None, since: str | None = None) -> str:
        args = ["logcat", "-d", "-v", "threadtime"]
        if uid:
            args.append(f"--uid={uid}")
        if since:
            args += ["-T", since]
        return self.adb(*args, check=False, timeout=180)
