#!/usr/bin/env bash
# Builds the FFmpeg shared libraries CinemaEngine needs, for armeabi-v7a, with the Android NDK.
#
# - Source: official FFmpeg release tarball, pinned version, SHA-256 verified.
# - Licence: LGPL v2.1+ only. --enable-gpl and --enable-nonfree are never passed.
# - Output: native/ffmpeg/out/armeabi-v7a/{include,lib,jniLibs/armeabi-v7a}
#
# Usage:
#   ANDROID_NDK_HOME=/path/to/ndk ./native/ffmpeg/build_ffmpeg.sh [abi]
# abi defaults to armeabi-v7a (the Fire TV target). arm64-v8a is supported only for
# smoke-testing on 64-bit-only emulators; it is not a shipping target.
# If ANDROID_NDK_HOME is unset, the script looks for ndk/$NDK_VERSION under ANDROID_HOME / ANDROID_SDK_ROOT.
set -euo pipefail

FFMPEG_VERSION="7.1.6"
FFMPEG_SHA256="d1406dea139dba8b99409d78222272fe25fe30cc5dad7e11c70874f45e4ed17f"
FFMPEG_URL="https://ffmpeg.org/releases/ffmpeg-${FFMPEG_VERSION}.tar.xz"
NDK_VERSION="27.2.12479018"
API_LEVEL=30
ABI="${1:-armeabi-v7a}"
case "$ABI" in
  armeabi-v7a) ARCH=arm; CPU=armv7-a; TRIPLE=armv7a-linux-androideabi; EXTRA_CFLAGS="-mfpu=neon -mfloat-abi=softfp" ;;
  arm64-v8a)   ARCH=aarch64; CPU=armv8-a; TRIPLE=aarch64-linux-android; EXTRA_CFLAGS="" ;;
  *) echo "Unsupported ABI $ABI" >&2; exit 1 ;;
esac

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
WORK="${HERE}/work"
OUT="${HERE}/out/${ABI}"

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
  SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  if [[ -n "$SDK" && -d "$SDK/ndk/$NDK_VERSION" ]]; then
    ANDROID_NDK_HOME="$SDK/ndk/$NDK_VERSION"
  else
    echo "Set ANDROID_NDK_HOME (NDK $NDK_VERSION) or ANDROID_HOME." >&2
    exit 1
  fi
fi

case "$(uname -s)" in
  Darwin) HOST_TAG="darwin-x86_64" ;;   # the NDK ships universal binaries under this name
  Linux)  HOST_TAG="linux-x86_64" ;;
  *) echo "Unsupported host OS" >&2; exit 1 ;;
esac
TC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG"
[[ -x "$TC/bin/clang" ]] || { echo "NDK toolchain not found at $TC" >&2; exit 1; }

mkdir -p "$WORK"
TARBALL="$WORK/ffmpeg-${FFMPEG_VERSION}.tar.xz"
if [[ ! -f "$TARBALL" ]]; then
  echo "Downloading $FFMPEG_URL"
  curl -fL --retry 3 -o "$TARBALL.part" "$FFMPEG_URL"
  mv "$TARBALL.part" "$TARBALL"
fi

echo "Verifying SHA-256"
ACTUAL="$(shasum -a 256 "$TARBALL" | awk '{print $1}')"
if [[ "$ACTUAL" != "$FFMPEG_SHA256" ]]; then
  echo "Checksum mismatch for $TARBALL" >&2
  echo "  expected $FFMPEG_SHA256" >&2
  echo "  actual   $ACTUAL" >&2
  exit 1
fi

SRC="$WORK/ffmpeg-${FFMPEG_VERSION}-${ABI}"
rm -rf "$SRC" "$WORK/ffmpeg-${FFMPEG_VERSION}"
tar -xJf "$TARBALL" -C "$WORK"
mv "$WORK/ffmpeg-${FFMPEG_VERSION}" "$SRC"

CC="$TC/bin/${TRIPLE}${API_LEVEL}-clang"
CXX="$TC/bin/${TRIPLE}${API_LEVEL}-clang++"

