#!/usr/bin/env bash
# Packs the FFmpeg source that belongs to the built app, for attaching to its release (LGPL):
# the unmodified source archive, the build script, the exact build settings and the licence.
#
#   tools/ffmpeg_source_bundle.sh <output.tar>
#
# Refuses if the libraries in native/ffmpeg/out weren't built from the version the script pins.
set -euo pipefail
cd "$(dirname "$0")/.."
out="${1:?output file}"
script=native/ffmpeg/build_ffmpeg.sh
info=native/ffmpeg/out/armeabi-v7a/BUILD_INFO.txt
version=$(sed -n 's/^FFMPEG_VERSION="\(.*\)"/\1/p' "$script")
sha=$(sed -n 's/^FFMPEG_SHA256="\(.*\)"/\1/p' "$script")
source="native/ffmpeg/work/ffmpeg-$version.tar.xz"

grep -qx "version=$version" "$info" && grep -qx "sha256=$sha" "$info" \
  || { echo "The built FFmpeg isn't $version: run $script first."; exit 1; }
[[ "$(shasum -a 256 "$source" | awk '{print $1}')" == "$sha" ]] || { echo "$source: wrong checksum"; exit 1; }

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
dir="$tmp/CinemaEngine-ffmpeg-source"
mkdir "$dir"
cp "$source" "$script" "$info" LICENSES/LGPL-2.1.txt "$dir/"
cat > "$dir/README.txt" <<EOF
FFmpeg $version, as used in CinemaEngine
https://github.com/tjsDangermouse/cinemaengine

ffmpeg-$version.tar.xz  the complete source from ffmpeg.org, not modified
build_ffmpeg.sh       the script that builds it for the app
BUILD_INFO.txt        the exact version and configure settings of the libraries in the app
LGPL-2.1.txt          FFmpeg's licence

FFmpeg is licensed under the LGPL v2.1 or later. To use your own build, run the script in a
CinemaEngine checkout and build the app (docs/BUILDING.md there).
EOF
# No local user name or macOS extras in a public archive.
COPYFILE_DISABLE=1 tar --uid 0 --gid 0 --uname root --gname root -cf "$out" -C "$tmp" CinemaEngine-ffmpeg-source
echo "Packed FFmpeg $version source: $out"
