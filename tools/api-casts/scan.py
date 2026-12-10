#!/usr/bin/env python3
"""
Type checks against Android classes newer than the app's minimum, in code the app's own functions run.

On Android 10 a `check-cast` or `instance-of` looks its class up before it looks at the value: a value of an Android 13
class held in a variable – null on Android 10 – is type-checked when it is read, and the app crashes with
NoClassDefFoundError (test 436: `RuntimeShader` in the layer player as soon as two video tracks overlapped; before that,
`LogSessionId` at start on Android 10 and 11). R8 moves such checks into small helper methods ("API outlines"); this
finds every method with a check against a class newer than --min, the methods that call it, and maps both back to
their sources with R8's mapping. Callers in Klipp's own code (se.gendut.klipp) are reported: each must sit behind a
version check, or the value must not be typed with the new class.

  tools/api-casts/scan.py <app.apk | app.aab | R8's dex folder> <mapping.txt> [--min 29]

The build runs it on every minified variant before packaging (app/build.gradle.kts, apiCastScan<Variant>), so a
finding stops the APK and the bundle alike.

The mapping must be the one R8 wrote with this dex: R8 stamps both with the same map id (the mapping's "# pg_map_id",
the classes' source file "r8-map-id-<id>"). A mapping from another build – the copy in build/outputs/ is made only after
packaging and was the previous build's – names other classes: the scan then reported callers that weren't (two false
findings on a test build, 2026-12-10) and could have missed real ones. Another build's mapping, or one whose id the dex
doesn't carry, stops the scan with exit status 2 instead.

A call right behind an SDK_INT comparison in the same method (within a few instructions) counts as guarded and is
listed as such. Other callers reviewed as guarded (a version check before the value is read, or a catch around it) are listed in
reviewed.txt next to this file: "<caller> <class>" per line. Exit status 1 when another caller in Klipp's code is found.
"""
import argparse, collections, fnmatch, os, re, subprocess, sys, tempfile, xml.etree.ElementTree as ET, zipfile

SDK = os.path.expanduser(os.environ.get("ANDROID_HOME", "~/Library/Android/sdk"))


def newest(path, pattern):
    c = [os.path.join(path, d) for d in os.listdir(path) if re.match(pattern, d)]
    return sorted(c, key=lambda p: [int(x) if x.isdigit() else x for x in re.split(r"[.-]", os.path.basename(p))])[-1]


def since_table():
    plat = newest(os.path.join(SDK, "platforms"), r"android-\d+$")
    out = {}
    for c in ET.parse(os.path.join(plat, "data", "api-versions.xml")).getroot().iter("class"):
        out[c.get("name")] = int(c.get("since", "1").split(".")[0])
    return out


PRIM = {"void": "V", "boolean": "Z", "byte": "B", "char": "C", "short": "S", "int": "I", "long": "J", "float": "F", "double": "D"}


def desc(t, cls):
    """A Java type from the mapping (original names) as an obfuscated dex descriptor."""
    dims = t.count("[]"); t = t.replace("[]", "")
    d = PRIM.get(t) or "L" + cls.get(t, t).replace(".", "/") + ";"
    return "[" * dims + d


def mapping(path):
    """(obf class, obf method, obf signature) → original 'Class.method' names (inlined frames included)."""
    cls, rows = {}, []
    cur = None
    for line in open(path, errors="replace"):
        if line.startswith("#"):
            continue
        if not line.startswith(" "):
            m = re.match(r"(\S+) -> (\S+):", line)
            if m:
                cur = (m.group(1), m.group(2)); cls[m.group(1)] = m.group(2)
            continue
        m = re.match(r"\s+((?:\d+:\d+:)?)(\S+) (\S+)\((.*?)\)(?::\d+(?::\d+)?)? -> (\S+)", line)
        if m and cur:
            rows.append((cur, m.group(1), m.group(2), m.group(3), m.group(4), m.group(5)))
    # an R8 line range lists its inlined frames first and the method the code lives in last: only that one names it
    outer = []
    for i, r in enumerate(rows):
        nxt = rows[i + 1] if i + 1 < len(rows) else None
        if not r[1] or not nxt or nxt[0] != r[0] or nxt[1] != r[1] or nxt[5] != r[5]:
            outer.append(r)
    meth = collections.defaultdict(set)
    for (orig_c, obf_c), _, ret, name, params, obf_m in outer:
        sig = "(" + "".join(desc(x.strip(), cls) for x in params.split(",") if x.strip()) + ")" + desc(ret, cls)
        meth[(obf_c, obf_m, sig)].add(name if "." in name else orig_c + "." + name)
    return {v: k for k, v in cls.items()}, meth


