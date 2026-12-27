#!/usr/bin/env python3
"""Writes nook-update.txt, the manifest the in-app updater reads from every GitHub Release (ADR-057).

Format (the Kotlin parser is core/update UpdateManifestParser; `check` below mirrors it):

    format=nook-update/1
    version=0.1.3
    apk=universal Nook-0.1.3-universal.apk 10704987 <64 lowercase hex sha256>
    note=Pairing says when the phone is offline

Notes come from GitHub's generated release notes (merged pull request titles): attribution and the Conventional
Commits prefix are removed, control and bidirectional-override characters drop a note, and at most eight are kept.

Commands (standard library only):
  build --version V --dist DIR --notes FILE [--artifact Nook] [--out FILE]
  check FILE [--artifact Nook]
  selftest
"""
from __future__ import annotations

import argparse
import hashlib
import os
import re
import sys
import tempfile
import unicodedata
import unittest

FORMAT = "nook-update/1"
FILE_NAME = "nook-update.txt"
MAX_BYTES = 16 * 1024
MAX_LINE = 512
MAX_APKS = 8
MAX_NOTES = 8
MAX_NOTE_CHARS = 200
MAX_APK_BYTES = 256 * 1024 * 1024
VERSION = re.compile(r"([0-9]{1,4})\.([0-9]{1,2})\.([0-9]{1,2})")  # ASCII digits only
ABI = re.compile(r"[a-z0-9_-]{1,24}")
SHA256 = re.compile(r"[0-9a-f]{64}")
SIZE = re.compile(r"[1-9][0-9]{0,11}")
# Same rule as UpdateManifestParser.cleanNote: control, format (bidi, zero-width, BOM, tags), line and paragraph
# separators, surrogates and private use drop the note.
UNSAFE_CATEGORIES = {"Cc", "Cf", "Zl", "Zp", "Cs", "Co"}
BULLET = re.compile(r"^\s*[*-]\s+(.+)$")
ATTRIBUTION = re.compile(r"\s+by\s+@[\w-]+(?:\[bot\])?\s+in\s+\S+\s*$")
CONVENTIONAL = re.compile(r"^[a-z]+(?:\([^)]*\))?!?:\s*")
HEADING = re.compile(r"^\s*#+\s*(.*)$")


class ManifestError(Exception):
    pass


def sha256_of(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 16), b""):
            h.update(chunk)
    return h.hexdigest()


def safe_note(text: str) -> str | None:
    text = text.strip()
    if not text or len(text) > MAX_NOTE_CHARS:
        return None
    if any(unicodedata.category(c) in UNSAFE_CATEGORIES for c in text):
        return None
    return text


def highlights(notes_md: str) -> list[str]:
    """GitHub's generated notes -> short plain lines ("feat(ui): x by @u in <url>" -> "X")."""
    out: list[str] = []
    skipping = False
    # Split on "\n" only, like the Kotlin parser: U+2028 and friends stay inside a line, and drop its note.
    for line in (raw.removesuffix("\r") for raw in notes_md.split("\n")):
        heading = HEADING.match(line)
        if heading:
            skipping = heading.group(1).strip().lower() == "new contributors"
            continue
        if skipping:
            continue
        bullet = BULLET.match(line)
        if not bullet:
            continue
        text = CONVENTIONAL.sub("", ATTRIBUTION.sub("", bullet.group(1))).strip()
        note = safe_note(text[:1].upper() + text[1:]) if text else None
        if note:
            out.append(note)
        if len(out) == MAX_NOTES:
            break
    return out


