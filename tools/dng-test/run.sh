#!/bin/sh
# Builds and runs the DNG reader's host test (dng_test.cpp) with this computer's compiler and a JDK's jni.h.
# JAVA_HOME may point at any JDK; otherwise the one java_home or Homebrew knows is used. Not part of the app's build.
set -e
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
jdk=${JAVA_HOME:-$(/usr/libexec/java_home 2>/dev/null || true)}
if [ ! -f "$jdk/include/jni.h" ]; then jdk=$(ls -d /opt/homebrew/opt/openjdk*/libexec/openjdk.jdk/Contents/Home 2>/dev/null | head -n 1); fi
[ -f "$jdk/include/jni.h" ] || { echo "no JDK with include/jni.h found: set JAVA_HOME" >&2; exit 2; }
# jni_md.h: in include/<platform>/ (or beside jni.h)
md=$(dirname "$(ls "$jdk"/include/jni_md.h "$jdk"/include/*/jni_md.h 2>/dev/null | head -n 1)")
out=${TMPDIR:-/tmp}/klipp-dng-test
cc -O1 -g -w -c "$root/third_party/lj92/tiny_dng_ljpeg92_v2.c" -o "$out-lj92.o"
c++ -std=c++17 -O1 -g -w -I"$jdk/include" -I"$md" -I"$root/third_party/lj92" "$here/dng_test.cpp" "$out-lj92.o" -o "$out"
"$out"