def map_id(path):
    """The mapping's own id (R8's "# pg_map_id" header line), or None."""
    for line in open(path, errors="replace"):
        if not line.startswith("#"):
            break
        m = re.match(r"#\s*pg_map_id:\s*([0-9a-f]+)", line)
        if m:
            return m.group(1)
    return None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("apk"); ap.add_argument("mapping"); ap.add_argument("--min", type=int, default=29)
    a = ap.parse_args()
    since = since_table()
    cls, meth = mapping(a.mapping)
    dexdump = os.path.join(newest(os.path.join(SDK, "build-tools"), r"\d"), "dexdump")
    with tempfile.TemporaryDirectory() as d:
        if os.path.isdir(a.apk):
            # R8's output folder (the build runs the scan before packaging: an APK and a bundle alike)
            dexes = [n for n in os.listdir(a.apk) if re.match(r"classes\d*\.dex$", n)]
            d = a.apk
        else:
            with zipfile.ZipFile(a.apk) as z:
                dexes = [n for n in z.namelist() if re.search(r"(^|/)classes\d*\.dex$", n)]
                for n in dexes: z.extract(n, d)
        if not dexes:
            print("no classes*.dex in " + a.apk); sys.exit(2)
        checks = collections.defaultdict(set)  # (class, method) → newer classes checked
        calls = collections.defaultdict(set)   # callee (class, method) → callers (unguarded calls only)
        guarded = collections.defaultdict(set) # the same, for calls right behind an SDK_INT check
        sizes = {}                              # instructions per method
        dex_ids = set()                         # the map ids R8 stamped on the classes (their source file)
        for n in dexes:
            p = subprocess.run([dexdump, "-d", os.path.join(d, n)], capture_output=True, text=True, errors="replace")
            cur = m_name = None
            recent = []  # the method's last instructions: a call right behind "SDK_INT … if-lt" is guarded
            for line in p.stdout.splitlines():
                if "|" in line and ": " in line.split("|", 1)[1][:8]:
                    recent = (recent + [line.split("|", 1)[1]])[-8:]
                    sizes[(cur, m_name)] = sizes.get((cur, m_name), 0) + 1
                if line.startswith("  Class descriptor"):
                    cur = line.split("'")[1][1:-1]
                m = re.search(r"source_file_idx\s*:\s*\d+ \(r8-map-id-([0-9a-f]+)", line)
                if m: dex_ids.add(m.group(1))
                m = re.match(r"\s+name\s+: '([^']+)'", line)
                if m: m_name = m.group(1)
                m = re.match(r"\s+type\s+: '(\([^']*)'", line)
                if m: m_name = (m_name if isinstance(m_name, str) else m_name[0], m.group(1))
                m = re.search(r"\|[0-9a-f]+: (?:check-cast|instance-of) [vp]\d+(?:, [vp]\d+)?, L([^;]+);", line)
                if m and m.group(1).startswith("android/") and since.get(m.group(1), 1) > a.min:
                    checks[(cur, m_name)].add(f"{m.group(1).replace('/', '.')} (API {since[m.group(1)]})")
                m = re.search(r"invoke-\w+(?:/range)? \{[^}]*\}, L([^;]+);\.([^:]+):(\S+)", line)
                if m:
                    back = recent[:-1]
                    sdk = any("Landroid/os/Build$VERSION;.SDK_INT" in x for x in back)
                    cmp = any(re.search(r": if-(lt|le|ge|gt)[z ]", x) for x in back)
                    (guarded if sdk and cmp else calls)[(m.group(1), (m.group(2), m.group(3)))].add((cur, m_name))
    want = map_id(a.mapping)
    if want is None or want not in dex_ids:
        found = ", ".join(sorted(dex_ids)[:3]) or "none"
        print(f"{a.mapping} is not the mapping R8 wrote with this dex (its pg_map_id {want or 'missing'}; the dex's "
              f"map ids: {found}) – scan the mapping from the same R8 run")
        sys.exit(2)
    reviewed = set()
    rv = os.path.join(os.path.dirname(os.path.abspath(__file__)), "reviewed.txt")
    if os.path.exists(rv):
        for line in open(rv):
            line = line.split("#", 1)[0].strip()
            if line: reviewed.add(tuple(line.split()[:2]))
    bad = 0
    byname = collections.defaultdict(set)
    for (oc, on, _), names in meth.items(): byname[(oc, on)] |= names
    def orig(c, mth):
        """The original methods behind [c].[mth]: by signature, else by name in that class. A method R8 lists no
        original for was made or moved by R8 (an API outline, merged library code): its origin is unknown ([]) – the
        class's own name says nothing about it once R8 has merged classes."""
        name, sig = mth if isinstance(mth, tuple) else (mth, "")
        k = c.replace("/", ".")
        return sorted(meth.get((k, name, sig), set())) or sorted(byname.get((k, name), set()))
    for (c, mth), what in sorted(checks.items()):
        where = orig(c, mth)
        # Klipp's own code, or R8's cast helpers (outlines) – whose callers decide whether the check runs; a library's
        # own methods guard themselves
        # (a method without an original that does little but the check: one of R8's cast helpers)
        # (any method that does little but the check is one of R8's cast helpers, whatever name its class carries:
        # R8 places its helpers in merged classes – its callers decide)
        if sizes.get((c, mth), 99) <= 4: where = ["<R8 cast helper>"]
        own = [w for w in where if w.startswith("se.gendut.klipp") or "$$ExternalSyntheticApiModelOutline" in w or w == "<R8 cast helper>"]
        callers = sorted({x for cc, mm in calls.get((c, mth), ()) for x in orig(cc, mm)})
        newer = {w.split(" (")[0] for w in what}
        def ok(x, k): return any(r[1] == k and (r[0] == "*" or fnmatch.fnmatchcase(x, r[0])) for r in reviewed)
        own_callers = [x for x in callers if x.startswith("se.gendut.klipp") and not all(ok(x, k) for k in newer)]
        behind = sorted({x for cc, mm in guarded.get((c, mth), ()) for x in orig(cc, mm) if x.startswith("se.gendut.klipp")})
        if own and behind and not own_callers:
            print(f"(guarded) {', '.join(sorted(what))} from {', '.join(behind[:3])}")
        if own and own_callers:
            bad += 1
            print(f"{c}.{mth[0] if isinstance(mth, tuple) else mth}: {', '.join(sorted(what))}")
            print(f"   is {', '.join(where[:3]) or 'not named by the mapping'}")
            for x in (own_callers or callers)[:6]: print(f"   called from {x}")
    print(f"{bad} type check(s) against classes newer than API {a.min} in or called from Klipp's code")
    sys.exit(1 if bad else 0)


main()
