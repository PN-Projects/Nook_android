"""Deterministic font preparation for the Nook asset pipeline (COUPLE_UI_AND_ASSETS.md section 3.6).

Instances the upstream variable fonts (all SIL OFL 1.1, from github.com/google/fonts) into the few static styles the
design system uses, then subsets them to Latin ranges to stay inside the 1.5 MB font budget. Glyphs outside these
ranges fall back to the platform fonts at render time, so other scripts still display.

Usage (offline, run with an isolated interpreter):
    python -I tools/assets/prepare_fonts.py <downloaded-fonts-dir> <core/assets/src/main/res/font>
Requires fontTools 4.60.1.
"""

import sys
from pathlib import Path

from fontTools import subset
from fontTools.ttLib import TTFont
from fontTools.varLib import instancer

# Basic Latin, Latin-1, Latin Extended-A, general punctuation, currency, arrows used in copy, and a few symbols.
UNICODE_RANGES = "U+0020-007E,U+00A0-00FF,U+0100-017F,U+2010-2027,U+2030-205E,U+20A0-20C0,U+2190-2193,U+2122,U+2212"

# (source file, output resource name, axis locations)
STYLES = [
    ("SourceSans3.ttf", "nook_sans_regular.ttf", {"wght": 400}),
    ("SourceSans3.ttf", "nook_sans_medium.ttf", {"wght": 500}),
    ("SourceSans3.ttf", "nook_sans_semibold.ttf", {"wght": 600}),
    # Fraunces: maximum softness, no "wonky" alternates, display optical size.
    ("Fraunces.ttf", "nook_serif_regular.ttf", {"wght": 400, "SOFT": 100, "WONK": 0, "opsz": 72}),
    ("Fraunces.ttf", "nook_serif_semibold.ttf", {"wght": 600, "SOFT": 100, "WONK": 0, "opsz": 72}),
    ("Fraunces.ttf", "nook_serif_light.ttf", {"wght": 300, "SOFT": 100, "WONK": 0, "opsz": 144}),
    ("Caveat.ttf", "nook_hand_medium.ttf", {"wght": 500}),
]


def build(source_dir: Path, output_dir: Path) -> None:
    output_dir.mkdir(parents=True, exist_ok=True)
    options = subset.Options()
    options.layout_features = ["kern", "liga", "calt", "lnum", "pnum", "tnum", "onum", "case", "ccmp", "mark", "mkmk"]
    options.name_IDs = ["*"]
    options.notdef_outline = True
    options.hinting = False
    options.desubroutinize = True
    unicodes = subset.parse_unicodes(UNICODE_RANGES)
    for source, target, axes in STYLES:
        font = TTFont(source_dir / source)
        static = instancer.instantiateVariableFont(font, axes, updateFontNames=False)
        subsetter = subset.Subsetter(options=options)
        subsetter.populate(unicodes=unicodes)
        subsetter.subset(static)
        out = output_dir / target
        static.save(out)
        print(f"{target}: {out.stat().st_size} bytes")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit("usage: prepare_fonts.py <source-dir> <output-dir>")
    build(Path(sys.argv[1]), Path(sys.argv[2]))
