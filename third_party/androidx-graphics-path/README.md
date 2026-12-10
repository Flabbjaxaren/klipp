# AndroidX graphics-path 1.0.1 – source of `libandroidx.graphics.path.so`

Not built by Klipp. The APK carries `lib/arm64-v8a/libandroidx.graphics.path.so` from the AndroidX artifact
`androidx.graphics:graphics-path:1.0.1` (a dependency of Jetpack Compose), built by the AndroidX project with the
public NDK r25c (clang 14.0.7, as the library's `.comment` says). Its Kotlin source is in the published source jar; its
C++ source is not, so it is kept here, exactly as in AndroidX's repository.

- Origin: `https://android.googlesource.com/platform/frameworks/support` (mirror `github.com/androidx/androidx`),
  directory `graphics/graphics-path/`, commit `794e3806700833665f48f56f7dd3581642a6057f` (2024-04-24, "Set
  cmake_minimum_required version to 3.22.1"); each file checked against the repository's git blob hash.
- Why this commit: graphics-path 1.0.1 was published on 2024-05-01 (Google Maven's date for the AAR); the C++ source
  (`src/main/cpp/`) last changed before that in this commit, and not again until 2026-08-10 – so the source of 1.0.1's
  native library is this tree. That the binary is byte-for-byte this source built with AndroidX's settings was not
  re-checked (AndroidX's build configuration and NDK r25c would be needed).
- License: Apache-2.0 (`LICENSE.txt`, the AndroidX repository's), © The Android Open Source Project.
- Unchanged by Klipp; not compiled by Klipp's build.
