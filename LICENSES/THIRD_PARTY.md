# Third-party components

## FFmpeg 7.1.1: LGPL v2.1 or later

- Source: https://ffmpeg.org/releases/ffmpeg-7.1.1.tar.xz
  (SHA-256 `733984395e0dbbe5c046abda2dc49a5544e7e0e1e2366bba849222ae9e3a03b1`, pinned in `native/ffmpeg/build_ffmpeg.sh`)
- Libraries used: libavformat, libavcodec, libavutil, libswresample.
- Built **without** `--enable-gpl` and `--enable-nonfree`. The build script refuses to finish if `CONFIG_GPL` or `CONFIG_NONFREE` is set. The app shows `avcodec_license()` and the full configure line on the Home screen and in exports.
- FFmpeg is **dynamically linked** as separate shared libraries (`libavcodec.so` etc. in the APK). You can replace them with a modified build of the same version, as the LGPL requires, by rebuilding with the script and repackaging.
- No FFmpeg source files are modified. The exact configuration is recorded in `native/ffmpeg/out/<abi>/BUILD_INFO.txt`.
- The LGPL v2.1 text is at https://www.gnu.org/licenses/old-licenses/lgpl-2.1.html and in the FFmpeg source tarball (`COPYING.LGPLv2.1`).

## AndroidX (including Media3 ExoPlayer), Jetpack Compose, Compose for TV, Kotlin coroutines: Apache License 2.0

Fetched from Google Maven and Maven Central as declared in `gradle/libs.versions.toml`.

## Poppins font: SIL Open Font License 1.1

In `app/src/main/res/font`; licence text in `docs/licenses/Poppins-OFL.txt`.

## Android NDK C++ runtime (`libc++_shared.so`): Apache License 2.0 with LLVM exceptions

## Studied, not copied

Kodi (GPL-2.0-or-later) was consulted for behaviour and approach (see `docs/dev-notes/AUDIO_PASSTHROUGH_RESEARCH.md`). No code from Kodi is included. Copying Kodi code would make the app GPL.

## Codec trademarks

Dolby, Dolby Atmos, Dolby Digital, Dolby Digital Plus and Dolby TrueHD are trademarks of Dolby Laboratories. DTS, DTS-HD Master Audio and DTS:X are trademarks of DTS, Inc. / Xperi. This personal-use app passes these bitstreams through unmodified. Decoding them in Mode C uses FFmpeg's decoders and is for diagnostics only.
