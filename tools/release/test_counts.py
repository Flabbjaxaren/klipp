#!/usr/bin/env python3
"""test_counts.py <JUnit XML folder>…: one line of counts for the JVM unit tests – total, passed, failed, errors,
skipped – and every skipped test with its reason. Exits 1 on a failure or error. Used by CI and tools/release/verify.sh,
so every report counts the same way."""
import glob, os, sys
import xml.etree.ElementTree as ET

total = failed = errors = skipped = 0
skips = []
for d in sys.argv[1:]:
    for p in sorted(glob.glob(os.path.join(d, "*.xml"))):
        r = ET.parse(p).getroot()
        for c in r.iter("testcase"):
            total += 1
            name = r.get("name").split(".")[-1] + "." + c.get("name")
            if c.find("failure") is not None:
                failed += 1
            elif c.find("error") is not None:
                errors += 1
            elif c.find("skipped") is not None:
                skipped += 1
                why = c.find("skipped").get("message") or ""
                skips.append(f"{name}: {why.splitlines()[0] if why else 'skipped'}")
passed = total - failed - errors - skipped
print(f"JVM unit tests: {total} in all, {passed} passed, {failed} failed, {errors} errors, {skipped} skipped")
for s in skips:
    print("  skipped", s)
sys.exit(1 if failed or errors or total == 0 else 0)
