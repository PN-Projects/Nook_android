#!/usr/bin/env python3
"""Nook versioning (ADR-056): the single implementation used by every CI workflow.

Policy
  * version.properties holds only `major=N`. Releases are git tags vMAJOR.MINOR.PATCH.
  * Each merge to main publishes the next version in the current major line:
      patch + 1 (default) or minor + 1 / patch 0 (pull request labelled "semver:minor").
    Minor and patch are 0..99: x.y.99 + patch -> x.(y+1).0; x.99.99 cannot bump (a major release is required).
  * The first release of a major line is N.0.0, except line 0 (pre-1.0), which starts at 0.1.0 because Android needs
    a positive versionCode.
  * A major release is a manual workflow. It requires version.properties to already say
    major = (latest released major + 1), merged through a pull request that changed only that file.

Commands (standard library only, so it runs anywhere CI does)
  validate [--changed-files FILE]   guard for pull requests and pushes to main
  next --bump patch|minor           next automatic version (pending=true while a major bump waits)
  major                             version for the manual major release
  code VERSION                      Android versionCode for VERSION
  selftest                          unit tests for the rules above
"""
from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
VERSION_FILE = "version.properties"
# Build files that must never carry a literal version (CI derives it from tags).
BUILD_FILES = (os.path.join("app", "build.gradle.kts"), "gradle.properties")
LIMIT = 100  # minor and patch are 0..LIMIT-1
TAG_RE = re.compile(r"^v([0-9]+)\.([0-9]+)\.([0-9]+)$")
HARD_CODED = (
    (re.compile(r"\bversionCode\s*=\s*[0-9]"), "versionCode"),
    (re.compile(r'\bversionName\s*=\s*"'), "versionName"),
    (re.compile(r"^\s*nook\.version(Code|Name)\s*[=:]", re.MULTILINE), "nook.versionCode/nook.versionName"),
)

Version = tuple[int, int, int]


class PolicyError(Exception):
    pass