def build(version: str, dist: str, notes_md: str, artifact: str) -> str:
    if not VERSION.fullmatch(version):
        raise ManifestError(f"not a release version: {version!r}")
    pattern = re.compile(re.escape(f"{artifact}-{version}-") + r"([a-z0-9_-]{1,24})\.apk")
    apks = []
    for name in sorted(os.listdir(dist)):
        m = pattern.fullmatch(name)
        if m:
            path = os.path.join(dist, name)
            apks.append(f"apk={m.group(1)} {name} {os.path.getsize(path)} {sha256_of(path)}")
    if not apks:
        raise ManifestError(f"no {artifact}-{version}-<abi>.apk in {dist}")
    lines = [f"format={FORMAT}", f"version={version}", *apks, *(f"note={n}" for n in highlights(notes_md))]
    text = "\n".join(lines) + "\n"
    check(text, artifact)
    return text


def check(text: str, artifact: str) -> None:
    """Mirror of the app's parser: raises ManifestError for anything the updater would refuse."""
    if len(text.encode("utf-8")) > MAX_BYTES:
        raise ManifestError("manifest too large")
    lines = [line.removesuffix("\r") for line in text.split("\n")]
    body = [line for line in lines if line.strip()]
    if not body or body[0] != f"format={FORMAT}":
        raise ManifestError("first line must be the format")
    version, apks = None, []
    for line in body[1:]:
        if len(line) > MAX_LINE:
            raise ManifestError("line too long")
        key, _, value = line.partition("=")
        if key == "format":
            raise ManifestError("format twice")
        if key == "version":
            if version is not None or not VERSION.fullmatch(value):
                raise ManifestError("bad or repeated version")
            version = value
        elif key == "apk":
            apks.append(value)
    if version is None or not apks or len(apks) > MAX_APKS:
        raise ManifestError("missing version or APKs")
    abis = set()
    for value in apks:
        parts = value.split(" ")
        if len(parts) != 4:
            raise ManifestError("apk needs four fields")
        abi, name, size, digest = parts
        ok = (ABI.fullmatch(abi) and SIZE.fullmatch(size) and SHA256.fullmatch(digest)
              and name == f"{artifact}-{version}-{abi}.apk" and 1 <= int(size) <= MAX_APK_BYTES and abi not in abis)
        if not ok:
            raise ManifestError(f"bad apk line: {value!r}")
        abis.add(abi)


