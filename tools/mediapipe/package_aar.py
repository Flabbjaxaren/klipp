#!/usr/bin/env python3
"""Packages Klipp's MediaPipe build as one AAR: classes.jar (MediaPipe's own class jars, compiled from the tag's source,
without Android resource R classes – the app's build makes those), jni/arm64-v8a/libmediapipe_tasks_jni.so (Klipp's JNI
library), an AndroidManifest.xml like the tag's tasks core one, an empty R.txt and the tag's LICENSE. Deterministic:
sorted entries, fixed times, so the same inputs give the same bytes.

  package_aar.py <tag source dir> <jar list (paths relative to it)> <jni .so> <out .aar>
"""
import io, os, sys, zipfile

src, jar_list, so, out = sys.argv[1:5]
FIXED = (2010, 1, 1, 0, 0, 0)

def add(z, name, data):
    i = zipfile.ZipInfo(name, FIXED)
    i.compress_type = zipfile.ZIP_DEFLATED
    i.external_attr = 0o644 << 16
    z.writestr(i, data)

classes = {}
for rel in sorted(l.strip() for l in open(jar_list) if l.strip()):
    if rel.endswith("_resources.jar"):
        continue  # R classes only
    with zipfile.ZipFile(os.path.join(src, rel)) as j:
        for n in j.namelist():
            if not n.endswith(".class"):
                continue
            data = j.read(n)
            if n in classes and classes[n] != data:
                sys.exit(f"{n}: two different copies")
            if not n.startswith("com/google/mediapipe/"):
                sys.exit(f"{n}: outside com/google/mediapipe")
            classes[n] = data
cj = io.BytesIO()
with zipfile.ZipFile(cj, "w") as z:
    for n in sorted(classes):
        add(z, n, classes[n])
manifest = b'''<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="com.google.mediapipe.tasks.core">
    <uses-sdk android:minSdkVersion="24" android:targetSdkVersion="34" />
</manifest>
'''
with zipfile.ZipFile(out, "w") as z:
    add(z, "AndroidManifest.xml", manifest)
    add(z, "R.txt", b"")
    add(z, "META-INF/LICENSE", open(os.path.join(src, "LICENSE"), "rb").read())
    add(z, "classes.jar", cj.getvalue())
    add(z, "jni/arm64-v8a/libmediapipe_tasks_jni.so", open(so, "rb").read())
print(f"{out}: {len(classes)} classes")
