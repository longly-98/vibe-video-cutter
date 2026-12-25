#!/usr/bin/env bash
# Test tự động lõi cắt/ghép trên Linux.
# Cần: gcc, ffmpeg (có libx264, libx265, libvpx, libopus), libavformat-dev.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
WORK="${WORK:-$ROOT/build/host-test}"
mkdir -p "$WORK"
cd "$WORK"

gcc -O2 -Wall -Wextra -o test_sync \
  "$ROOT/tests/host/test_sync.c" "$ROOT/app/src/main/cpp/cutter_core.c" \
  -I"$ROOT/app/src/main/cpp" $(pkg-config --cflags --libs libavformat libavcodec libavutil) -lm

gen() { [ -f "$1" ] || ffmpeg -hide_banner -loglevel error -y "${@:2}" "$1"; }
SRC_V="-f lavfi -i testsrc2=size=320x240:rate=30:duration=12"
SRC_A="-f lavfi -i anoisesrc=d=12:c=pink:r=48000:a=0.3"

# 1. H.264 có B-frame + AAC, MP4, keyframe mỗi 1 s (giống camera điện thoại)
gen h264_aac.mp4 $SRC_V $SRC_A -c:v libx264 -preset veryfast -bf 3 -g 30 -keyint_min 30 -sc_threshold 0 -pix_fmt yuv420p -c:a aac -b:a 128k -shortest
# 2. HEVC + AAC, MP4, quay dọc (xoay 90 độ)
gen hevc_raw.mp4 $SRC_V $SRC_A -c:v libx265 -x265-params log-level=error:keyint=30:bframes=4 -tag:v hvc1 -c:a aac -shortest
gen hevc_rot.mp4 -display_rotation 90 -i hevc_raw.mp4 -c copy
# 3. H.264 + AAC trong MKV, keyframe thưa (3 s)
gen h264_aac.mkv $SRC_V $SRC_A -c:v libx264 -preset veryfast -bf 2 -g 90 -c:a aac -shortest
# 4. MPEG-TS (thời điểm bắt đầu khác 0)
gen h264_aac.ts $SRC_V $SRC_A -c:v libx264 -preset veryfast -bf 3 -g 30 -c:a aac -shortest
# 4b. File H.264 thứ hai cùng thông số (nội dung khác) để test ghép nhiều video
gen h264_aac_b.mp4 -f lavfi -i testsrc=size=320x240:rate=30:duration=10 -f lavfi -i anoisesrc=d=10:c=brown:r=48000:a=0.3 -c:v libx264 -preset veryfast -bf 3 -g 30 -keyint_min 30 -sc_threshold 0 -pix_fmt yuv420p -c:a aac -b:a 128k -shortest
# 5. VP9 + Opus trong WebM
gen vp9_opus.webm $SRC_V $SRC_A -c:v libvpx-vp9 -deadline realtime -g 30 -c:a libopus -shortest

fail=0
run() {
  ./test_sync "$@" || fail=1
  # File ra phải giải mã được, không lỗi
  if [ -f "$1" ] && [ -n "$(ffmpeg -v error -i "$1" -f null - 2>&1)" ]; then
    echo "  FAIL: $1 có lỗi khi giải mã"; fail=1
  fi
  if false && [ -n "$(ffmpeg -v error -i "$2" -f null - 2>&1)" ]; then
    echo "  FAIL: $2 có lỗi khi giải mã"; fail=1
  fi
}
run out1.mp4 mp4 1 h264_aac.mp4
run out3.mp4 mp4 3 h264_aac.mp4
run out_hevc.mp4 mp4 3 hevc_rot.mp4
run out.mkv matroska 2 h264_aac.mkv
run out.ts mpegts 3 h264_aac.ts
run out.webm webm 2 vp9_opus.webm
# Ghép đoạn từ hai video khác nhau (cùng thông số)
run out_multi.mp4 mp4 4 h264_aac.mp4 h264_aac_b.mp4
# Hai video khác codec: phải báo không ghép lossless được
EXPECT_INCOMPATIBLE=1 ./test_sync out_bad.mp4 mp4 2 h264_aac.mp4 hevc_rot.mp4 || fail=1

if [ "$fail" -ne 0 ]; then echo "CÓ TEST KHÔNG ĐẠT"; exit 1; fi
echo "TẤT CẢ TEST ĐẠT"
