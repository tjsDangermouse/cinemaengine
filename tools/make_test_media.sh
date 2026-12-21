#!/usr/bin/env bash
# Generates short synthetic MKV test files (no copyrighted content) with host ffmpeg:
# a small H.264 video track, a PNG cover attachment, and one multichannel audio track.
# Each channel carries its own tone: FL 220 Hz, FR 330, FC 440, LFE 60, then 550/660/770/880 Hz.
#
# Usage: tools/make_test_media.sh <output-dir>
# Note: FFmpeg's E-AC3 and TrueHD encoders are limited to 5.1. No open encoder produces
# E-AC3 JOC, TrueHD Atmos, DTS-HD MA or DTS:X; use your own files for those.
set -euo pipefail
OUT="${1:?output directory}"
mkdir -p "$OUT"
cd "$OUT"
command -v ffmpeg >/dev/null || { echo "ffmpeg not found" >&2; exit 1; }

freqs=(220 330 440 60 550 660 770 880)
filter() {
  local n=$1 layout=$2 f="" ins=""
  for ((i = 0; i < n; i++)); do f+="sine=f=${freqs[$i]}:d=20:r=48000[c$i];"; ins+="[c$i]"; done
  echo "${f}${ins}join=inputs=$n:channel_layout=$layout[a]"
}

ffmpeg -hide_banner -loglevel error -f lavfi -i "testsrc2=s=640x360:r=24:d=1" -frames:v 1 -update 1 -y cover.png

make() {
  local out=$1 ch=$2 layout=$3
  shift 3
  ffmpeg -hide_banner -loglevel error -f lavfi -i "testsrc2=s=640x360:r=24000/1001:d=20" \
    -filter_complex "$(filter "$ch" "$layout")" -map 0:v -map "[a]" \
    -c:v libx264 -preset ultrafast -pix_fmt yuv420p "$@" \
    -attach cover.png -metadata:s:t:0 mimetype=image/png -metadata:s:a:0 language=eng -y "$out"
  echo "created $out"
}

make ac3_5.1.mkv 6 5.1 -c:a ac3 -b:a 640k
make eac3_5.1.mkv 6 5.1 -c:a eac3 -b:a 1024k
make truehd_5.1.mkv 6 5.1 -c:a truehd -strict -2
make dts_5.1.mkv 6 5.1 -c:a dca -strict -2 -b:a 1509k
make aac_5.1.mkv 6 5.1 -c:a aac -b:a 384k
make lpcm_5.1.mkv 6 5.1 -c:a pcm_s24le
