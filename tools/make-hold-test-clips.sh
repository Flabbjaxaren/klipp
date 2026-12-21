#!/bin/sh
# Run from the repository root with FFmpeg + libx265. Synthetic code values for routing tests.
set -eu
out=app/src/androidTest/assets/holds
mkdir -p "$out"
clip() {
  ffmpeg -loglevel error -y -f lavfi -i "smptebars=size=${SIZE:-320x192}:rate=30:duration=1" \
    -pix_fmt yuv420p10le -c:v libx265 -x265-params "log-level=error:bframes=0:pools=2:colorprim=$2:transfer=$4:colormatrix=$3" \
    -tag:v hvc1 -color_primaries "$2" -colorspace "$3" -color_trc "$4" "$out/$1.mp4"
}
clip hlg bt2020 bt2020nc arib-std-b67
clip pq bt2020 bt2020nc smpte2084
clip sdr bt709 bt709 bt709
