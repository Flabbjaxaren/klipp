#!/bin/bash
# From the unmodified LAME 3.100 release. To relink, replace third_party/lame-3.100 and rerun.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
ndk=${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Library/Android/sdk}/ndk/29.0.14206865}
bin=$(echo "$ndk"/toolchains/llvm/prebuilt/*/bin)
export CC="$bin/aarch64-linux-android29-clang" AR="$bin/llvm-ar" RANLIB="$bin/llvm-ranlib" NM="$bin/llvm-nm" STRIP="$bin/llvm-strip"
src="$root/third_party/lame-3.100"
out="$root/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$out" "$root/tools/lame/build"
cd "$root/tools/lame/build"
build=$(uname -m | sed 's/^arm64$/aarch64/')-unknown-$(uname -s | tr '[:upper:]' '[:lower:]')
# (LAME's assertions name their source files: the names without this machine's folders)
map="-ffile-prefix-map=$root/="
CFLAGS="-O3 -fPIC $map" "$src/configure" --build="$build" --host=aarch64-linux-android --disable-shared --enable-static \
    --disable-frontend --disable-decoder --disable-gtktest --disable-nasm
make -j4 -C libmp3lame
"$CC" -O2 -shared -fPIC "$map" -I"$src/include" "$root/tools/lame/bridge.c" libmp3lame/.libs/libmp3lame.a \
    -lm -Wl,--exclude-libs,ALL,-z,defs,-z,max-page-size=16384,-soname,libklipp_lame.so -o libklipp_lame.so
"$STRIP" --strip-unneeded libklipp_lame.so
cp libklipp_lame.so "$out/"
