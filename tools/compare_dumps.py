#!/usr/bin/env python3
"""Compares CinemaEngine output dumps with host-ffmpeg reference output.

1. Generate media:   tools/make_test_media.sh /tmp/ce-media
2. Serve them (tools/mock_dlna_server.py /tmp/ce-media) and dump each mode, e.g. on an emulator:
     adb shell am start -W -n dev.cinemaengine.debug/dev.cinemaengine.MainActivity \
       --es url http://10.0.2.2:32469/media/ac3_5.1.mkv --es mode B --ez dump true
   Wait for the "[dump] ... ac3_5.1-s1-IEC61937.bin" log line before starting the next one.
3. adb pull /sdcard/Download/CinemaEngine/dumps /tmp/ce-dumps
4. python3 tools/compare_dumps.py /tmp/ce-media /tmp/ce-dumps

RAW and IEC61937 dumps must be byte-identical to `ffmpeg -c copy -f <codec|spdif>`.
PCM dumps (float32) must have the same length as `ffmpeg -c:a pcm_f32le`, with differences
at floating-point rounding level only.
"""
import array
import os
import subprocess
import sys
import tempfile

RAW_FORMAT = {"ac3": "ac3", "eac3": "eac3", "truehd": "truehd", "dts": "dts"}


def ffmpeg(args):
    subprocess.run(["ffmpeg", "-v", "fatal", *args], check=True)  # the CLI spdif path warns about MKV ms timestamps; harmless


def main(media_dir, dump_dir):
    failures = 0
    with tempfile.TemporaryDirectory() as tmp:
        for name in sorted(os.listdir(dump_dir)):
            if not name.endswith(".bin"):
                continue
            stem, _, mode = name[:-4].rpartition("-")
            source = stem.rsplit("-s", 1)[0]
            src = os.path.join(media_dir, source + ".mkv")
            ours = os.path.join(dump_dir, name)
            codec = source.split("_")[0]
            ref = os.path.join(tmp, name + ".ref")
            if mode == "IEC61937":
                ffmpeg(["-i", src, "-map", "0:a", "-c", "copy", "-f", "spdif", "-y", ref])
            elif mode == "RAW":
                ffmpeg(["-i", src, "-map", "0:a", "-c", "copy", "-f", RAW_FORMAT[codec], "-y", ref])
            elif mode == "PCM":
                ffmpeg(["-i", src, "-map", "0:a", "-c:a", "pcm_f32le", "-f", "f32le", "-y", ref])
            else:
                continue
            a = open(ours, "rb").read()
            b = open(ref, "rb").read()
            if mode == "PCM":
                fa, fb = array.array("f"), array.array("f")
                fa.frombytes(a)
                fb.frombytes(b)
                n = min(len(fa), len(fb))
                diff = max((abs(fa[i] - fb[i]) for i in range(n)), default=0.0)
                ok = len(fa) == len(fb) and diff < 1e-4
                print(f"{'OK  ' if ok else 'FAIL'} {name}: {len(fa)} vs {len(fb)} samples, max diff {diff:.2e}")
            else:
                ok = a == b
                print(f"{'OK  ' if ok else 'FAIL'} {name}: {len(a)} vs {len(b)} bytes{'' if ok else ' (differ)'}")
            failures += 0 if ok else 1
    return 1 if failures else 0


if __name__ == "__main__":
    if len(sys.argv) != 3:
        print(__doc__)
        sys.exit(2)
    sys.exit(main(sys.argv[1], sys.argv[2]))
