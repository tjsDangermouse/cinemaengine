# Third-party components

CinemaEngine itself is under the MIT licence (`LICENSE`). The parts below keep their own licences. The full texts are in this folder, and in the app under Settings > About > Licences.

## FFmpeg 7.1.6: LGPL v2.1 or later

This software uses code of [FFmpeg](https://ffmpeg.org) licensed under the LGPLv2.1. CinemaEngine doesn't own FFmpeg; it belongs to its authors, listed in the `CREDITS` file of its source.

- **Source:** attached to every CinemaEngine release as `CinemaEngine-ffmpeg-source.tar`, with the build script and the exact build settings. The same source is at https://ffmpeg.org/releases/ffmpeg-7.1.6.tar.xz
  (SHA-256 `d1406dea139dba8b99409d78222272fe25fe30cc5dad7e11c70874f45e4ed17f`, pinned in `native/ffmpeg/build_ffmpeg.sh`).
- **Libraries used:** libavformat, libavcodec, libavutil, libswresample.
- **No GPL or non-free parts:** built without `--enable-gpl` and `--enable-nonfree`. The build script stops if either is set. Settings > About in the app shows FFmpeg's own licence statement and build settings.
- **Replaceable:** FFmpeg is linked dynamically, as separate shared libraries (`libavcodec.so` and so on) in the APK. You can rebuild them with the script, changed or not, and repackage the app (see `docs/BUILDING.md`).
- **Not modified:** no FFmpeg source file is changed. The build script only removes local folder names from the generated `config.h`.
- **Licence text:** `LGPL-2.1.txt`.

## AndroidX (including Media3 ExoPlayer, Jetpack Compose and Compose for TV), Kotlin, Kotlin coroutines, Guava and Tink: Apache License 2.0

Fetched from Google Maven and Maven Central as declared in `gradle/libs.versions.toml`. Licence text: `Apache-2.0.txt`.

## Android NDK C++ runtime (`libc++_shared.so`): Apache License 2.0 with LLVM exceptions

Licence text: `Apache-2.0.txt` with `LLVM-exception.txt`.

## Poppins font: SIL Open Font License 1.1

In `app/src/main/res/font`. Licence text: `Poppins-OFL.txt`.

## Studied, not copied

Kodi (GPL-2.0-or-later) was consulted for behaviour and approach. No code from Kodi is included.

## Trademarks

FFmpeg is a trademark of Fabrice Bellard, originator of the FFmpeg project. Dolby, Dolby Atmos, Dolby Digital, Dolby Digital Plus, Dolby TrueHD and Dolby Vision are trademarks of Dolby Laboratories. DTS, DTS-HD Master Audio and DTS:X are trademarks of DTS, Inc. / Xperi.
