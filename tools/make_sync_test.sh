#!/usr/bin/env bash
# Generates a lip-sync test film (no copyrighted content) with host ffmpeg: every 48 frames
# (2.002 s at 23.976 fps) the whole picture flashes white for one frame and a 20 ms 1 kHz beep
# plays at exactly that frame's time. A small square sweeps across the screen in between, so the
# flash can be anticipated. Audio track 1 is AAC stereo (PCM out), track 2 AC3 5.1 (IEC 61937),
# track 3 E-AC3 5.1, with the beep on every channel.
#
# Use: play it on the Player and watch the flash while listening for the beep. If the beep comes
# after the flash, lower the audio delay (Delay -10 ms); if before, raise it. A phone filming the
# screen at 240 fps, with sound, gives a measurement: count frames between flash and beep.
#
# Usage: tools/make_sync_test.sh <output-dir> [seconds (default 300)]
set -euo pipefail
OUT="${1:?output directory}"
DUR="${2:-300}"
mkdir -p "$OUT"
command -v ffmpeg >/dev/null || { echo "ffmpeg not found" >&2; exit 1; }

PERIOD="(48*1001/24000)"
ffmpeg -hide_banner -loglevel error \
  -f lavfi -i "color=black:s=1920x1080:r=24000/1001:d=$DUR" \
  -f lavfi -i "color=white:s=1920x1080:r=24000/1001:d=$DUR" \
  -f lavfi -i "color=white:s=60x60:r=24000/1001:d=$DUR" \
  -f lavfi -i "aevalsrc='if(lt(mod(t,$PERIOD),0.02),0.5*sin(2*PI*1000*t),0)':s=48000:d=$DUR" \
  -filter_complex "\
[0][1]overlay=enable='eq(mod(n,48),0)'[f];\
[f][2]overlay=x='mod(n,48)/48*(W-w)':y='(H-h)/2'[v];\
[3]asplit=3[a1][a2][a3];\
[a2]pan=5.1|FL=c0|FR=c0|FC=c0|LFE=c0|BL=c0|BR=c0[a51];\
[a3]pan=5.1|FL=c0|FR=c0|FC=c0|LFE=c0|BL=c0|BR=c0[e51];\
[a1]pan=stereo|FL=c0|FR=c0[st]" \
  -map "[v]" -map "[st]" -map "[a51]" -map "[e51]" \
  -c:v libx264 -preset veryfast -g 48 -pix_fmt yuv420p \
  -c:a:0 aac -b:a:0 192k -c:a:1 ac3 -b:a:1 448k -c:a:2 eac3 -b:a:2 640k \
  -metadata:s:a:0 title="AAC stereo" -metadata:s:a:1 title="AC3 5.1" -metadata:s:a:2 title="E-AC3 5.1" \
  -y "$OUT/sync-test.mkv"
echo "$OUT/sync-test.mkv"
