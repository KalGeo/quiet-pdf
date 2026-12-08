#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""
Builds the fonts Quiet PDF puts into PDFs that ask for a font they do not contain (see
FontFix.kt), and the glyph-name lists it uses to tell when that is needed.

The fonts are subsets of the Liberation fonts (SIL Open Font License 1.1): Latin with its
extensions, Greek (also polytonic) and Cyrillic, in Liberation Sans (same widths as Arial and
Helvetica) and Liberation Serif (same widths as Times New Roman), regular and bold. A subset
is a modified version under the OFL, so it may not carry the Reserved Font Names (Liberation,
Arimo, Tinos, Cousine): the subsets are named "Quiet Sans" and "Quiet Serif".

Needs fontTools and the Liberation fonts 2.x (Debian/Ubuntu: fonts-liberation, python3-fonttools):
    python3 tools/make_fonts.py
"""
import os
import sys

from fontTools import agl, subset
from fontTools.encodings.StandardEncoding import StandardEncoding
from fontTools.ttLib import TTFont

SRC = "/usr/share/fonts/truetype/liberation"
OUT = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "assets", "fonts")

FONTS = {
    # file written: (Liberation file, family, style)
    "sans.ttf": ("LiberationSans-Regular.ttf", "Quiet Sans", "Regular"),
    "sans-bold.ttf": ("LiberationSans-Bold.ttf", "Quiet Sans", "Bold"),
    "serif.ttf": ("LiberationSerif-Regular.ttf", "Quiet Serif", "Regular"),
    "serif-bold.ttf": ("LiberationSerif-Bold.ttf", "Quiet Serif", "Bold"),
}

UNICODES = [
    *range(0x0020, 0x007F),  # ASCII
    *range(0x00A0, 0x0250),  # Latin-1, Latin Extended-A and -B (Polish, Czech, Turkish, Romanian...)
    *range(0x02B0, 0x0300),  # spacing modifiers (caron, breve, ogonek...)
    *range(0x0370, 0x0400),  # Greek
    *range(0x0400, 0x0530),  # Cyrillic
    *range(0x1F00, 0x2000),  # polytonic Greek
    *range(0x2000, 0x2070),  # punctuation
    0x20AC, 0x20BD, 0x20B4, 0x2116, 0x2122, 0x2190, 0x2191, 0x2192, 0x2193,
    0x2202, 0x2206, 0x220F, 0x2211, 0x2212, 0x2215, 0x2219, 0x221A, 0x221E, 0x222B,
    0x2248, 0x2260, 0x2264, 0x2265, 0x25CA, 0xFB01, 0xFB02,
]


def basic_latin_names():
    """Glyph names the built-in fonts of Android's PDF renderer have: nothing to add for these."""
    names = {n for n in StandardEncoding if n != ".notdef"}
    for code in range(0x20, 0x100):
        try:
            u = bytes([code]).decode("cp1252")
        except UnicodeDecodeError:
            continue
        if ord(u) in agl.UV2AGL:
            names.add(agl.UV2AGL[ord(u)])
    names |= {"space", "nbspace", "hyphen", "sfthyphen", "middot", "periodcentered", "minus",
              "fraction", "Euro", "dotlessi", "Lslash", "lslash", "Scaron", "scaron", "Zcaron",
              "zcaron", "fi", "fl"}
    return names


def main():
    os.makedirs(OUT, exist_ok=True)
    covered = None
    for out, (src, family, style) in FONTS.items():
        font = TTFont(os.path.join(SRC, src))
        options = subset.Options()
        options.glyph_names = True  # PDFs name their glyphs (/alpha, /afii10017...)
        options.name_IDs = [0, 1, 2, 3, 4, 5, 6, 13, 14]
        options.drop_tables += ["FFTM", "DSIG"]
        subsetter = subset.Subsetter(options)
        subsetter.populate(unicodes=UNICODES)
        subsetter.subset(font)
        full = f"{family} {style}" if style != "Regular" else family
        ps = full.replace(" ", "") if style == "Regular" else f"{family.replace(' ', '')}-{style}"
        name = font["name"]
        for record in list(name.names):
            if record.nameID in (1, 16):
                record.string = family
            elif record.nameID == 3:
                record.string = f"{ps};subset of {src} for Quiet PDF"
            elif record.nameID == 4:
                record.string = full
            elif record.nameID == 6:
                record.string = ps
        name.names = [r for r in name.names if r.nameID not in (16, 17, 18)]
        font.save(os.path.join(OUT, out))
        cmap = set(font.getBestCmap())
        covered = cmap if covered is None else covered & cmap
        print(f"{out}: {len(font.getGlyphOrder())} glyphs, {os.path.getsize(os.path.join(OUT, out))} bytes")

    basic = basic_latin_names()
    named = {n: us[0] for n, us in agl.LEGACY_AGL2UV.items() if len(us) == 1} | dict(agl.AGL2UV)
    extra = sorted(n for n, u in named.items() if u in covered and n not in basic)
    with open(os.path.join(OUT, "names-basic.txt"), "w") as f:
        f.write("\n".join(sorted(basic)) + "\n")
    with open(os.path.join(OUT, "names-extra.txt"), "w") as f:
        f.write("\n".join(extra) + "\n")
    # The code points the fonts cover, as ranges, for names like uni03B1 and u1F00.
    ranges, start, prev = [], None, None
    for u in sorted(covered):
        if start is None:
            start = prev = u
        elif u == prev + 1:
            prev = u
        else:
            ranges.append((start, prev))
            start = prev = u
    ranges.append((start, prev))
    with open(os.path.join(OUT, "covered.txt"), "w") as f:
        f.write("\n".join(f"{a:04X}-{b:04X}" for a, b in ranges) + "\n")
    print(f"{len(basic)} basic names, {len(extra)} extra names, {len(ranges)} ranges")



if __name__ == "__main__":
    sys.exit(main())
