#!/usr/bin/env python3
"""Checks the CycloneDX SBOM that `:app:releaseSbom` writes before a release attaches it (ADR-112).

The SBOM lists the release runtime classpath. This check refuses one that is malformed, empty, names a module the
release allowlist does not (config/dependencies/allowlist.txt, the same list :app:checkForbiddenDependencies
enforces), carries a hash that is not a lowercase SHA-256, has a dangling dependency reference, or was built for
another version. It never changes the file.

Commands (standard library only):
  check FILE --allowlist FILE [--version V]
  selftest
"""
from __future__ import annotations

import argparse
import json
import re
import sys
import unittest

MAX_BYTES = 8 * 1024 * 1024
MAX_COMPONENTS = 5000
PURL = re.compile(r"pkg:maven/([A-Za-z0-9._%-]+)/([A-Za-z0-9._%-]+)@([A-Za-z0-9._%+-]+)")
SHA256 = re.compile(r"[0-9a-f]{64}")
SERIAL = re.compile(r"urn:uuid:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
APP_REF = "nook-app"


class SbomError(Exception):
    pass


def read_allowlist(text: str) -> set[str]:
    return {line.split("#", 1)[0].strip() for line in text.splitlines()} - {""}


def check(text: str, allowed: set[str], version: str | None = None) -> int:
    """Raises SbomError for anything a release must not attach; returns the number of components. O(n + e)."""
    if len(text.encode("utf-8")) > MAX_BYTES:
        raise SbomError("SBOM too large")
    try:
        bom = json.loads(text)
    except ValueError as e:
        raise SbomError(f"not JSON: {e}") from None
    if not isinstance(bom, dict) or bom.get("bomFormat") != "CycloneDX" or bom.get("specVersion") != "1.5":
        raise SbomError("not a CycloneDX 1.5 document")
    if not isinstance(bom.get("serialNumber"), str) or not SERIAL.fullmatch(bom["serialNumber"]):
        raise SbomError("bad serial number")
    # Total over any JSON (CLAUDE.md rule 6): every shape is checked before it is read, so input yields SbomError only.
    metadata = bom.get("metadata")
    app = metadata.get("component") if isinstance(metadata, dict) else None
    if not isinstance(app, dict) or app.get("bom-ref") != APP_REF or app.get("type") != "application":
        raise SbomError("metadata.component must be the application")
    if version is not None and app.get("version") != version:
        raise SbomError(f"built for version {app.get('version')!r}, expected {version!r}")
    components = bom.get("components")
    if not isinstance(components, list) or not components or len(components) > MAX_COMPONENTS:
        raise SbomError("components missing, empty or too many")
    refs = {APP_REF}
    for c in components:
        if not isinstance(c, dict):
            raise SbomError("component is not an object")
        purl = c.get("purl")
        m = PURL.fullmatch(purl) if isinstance(purl, str) else None
        if not m or c.get("bom-ref") != purl or c.get("type") != "library":
            raise SbomError(f"bad component {purl!r}")
        if (c.get("group"), c.get("name"), c.get("version")) != (m.group(1), m.group(2), m.group(3)):
            raise SbomError(f"coordinates disagree with the purl: {purl}")
        if f"{c['group']}:{c['name']}" not in allowed:
            raise SbomError(f"not in the release allowlist: {c['group']}:{c['name']}")
        hashes = c.get("hashes", [])
        if not isinstance(hashes, list):
            raise SbomError(f"hashes is not a list on {purl}")
        for h in hashes:
            if not isinstance(h, dict):
                raise SbomError(f"hash entry is not an object on {purl}")
            if h.get("alg") != "SHA-256" or not isinstance(h.get("content"), str) or not SHA256.fullmatch(h["content"]):
                raise SbomError(f"bad hash on {purl}")
        if purl in refs:
            raise SbomError(f"duplicate component {purl}")
        refs.add(purl)
    deps = bom.get("dependencies")
    if not isinstance(deps, list):
        raise SbomError("dependencies missing")
    listed = set()
    for d in deps:
        ref = d.get("ref") if isinstance(d, dict) else None
        targets = d.get("dependsOn") if isinstance(d, dict) else None
        if not isinstance(ref, str) or ref not in refs or not isinstance(targets, list) \
                or any(not isinstance(t, str) or t not in refs for t in targets):
            raise SbomError(f"dangling dependency entry for {ref!r}")
        listed.add(ref)
    if listed != refs:
        raise SbomError("every component and the application need a dependency entry")
    root = next(d for d in deps if d["ref"] == APP_REF)
    if not root["dependsOn"]:
        raise SbomError("the application depends on nothing")
    return len(components)


# ------------------------------------------------------------------------------------------------------- tests
class SbomTests(unittest.TestCase):
    H = "ab" * 32

    def good(self) -> dict:
        lib = "pkg:maven/androidx.core/core@1.0.0"
        dep = "pkg:maven/androidx.annotation/annotation@1.0.0"
        return {
            "bomFormat": "CycloneDX", "specVersion": "1.5", "version": 1,
            "serialNumber": "urn:uuid:12345678-1234-3234-8234-123456789abc",
            "metadata": {"component": {"type": "application", "bom-ref": APP_REF, "name": "Nook", "version": "0.1.3"}},
            "components": [
                {"type": "library", "bom-ref": lib, "purl": lib, "group": "androidx.core", "name": "core",
                 "version": "1.0.0", "hashes": [{"alg": "SHA-256", "content": self.H}]},
                {"type": "library", "bom-ref": dep, "purl": dep, "group": "androidx.annotation",
                 "name": "annotation", "version": "1.0.0"},
            ],
            "dependencies": [
                {"ref": APP_REF, "dependsOn": [lib]}, {"ref": lib, "dependsOn": [dep]}, {"ref": dep, "dependsOn": []},
            ],
        }

    ALLOWED = {"androidx.core:core", "androidx.annotation:annotation"}

    def test_good(self):
        self.assertEqual(check(json.dumps(self.good()), self.ALLOWED, "0.1.3"), 2)

    def test_refuses(self):
        cases = [
            lambda b: b.update(bomFormat="SPDX"),
            lambda b: b.update(serialNumber="urn:uuid:nope"),
            lambda b: b["metadata"]["component"].update(version="0.1.4"),
            lambda b: b.update(components=[]),
            lambda b: b["components"][0].update(purl="pkg:npm/x@1"),
            lambda b: b["components"][0].update(name="other"),
            lambda b: b["components"][0]["hashes"][0].update(content=self.H.upper()),
            lambda b: b["components"].append(dict(b["components"][0])),
            lambda b: b["dependencies"][1]["dependsOn"].append("pkg:maven/evil/evil@1"),
            lambda b: b["dependencies"].pop(),
            lambda b: b["dependencies"][0].update(dependsOn=[]),
            # Wrong shapes give SbomError, never AttributeError or TypeError (security review, ADR-112).
            lambda b: b.update(metadata=[]),
            lambda b: b.update(metadata="x"),
            lambda b: b["metadata"].update(component=[]),
            lambda b: b["components"].__setitem__(0, "x"),
            lambda b: b["components"][0].update(hashes="x"),
            lambda b: b["components"][0].update(hashes={"alg": "SHA-256"}),
            lambda b: b["components"][0].update(hashes=["x"]),
            lambda b: b["components"][0].update(hashes=[None]),
            lambda b: b["dependencies"].__setitem__(0, "x"),
            lambda b: b["dependencies"][0].update(ref=["nook-app"]),
            lambda b: b["dependencies"][0].update(dependsOn=[[1]]),
            lambda b: b["dependencies"][0].update(dependsOn=[{}]),
        ]
        for i, mutate in enumerate(cases):
            bom = self.good()
            mutate(bom)
            with self.assertRaises(SbomError, msg=f"case {i}"):
                check(json.dumps(bom), self.ALLOWED, "0.1.3")
        with self.assertRaises(SbomError):
            check(json.dumps(self.good()), {"androidx.core:core"})  # annotation not allow-listed
        with self.assertRaises(SbomError):
            check("{", self.ALLOWED)

    def test_allowlist_comments(self):
        self.assertEqual(read_allowlist("# c\na:b # why\n\n c:d \n"), {"a:b", "c:d"})


# ------------------------------------------------------------------------------------------------------- CLI
def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    c = sub.add_parser("check")
    c.add_argument("file")
    c.add_argument("--allowlist", required=True)
    c.add_argument("--version")
    sub.add_parser("selftest")
    a = ap.parse_args(argv)
    if a.cmd == "selftest":
        suite = unittest.defaultTestLoader.loadTestsFromTestCase(SbomTests)
        return 0 if unittest.TextTestRunner(verbosity=2).run(suite).wasSuccessful() else 1
    try:
        with open(a.allowlist, encoding="utf-8") as f:
            allowed = read_allowlist(f.read())
        with open(a.file, encoding="utf-8") as f:
            n = check(f.read(), allowed, a.version)
        print(f"OK: {a.file} ({n} components)")
        return 0
    except (SbomError, OSError) as e:
        print(f"ERROR: {e}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
