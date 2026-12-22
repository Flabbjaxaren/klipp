#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
mkdir -p third_party
cd third_party
archive=lame-3.100.tar.gz
sha=ddfe36cab873794038ae2c1210557ad34857a4b6bdc515785d1da9e175b1da1e
if [ ! -f "$archive" ]; then
    curl -fLsS "https://downloads.sourceforge.net/project/lame/lame/3.100/$archive" -o "$archive.part" ||
        curl -fLsS "https://distfiles.macports.org/lame/$archive" -o "$archive.part"
    echo "$sha  $archive.part" | shasum -a 256 -c -
    mv "$archive.part" "$archive"
fi
echo "$sha  $archive" | shasum -a 256 -c -
if [ ! -d lame-3.100 ]; then tar xzf "$archive"; fi
# Use the release's exact copy of the GNU Library GPL v2 for the in-app notice.
tar xOf "$archive" lame-3.100/COPYING > ../LICENSES/third-party/lame/COPYING