# Audio demux/decoders/parsers needed for Phase 1, plus video parsers so stream info
# for H.264/HEVC files is reported correctly. Video decoding uses MediaCodec, never FFmpeg.
DEMUXERS="matroska,mov,mpegts,mpegps,avi,ac3,eac3,truehd,mlp,dts,dtshd,aac,wav,w64,flac,mp3,ogg"
DECODERS="aac,aac_latm,ac3,eac3,truehd,mlp,dca,flac,mp3,opus,vorbis,pcm_s16le,pcm_s16be,pcm_s24le,pcm_s24be,pcm_s32le,pcm_f32le,pcm_bluray,pcm_dvd"
# Subtitles, drawn by the app: text (SRT, ASS/SSA, MP4 timed text, WebVTT) and Blu-ray/DVD/DVB
# pictures. All LGPL (the ass decoder only parses; it doesn't need libass).
DECODERS="$DECODERS,subrip,srt,ass,ssa,movtext,webvtt,text,pgssub,dvdsub,dvbsub"
PARSERS="aac,aac_latm,ac3,dca,mlp,flac,mpegaudio,opus,vorbis,h264,hevc,av1,vp9,mpeg4video,dvdsub,dvbsub"
BSFS="dca_core,truehd_core,h264_mp4toannexb,hevc_mp4toannexb"

cd "$SRC"
./configure \
  --prefix="$OUT" \
  --target-os=android \
  --arch="$ARCH" \
  --cpu="$CPU" \
  --enable-cross-compile \
  --cc="$CC" \
  --cxx="$CXX" \
  --nm="$TC/bin/llvm-nm" \
  --ar="$TC/bin/llvm-ar" \
  --ranlib="$TC/bin/llvm-ranlib" \
  --strip="$TC/bin/llvm-strip" \
  --sysroot="$TC/sysroot" \
  --extra-cflags="-O2 -fPIC $EXTRA_CFLAGS" \
  --enable-neon \
  --enable-pic \
  --enable-shared \
  --disable-static \
  --disable-programs \
  --disable-doc \
  --disable-debug \
  --disable-network \
  --disable-autodetect \
  --enable-zlib \
  --disable-everything \
  --disable-avdevice \
  --disable-avfilter \
  --disable-swscale \
  --enable-avformat \
  --enable-avcodec \
  --enable-swresample \
  --enable-demuxer="$DEMUXERS" \
  --enable-decoder="$DECODERS" \
  --enable-parser="$PARSERS" \
  --enable-bsf="$BSFS" \
  --enable-muxer=spdif \
  --enable-protocol=file

if grep -q "CONFIG_GPL 1" config.h || grep -q "CONFIG_NONFREE 1" config.h; then
  echo "Refusing to continue: build is not LGPL-only" >&2
  exit 1
fi

# avcodec_configuration() embeds the configure line; strip local absolute paths
# (toolchain, output prefix) so the app never displays or exports a local username.
sed -i.orig -e "s#${TC}#<ndk-toolchain>#g" -e "s#${OUT}#<out>#g" config.h

make -j"$(getconf _NPROCESSORS_ONLN)"
rm -rf "$OUT"
make install

mkdir -p "$OUT/jniLibs/$ABI"
for lib in avutil swresample avcodec avformat; do
  cp "$OUT/lib/lib${lib}.so" "$OUT/jniLibs/$ABI/"
done
"$TC/bin/llvm-strip" --strip-unneeded "$OUT/jniLibs/$ABI/"*.so

# Record exactly what was built, for the in-app About/diagnostics screen and licence compliance.
{
  echo "version=$FFMPEG_VERSION"
  echo "sha256=$FFMPEG_SHA256"
  echo "ndk=$NDK_VERSION api=$API_LEVEL abi=$ABI"
  echo "configure=$(grep '^#define FFMPEG_CONFIGURATION' config.h | sed 's/#define FFMPEG_CONFIGURATION //' \
    )"
} > "$OUT/BUILD_INFO.txt"

echo "FFmpeg $FFMPEG_VERSION built into $OUT"