# ----------------------------------------------------------------------------------------------------- pure logic
def parse_version_file(text: str) -> int:
    """Returns the major line. Only comments, blank lines and exactly one `major=N` are allowed."""
    major = None
    for n, raw in enumerate(text.splitlines(), 1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        m = re.fullmatch(r"major\s*=\s*([0-9]{1,4})", line)
        if not m:
            raise PolicyError(f"{VERSION_FILE}:{n}: only 'major=<integer>' is allowed, found {line!r}")
        if major is not None:
            raise PolicyError(f"{VERSION_FILE}:{n}: 'major' is defined more than once")
        major = int(m.group(1))
    if major is None:
        raise PolicyError(f"{VERSION_FILE}: missing 'major=<integer>'")
    return major


def parse_tags(tags: list[str]) -> list[Version]:
    out = []
    for t in tags:
        m = TAG_RE.match(t.strip())
        if m:
            v = tuple(int(x) for x in m.groups())
            if v[1] < LIMIT and v[2] < LIMIT:
                out.append(v)
    return sorted(out)


def fmt(v: Version) -> str:
    return "%d.%d.%d" % v


def version_code(v: Version) -> int:
    return v[0] * 10000 + v[1] * 100 + v[2]


def first_of_line(major: int) -> Version:
    return (0, 1, 0) if major == 0 else (major, 0, 0)


def next_auto(major: int, released: list[Version], bump: str) -> Version | None:
    """Next version for a merge to main, or None when a major bump is pending (manual release)."""
    if bump not in ("patch", "minor"):
        raise PolicyError(f"unknown bump {bump!r}")
    latest = released[-1] if released else None
    if latest is None:
        return first_of_line(major)  # the very first release
    if major == latest[0] + 1:
        return None  # the major line advanced: only the manual major-release workflow may publish
    if major != latest[0]:
        raise PolicyError(f"{VERSION_FILE} says major={major} but the latest release is {fmt(latest)}")
    _, minor, patch = latest
    if bump == "minor":
        minor, patch = minor + 1, 0
    else:
        patch += 1
        if patch >= LIMIT:
            minor, patch = minor + 1, 0
    if minor >= LIMIT:
        raise PolicyError(f"{fmt(latest)} is the last version of major line {major}: run a major release")
    return (major, minor, patch)


def major_release(major: int, released: list[Version]) -> Version:
    latest = released[-1] if released else None
    if latest is None:
        raise PolicyError("no release exists yet: the first release is published automatically on merge")
    if major != latest[0] + 1:
        raise PolicyError(
            f"{VERSION_FILE} must say major={latest[0] + 1} (latest release {fmt(latest)}) "
            f"before a major release; it says major={major}")
    v = first_of_line(major)
    if v in released:
        raise PolicyError(f"v{fmt(v)} already exists")
    return v


def validate(file_text: str | None, build_texts: dict[str, str], released: list[Version],
             changed: list[str] | None) -> list[str]:
    """Returns human-readable notes; raises PolicyError on any violation."""
    if file_text is None:
        raise PolicyError(f"{VERSION_FILE} is missing. It is required by the versioning policy (ADR-056).")
    major = parse_version_file(file_text)
    notes = [f"{VERSION_FILE}: major={major}"]
    for name, text in build_texts.items():
        for pattern, what in HARD_CODED:
            if pattern.search(text):
                raise PolicyError(f"{name} hard-codes {what}; versions come from {VERSION_FILE} and the release tags")
    latest = released[-1] if released else None
    if latest is None:
        if major not in (0, 1):
            raise PolicyError(f"no release exists yet, so major must be 0 or 1 (found {major})")
        notes.append(f"no releases yet: the first merge publishes {fmt(first_of_line(major))}")
    elif major == latest[0]:
        notes.append(f"latest release v{fmt(latest)}; next merge publishes v{fmt(next_auto(major, released, 'patch'))}")
    elif major == latest[0] + 1:
        if changed is not None:
            others = sorted(f for f in changed if f != VERSION_FILE)
            if VERSION_FILE in changed and others:
                raise PolicyError("a major-version bump must change ONLY version.properties; also changed: "
                                  + ", ".join(others))
        notes.append(f"major bump to {major} pending: after merge, run the 'Major release' workflow")
    else:
        raise PolicyError(f"major={major} is not allowed: the latest release is v{fmt(latest)}, so major must be "
                          f"{latest[0]} or {latest[0] + 1} (no skipping, no downgrades)")
    return notes


# ----------------------------------------------------------------------------------------------------- git and IO
def git_tags() -> list[str]:
    out = subprocess.run(["git", "tag", "--list", "v*"], cwd=ROOT, capture_output=True, text=True, check=True)
    return out.stdout.split()


def read(path: str) -> str | None:
    p = os.path.join(ROOT, path)
    if not os.path.exists(p):
        return None
    with open(p, encoding="utf-8") as f:
        return f.read()


def set_output(**kv: str) -> None:
    """Writes step outputs for GitHub Actions (prints only, locally)."""
    path = os.environ.get("GITHUB_OUTPUT")
    for k, v in kv.items():
        print(f"{k}={v}")
        if path:
            with open(path, "a", encoding="utf-8") as f:
                f.write(f"{k}={v}\n")


# ----------------------------------------------------------------------------------------------------- tests
class PolicyTests(unittest.TestCase):
    R = staticmethod(parse_tags)
    G = {"app/build.gradle.kts": "versionCode = nookVersionCode\nversionName = nookVersionName\n",
         "gradle.properties": "nook.releasesRepo=PN-Projects/Nook_android\n"}

    def test_first_releases(self):
        self.assertEqual(next_auto(0, [], "patch"), (0, 1, 0))
        self.assertEqual(next_auto(1, [], "minor"), (1, 0, 0))

    def test_patch_and_minor_bumps(self):
        rel = self.R(["v0.1.0", "v0.1.1"])
        self.assertEqual(next_auto(0, rel, "patch"), (0, 1, 2))
        self.assertEqual(next_auto(0, rel, "minor"), (0, 2, 0))

    def test_rollover_at_100(self):
        self.assertEqual(next_auto(1, self.R(["v1.3.99"]), "patch"), (1, 4, 0))
        for tags, bump in ((["v1.99.99"], "patch"), (["v1.99.5"], "minor")):
            with self.assertRaises(PolicyError):
                next_auto(1, self.R(tags), bump)

    def test_tags_sorted_numerically_and_junk_ignored(self):
        rel = self.R(["v0.1.9", "v0.1.10", "nightly", "v0.2", "v0.1.2", "v0.100.0", "0.5.0"])
        self.assertEqual(rel[-1], (0, 1, 10))

    def test_major_pending_blocks_auto_release(self):
        self.assertIsNone(next_auto(1, self.R(["v0.4.7"]), "patch"))

    def test_major_release(self):
        self.assertEqual(major_release(1, self.R(["v0.4.7"])), (1, 0, 0))
        for bad in (0, 2):
            with self.assertRaises(PolicyError):
                major_release(bad, self.R(["v0.4.7"]))
        with self.assertRaises(PolicyError):
            major_release(1, self.R(["v0.4.7", "v1.0.0"]))
        with self.assertRaises(PolicyError):
            major_release(1, [])

    def test_version_file_format(self):
        self.assertEqual(parse_version_file("# c\n\nmajor=3\n"), 3)
        self.assertEqual(parse_version_file("major=0"), 0)
        for bad in ("", "major=x", "major=1\nmajor=2", "major=1\nminor=2", "version=1.0.0", "major=-1", "major=99999"):
            with self.assertRaises(PolicyError, msg=bad):
                parse_version_file(bad)

    def test_validate(self):
        rel = self.R(["v0.2.3"])
        validate("major=0", self.G, rel, ["app/x.kt"])
        validate("major=1", self.G, rel, ["version.properties"])
        validate("major=0", self.G, [], None)
        bad = [
            (None, self.G, rel, []),                                     # missing file
            ("major=2", self.G, rel, ["version.properties"]),            # skipping a major
            ("major=0", self.G, self.R(["v1.0.0"]), []),                 # downgrade
            ("major=1", self.G, rel, ["version.properties", "app/x.kt"]),  # major bump smuggled into a feature PR
            ("major=0", {"app/build.gradle.kts": 'versionName = "9.9.9"'}, rel, []),
            ("major=0", {"app/build.gradle.kts": "versionCode = 7"}, rel, []),
            ("major=0", {"gradle.properties": "nook.versionCode=1\n"}, rel, []),
            ("major=2", self.G, [], []),                                  # first line must be 0 or 1
        ]
        for args in bad:
            with self.assertRaises(PolicyError, msg=repr(args[:2])):
                validate(*args)

    def test_version_code(self):
        self.assertEqual(version_code((0, 1, 0)), 100)
        self.assertEqual(version_code((2, 13, 7)), 21307)
        self.assertLess(version_code((0, 99, 99)), version_code((1, 0, 0)))
        self.assertLess(version_code((1, 99, 99)), version_code((2, 0, 0)))


# ----------------------------------------------------------------------------------------------------- CLI
def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    v = sub.add_parser("validate")
    v.add_argument("--changed-files", help="file with one changed path per line (pull requests)")
    n = sub.add_parser("next")
    n.add_argument("--bump", choices=["patch", "minor"], default="patch")
    sub.add_parser("major")
    c = sub.add_parser("code")
    c.add_argument("version")
    sub.add_parser("selftest")
    a = ap.parse_args(argv)
    try:
        if a.cmd == "selftest":
            suite = unittest.defaultTestLoader.loadTestsFromTestCase(PolicyTests)
            return 0 if unittest.TextTestRunner(verbosity=2).run(suite).wasSuccessful() else 1
        if a.cmd == "code":
            m = re.fullmatch(r"([0-9]+)\.([0-9]+)\.([0-9]+)", a.version)
            if not m:
                raise PolicyError(f"not a version: {a.version}")
            print(version_code(tuple(int(x) for x in m.groups())))
            return 0
        released = parse_tags(git_tags())
        if a.cmd == "validate":
            changed = None
            if a.changed_files:
                with open(a.changed_files, encoding="utf-8") as f:
                    changed = [line.strip() for line in f if line.strip()]
            builds = {name: read(name) or "" for name in BUILD_FILES}
            for note in validate(read(VERSION_FILE), builds, released, changed):
                print("OK:", note)
            return 0
        major = parse_version_file(read(VERSION_FILE) or "")
        if a.cmd == "next":
            nv = next_auto(major, released, a.bump)
            if nv is None:
                print(f"Major bump to {major} is pending: run the 'Major release' workflow.", file=sys.stderr)
                set_output(pending="true", version="")
            else:
                set_output(pending="false", version=fmt(nv), code=str(version_code(nv)))
            return 0
        if a.cmd == "major":
            mv = major_release(major, released)
            set_output(version=fmt(mv), code=str(version_code(mv)))
            return 0
    except PolicyError as e:
        prefix = "::error title=Versioning policy::" if os.environ.get("GITHUB_ACTIONS") else "ERROR: "
        print(f"{prefix}{e}", file=sys.stderr)
        return 1
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
