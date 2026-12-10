#!/usr/bin/env python3
"""
Self-test of scan.py with real R8 output (the R8 of the Android SDK's newest build-tools, lib/d8.jar), small programs:

1. The crash of test 436: a value of an Android 13 class (RuntimeShader) read in Klipp's code without a version check.
   At min API 29 R8 moves the type check into one of its helpers – the scan must report the caller (exit 1).
2. The same read behind `SDK_INT >= 33`: no finding (exit 0).
3. The scan given another R8 run's mapping (a different map id): it must refuse (exit 2) instead of naming callers
   by the wrong mapping – the cause of two false findings on a test build (2026-12-10).

  tools/api-casts/selftest.py        (needs a JDK – JAVA_HOME or java/javac on PATH – and the Android SDK)
"""
import glob, os, re, subprocess, sys, tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
SDK = os.path.expanduser(os.environ.get("ANDROID_HOME", "~/Library/Android/sdk"))


def newest(pattern):
    c = glob.glob(os.path.join(SDK, pattern))
    if not c:
        sys.exit(f"selftest: nothing at {pattern} in {SDK}")
    return sorted(c, key=lambda p: [(0, int(x), "") if x.isdigit() else (1, 0, x) for x in re.split(r"[./-]", p)])[-1]


def tool(name):
    home = os.environ.get("JAVA_HOME")
    return os.path.join(home, "bin", name) if home else name


PROBE = """
package se.gendut.klipp;
import android.graphics.RuntimeShader;
import android.os.Build;
public class Probe {
    /** test 436: a value (null on old phones) typed with the newer class, read with no version check */
    public static int unguarded(Object value) { RuntimeShader s = (RuntimeShader) value; return s == null ? 0 : s.hashCode(); }
    /** the fix's shape: read only on Android 13 and later */
    public static int guarded(Object value) {
        if (Build.VERSION.SDK_INT >= 33) { RuntimeShader s = (RuntimeShader) value; return s == null ? 0 : s.hashCode(); }
        return 0;
    }
}
"""


def r8(work, java, keep, tag):
    """[java] compiled and shrunk by R8 at min API 29, keeping [keep]: (dex folder, mapping)."""
    src = os.path.join(work, tag, "src", "se", "gendut", "klipp")
    os.makedirs(src)
    open(os.path.join(src, "Probe.java"), "w").write(java)
    android = newest("platforms/android-*/android.jar")
    cls = os.path.join(work, tag, "classes")
    subprocess.run([tool("javac"), "-nowarn", "-source", "11", "-target", "11", "-cp", android, "-d", cls,
                    os.path.join(src, "Probe.java")], check=True, capture_output=True)
    rules = os.path.join(work, tag, "rules.pro")
    open(rules, "w").write("".join(f"-keep class se.gendut.klipp.Probe {{ public static int {m}(java.lang.Object); }}\n" for m in keep))
    out = os.path.join(work, tag, "dex"); os.makedirs(out)
    mapping = os.path.join(work, tag, "mapping.txt")
    jar = os.path.join(work, tag, "classes.jar")
    subprocess.run([tool("jar"), "cf", jar, "-C", cls, "."], check=True)
    # as the Android Gradle plugin runs it: the map id in the mapping and in every class's source file
    subprocess.run([tool("java"), "-cp", newest("build-tools/*/lib/d8.jar"), "com.android.tools.r8.R8", "--release",
                    "--min-api", "29", "--lib", android, "--pg-conf", rules, "--pg-map-output", mapping,
                    "--source-file-template", "r8-map-id-%MAP_ID", "--output", out, jar], check=True, capture_output=True)
    return out, mapping


def scan(dex, mapping):
    p = subprocess.run([sys.executable, os.path.join(HERE, "scan.py"), dex, mapping, "--min", "29"], capture_output=True, text=True)
    return p.returncode, p.stdout


def main():
    fails = []
    with tempfile.TemporaryDirectory() as work:
        bad_dex, bad_map = r8(work, PROBE, ["unguarded"], "unguarded")
        ok_dex, ok_map = r8(work, PROBE, ["guarded"], "guarded")
        code, out = scan(bad_dex, bad_map)
        if code != 1 or "se.gendut.klipp.Probe.unguarded" not in out or "RuntimeShader" not in out:
            fails.append(f"1. the unguarded read must be reported (exit 1), got {code}:\n{out}")
        code, out = scan(ok_dex, ok_map)
        if code != 0:
            fails.append(f"2. the guarded read must pass (exit 0), got {code}:\n{out}")
        code, out = scan(bad_dex, ok_map)
        if code != 2 or "not the mapping R8 wrote" not in out:
            fails.append(f"3. another run's mapping must be refused (exit 2), got {code}:\n{out}")
    for f in fails:
        print("FAIL " + f)
    print(f"api-casts selftest: {3 - len(fails)} of 3 passed")
    sys.exit(1 if fails else 0)


main()