# ------------------------------------------------------------------------------------------------------- tests
class ManifestTests(unittest.TestCase):
    NOTES = (
        "## What's Changed\n"
        "* feat(pairing): show when the phone is offline by @alex in https://github.com/o/r/pull/3\n"
        "* fix: crash on empty invitation by @dependabot[bot] in https://github.com/o/r/pull/4\n"
        "* docs: \u202eevil by @x in https://github.com/o/r/pull/5\n"
        "\n## New Contributors\n* @alex made their first contribution in https://github.com/o/r/pull/3\n"
        "\n**Full Changelog**: https://github.com/o/r/commits/v0.1.3\n"
    )

    def test_unsafe_notes(self):
        for bad in ["a\u200bb", "bom\ufeff", "line\u2028sep", "tag \U000E0041", "private \ue000", "bell \x07",
                    "bidi \u202e", "x" * (MAX_NOTE_CHARS + 1), "  "]:
            self.assertIsNone(safe_note(bad), repr(bad))
        self.assertEqual(safe_note("  Fixed pairing on Android 8 é 😀 "), "Fixed pairing on Android 8 é 😀")
        self.assertIsNone(VERSION.fullmatch("0.1.\u0669"))

    def test_highlights(self):
        self.assertEqual(highlights(self.NOTES), ["Show when the phone is offline", "Crash on empty invitation"])
        many = "\n".join(f"* fix: item {i} by @a in https://x/{i}" for i in range(20))
        self.assertEqual(len(highlights(many)), MAX_NOTES)

    def test_build_and_check(self):
        with tempfile.TemporaryDirectory() as d:
            with open(os.path.join(d, "Nook-0.1.3-universal.apk"), "wb") as f:
                f.write(b"apk-bytes")
            open(os.path.join(d, "SHA256SUMS.txt"), "w").close()
            open(os.path.join(d, "Nook-0.1.2-universal.apk"), "w").close()
            text = build("0.1.3", d, self.NOTES, "Nook")
        lines = text.splitlines()
        self.assertEqual(lines[0], "format=nook-update/1")
        self.assertEqual(lines[1], "version=0.1.3")
        self.assertEqual(lines[2], f"apk=universal Nook-0.1.3-universal.apk 9 {hashlib.sha256(b'apk-bytes').hexdigest()}")
        self.assertEqual(lines[3], "note=Show when the phone is offline")

    def test_build_with_abi_splits(self):
        # ADR-112: the release ships one APK per ABI next to the universal one; every one is listed, the SBOM and
        # checksums are not, and the app picks the phone's ABI first (UpdateManifest.pickApk).
        names = ["arm64-v8a", "armeabi-v7a", "universal", "x86_64"]
        with tempfile.TemporaryDirectory() as d:
            for abi in names:
                with open(os.path.join(d, f"Nook-0.1.3-{abi}.apk"), "wb") as f:
                    f.write(abi.encode())
            open(os.path.join(d, "Nook-0.1.3-sbom.cdx.json"), "w").close()
            open(os.path.join(d, "SHA256SUMS.txt"), "w").close()
            text = build("0.1.3", d, "", "Nook")
        apks = [line.split(" ")[0].removeprefix("apk=") for line in text.splitlines() if line.startswith("apk=")]
        self.assertEqual(apks, names)
        check(text, "Nook")

    def test_build_refuses(self):
        with tempfile.TemporaryDirectory() as d:
            with self.assertRaises(ManifestError):
                build("0.1.3", d, "", "Nook")  # no APK
            with self.assertRaises(ManifestError):
                build("0.1.3-rc", d, "", "Nook")

    def test_check_mirrors_the_app(self):
        h = "ab" * 32
        good = f"format=nook-update/1\nversion=0.1.3\napk=universal Nook-0.1.3-universal.apk 10 {h}\n"
        check(good, "Nook")
        for bad in (
            "", "version=0.1.3", good.replace("nook-update/1", "nook-update/2"),
            good + "version=0.1.4\n", good + f"apk=universal Nook-0.1.3-universal.apk 10 {h}\n",
            good.replace("universal.apk 10", "universal.apk 0"), good.replace(h, h.upper()),
            good.replace("Nook-0.1.3", "Evil-0.1.3"), good + "note=" + "x" * 600 + "\n",
        ):
            with self.assertRaises(ManifestError, msg=bad[:60]):
                check(bad, "Nook")


# ------------------------------------------------------------------------------------------------------- CLI
def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    b = sub.add_parser("build")
    b.add_argument("--version", required=True)
    b.add_argument("--dist", required=True)
    b.add_argument("--notes", required=True, help="markdown release notes (GitHub generated)")
    b.add_argument("--artifact", default="Nook")
    b.add_argument("--out")
    c = sub.add_parser("check")
    c.add_argument("file")
    c.add_argument("--artifact", default="Nook")
    sub.add_parser("selftest")
    a = ap.parse_args(argv)
    try:
        if a.cmd == "selftest":
            suite = unittest.defaultTestLoader.loadTestsFromTestCase(ManifestTests)
            return 0 if unittest.TextTestRunner(verbosity=2).run(suite).wasSuccessful() else 1
        if a.cmd == "check":
            with open(a.file, encoding="utf-8") as f:
                check(f.read(), a.artifact)
            print(f"OK: {a.file}")
            return 0
        with open(a.notes, encoding="utf-8") as f:
            text = build(a.version, a.dist, f.read(), a.artifact)
        out = a.out or os.path.join(a.dist, FILE_NAME)
        with open(out, "w", encoding="utf-8", newline="\n") as f:
            f.write(text)
        print(text, end="")
        return 0
    except (ManifestError, OSError) as e:
        print(f"ERROR: {e}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
