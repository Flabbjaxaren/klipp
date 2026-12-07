# Lossless JPEG (LJ92) decoder

`tiny_dng_ljpeg92_v2.c/.h` from TinyDNG (https://github.com/syoyo/tinydng, © 2016-present Syoyo Fujita and many
contributors, MIT – see `LICENSE`), as the Rawr 17U fork carries it (utalpt/rawr, commit b00fa2b), whose RAW video
(.rraw) stores each frame as LJ92 tiles. Unchanged.

Klipp builds it into `libklipp_raw.so` (`app/src/main/cpp/CMakeLists.txt`) and uses the decoder only
(`tdng_lj92_open` / `tdng_lj92_decode` / `tdng_lj92_close`): the tiles of a .rraw frame (`app/src/main/cpp/rraw_jni.cpp`)
and of a lossless-JPEG-compressed DNG (`app/src/main/cpp/dng_jni.cpp`).
