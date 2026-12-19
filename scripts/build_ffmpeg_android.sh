#!/usr/bin/env bash
# Build FFmpeg (tĩnh) cho Android arm64-v8a, CHỈ gồm phần đọc/ghi container.
# Không có encoder/decoder nên app không thể vô tình mã hóa lại video.
#
# Cần: ANDROID_NDK_HOME (hoặc ANDROID_NDK_LATEST_HOME), git, make.
# Kết quả: ffmpeg-android/arm64-v8a/{include,lib}
set -euo pipefail

FFMPEG_TAG="${FFMPEG_TAG:-n7.1}"
API=24
ABI=arm64-v8a
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SRC="$ROOT/build/ffmpeg-src"
OUT="$ROOT/ffmpeg-android/$ABI"
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:-}}"
[ -n "$NDK" ] || { echo "Chưa đặt ANDROID_NDK_HOME"; exit 1; }

TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
[ -d "$TC" ] || TC="$NDK/toolchains/llvm/prebuilt/darwin-x86_64"

if [ ! -d "$SRC" ]; then
  git clone --depth 1 --branch "$FFMPEG_TAG" https://github.com/FFmpeg/FFmpeg.git "$SRC"
fi

cd "$SRC"
make distclean >/dev/null 2>&1 || true

./configure \
  --prefix="$OUT" \
  --target-os=android --arch=aarch64 --cpu=armv8-a --enable-cross-compile \
  --cc="$TC/bin/aarch64-linux-android$API-clang" \
  --cxx="$TC/bin/aarch64-linux-android$API-clang++" \
  --ar="$TC/bin/llvm-ar" --nm="$TC/bin/llvm-nm" \
  --ranlib="$TC/bin/llvm-ranlib" --strip="$TC/bin/llvm-strip" \
  --sysroot="$TC/sysroot" \
  --enable-pic --enable-static --disable-shared \
  --disable-asm --disable-autodetect --disable-debug \
  --disable-programs --disable-doc --disable-network \
  --disable-everything \
  --disable-avdevice --disable-swscale --disable-swresample --disable-avfilter \
  --enable-avformat --enable-avcodec --enable-avutil \
  --enable-protocol=file \
  --enable-demuxer=mov,matroska,mpegts,avi,flv,mpegps,asf,m4v,h264,hevc \
  --enable-muxer=mp4,mov,matroska,webm,mpegts,avi,flv \
  --enable-parser=h264,hevc,av1,vp8,vp9,mpeg4video,mpegvideo,aac,aac_latm,mpegaudio,ac3,opus,vorbis,flac,dca \
  --enable-bsf=h264_mp4toannexb,hevc_mp4toannexb,aac_adtstoasc,vp9_superframe,extract_extradata,av1_frame_merge \
  --extra-cflags="-O2 -fPIC"

make -j"$(nproc 2>/dev/null || sysctl -n hw.ncpu)"
make install
echo "FFmpeg đã build vào $OUT"
