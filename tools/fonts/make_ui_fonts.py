"""Makes Klipp's two interface fonts from the upstream variable fonts (google/fonts):
   - Google Sans Flex: weight axis kept (400–700), width axis kept (86–100), optical size 18 (the font's own
     default), no slant, no roundness. The app sets a width per weight (Type.kt) so that its text is as wide as the
     same text was in the phone's own face – the layouts were made for those widths.
   - Roboto Flex: one static instance, weight 1000, optical size 32
   both subset to the same Latin set as the title fonts."""
import sys
from fontTools.ttLib import TTFont
from fontTools.varLib import instancer
from fontTools import subset

UNICODES = "U+0000-024F,U+0259,U+02BB-02BC,U+02C6,U+02DA,U+02DC,U+0300-036F,U+1E00-1EFF,U+2000-20CF,U+2100-214F,U+2190-22FF,U+25A0-26FF,U+FB00-FB06"

def make(src, dst, limits):
    f = TTFont(src)
    print(src, {a.axisTag: (a.minValue, a.defaultValue, a.maxValue) for a in f["fvar"].axes})
    opts = subset.Options()
    opts.layout_features = ["*"]; opts.name_IDs = ["*"]; opts.glyph_names = True; opts.notdef_outline = True
    sub = subset.Subsetter(opts)
    sub.populate(unicodes=subset.parse_unicodes(UNICODES))
    sub.subset(f)          # subset first, then fix the axes
    tmp = dst + ".tmp"
    f.save(tmp)
    f = instancer.instantiateVariableFont(TTFont(tmp), limits)
    f.save(dst)
    import os; os.remove(tmp)
    g = TTFont(dst)
    print("  ->", dst, "axes:", {a.axisTag: (a.minValue, a.defaultValue, a.maxValue) for a in g["fvar"].axes} if "fvar" in g else "static",
          "glyphs:", len(g.getGlyphOrder()))

make("dl/GoogleSansFlex.ttf", "google_sans_flex.ttf", {"wght": (400, 700), "opsz": 18, "wdth": (86, 100), "slnt": 0, "ROND": 0})
rf = TTFont("dl/RobotoFlex.ttf")
lim = {a.axisTag: a.defaultValue for a in rf["fvar"].axes}
lim.update({"wght": 1000, "opsz": 32})
make("dl/RobotoFlex.ttf", "roboto_flex_black.ttf", lim)
