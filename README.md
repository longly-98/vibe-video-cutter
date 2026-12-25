# Vibe Video Cutter

App Android cắt và ghép video **lossless**: chỉ sao chép dữ liệu, không mã hóa lại, nên nhanh và giữ nguyên chất lượng. Giao diện tiếng Việt (có tiếng Anh).

## Tải về và cài đặt

1. Mở trang [Releases](../../releases/latest) trên điện thoại, tải file `VibeVideoCutter-*.apk`.
2. Mở file vừa tải và cho phép "Cài đặt ứng dụng không rõ nguồn". Nếu bật Auto Blocker của Samsung, hãy tạm tắt.
3. Mỗi lần đẩy code lên nhánh `main`, GitHub Actions tự build và tạo bản mới. Bản mới cài đè lên bản cũ được.

## Cách dùng

- **THÊM**: thêm video từ Thư viện hoặc Tệp. Thêm được nhiều video vào cùng một phiên; hàng chip phía trên khung xem trước để chuyển giữa các video (dấu × để bỏ một video, "Phiên mới" trong menu THÊM để bỏ hết).
- Vuốt timeline để tua, chụm hai ngón để thu phóng. Kim trắng ở giữa là vị trí hiện tại.
- Nút ◀◀ / ▶▶: lùi/tiến 1 khung; **giữ** để nhảy tới keyframe trước/sau. Vạch xanh dưới timeline là keyframe.
- **Đặt đầu / Đặt cuối**: lấy vị trí kim làm đầu/cuối đoạn đang chọn (bấm được cả khi đang phát).
- **Kéo thả**: kéo tay nắm vàng ở hai đầu đoạn đang chọn để chỉnh đầu/cuối. Thả tay thì kim nhảy tới đó để chỉnh tiếp từng khung.
- **Thêm đoạn**: tạo đoạn mới (B, C…). Bấm vào đoạn trên timeline để chọn. Nút chữ cái mở danh sách đoạn để đổi thứ tự hoặc xóa.
- **Xóa đoạn**: xóa đoạn đang chọn (nút ở thanh dưới), hoặc xóa bất kỳ đoạn nào trong danh sách đoạn.
- **CẮT**: ghép các đoạn (kể cả từ nhiều video, theo thứ tự trong danh sách đoạn) thành một file, hoặc mỗi đoạn một file. File lưu ở `Movies/VideoCutter`, tên bắt đầu bằng tên video gốc: `tên-gốc_A.mp4`, `tên-gốc_B.mp4`… hoặc `tên-gốc_ghep.mp4` (tên của video chứa đoạn đầu tiên). Hộp thoại xuất hiện thời lượng từng đoạn, thời lượng file ghép, và thời lượng thật của file ra khi xong. Ghép nhiều video lossless chỉ được khi các video cùng codec, độ phân giải và thông số âm thanh (vd. cùng quay bằng một máy, cùng chế độ); nếu khác, app báo và bạn chọn xuất mỗi đoạn một file.
- Cài đặt (ngôn ngữ) ở nút ⋮ góc trên bên phải.

Giới hạn của cắt lossless: điểm đầu mỗi đoạn được đưa về keyframe gần nhất phía trước (app hiển thị "Cắt từ …").

## Cấu trúc

| Thư mục | Nội dung |
| --- | --- |
| `app/src/main/cpp/cutter_core.c` | Lõi cắt/ghép bằng libavformat, giữ hình–tiếng đồng bộ |
| `app/src/main/cpp/cutter_jni.c` | Cầu nối JNI |
| `app/src/main/java/.../ui` | Giao diện Jetpack Compose, ExoPlayer |
| `scripts/build_ffmpeg_android.sh` | Build FFmpeg chỉ có phần đọc/ghi container (không encoder) |
| `tests/host` | Test tự động chạy trên Linux/CI |
| `app/src/androidTest` | Test chạy trên điện thoại |

## Test tự động

- **Trên CI / Linux** (chạy mỗi lần push): `tests/host/run.sh`. Tạo video mẫu (H.264, HEVC xoay dọc, MKV, TS, WebM), cắt và ghép, rồi kiểm tra:
  mọi gói dữ liệu trùng từng byte với file gốc, âm thanh và video dời cùng một lượng (lệch ≤ 1 ms), mỗi đoạn bắt đầu bằng keyframe, độ dài đúng, file ra giải mã không lỗi.
- **Trên điện thoại** (cắm cáp, bật Gỡ lỗi USB): `./gradlew connectedAndroidTest`.

## Build trên máy tính

```bash
export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/27.2.12479018
scripts/build_ffmpeg_android.sh
./gradlew assembleRelease
```

Khóa ký: CI tự tạo một khóa và giữ trong cache riêng của repo. Cache bị xóa nếu repo không build trong 7 ngày; khi đó bản mới không cài đè được, phải gỡ app cũ trước. Để cố định khóa, thêm GitHub Secrets `SIGNING_KEYSTORE_BASE64` (file .jks mã hóa base64, alias `vibe`) và `SIGNING_STORE_PASSWORD`.

FFmpeg được dùng theo giấy phép LGPL 2.1.
