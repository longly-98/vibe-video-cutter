/*
 * Lõi cắt/ghép video lossless (stream copy) dùng libavformat.
 * Không phụ thuộc JNI để có thể build và test trên máy tính.
 *
 * Mọi thời gian trong API này tính bằng micro giây (µs) và TƯƠNG ĐỐI với
 * thời điểm bắt đầu của file (giống vị trí mà trình phát hiển thị).
 */
#ifndef CUTTER_CORE_H
#define CUTTER_CORE_H

#include <stdint.h>
#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

#define CUT_ERR_CANCELLED   (-100001)
#define CUT_ERR_NO_STREAM   (-100002)
#define CUT_ERR_BAD_ARGS    (-100003)
#define CUT_ERR_EMPTY       (-100004)
#define CUT_ERR_INCOMPATIBLE (-100005)

typedef struct {
    int64_t start_us;
    int64_t end_us;
} CutSegment;

/* Một đoạn của một file nguồn bất kỳ (dùng khi ghép nhiều video). */
typedef struct {
    const char *path;
    int64_t start_us;
    int64_t end_us;
} CutPart;

/* Gọi lại báo tiến trình: segment = chỉ số đoạn, fraction = 0..1 trong đoạn đó. */
typedef void (*cut_progress_fn)(void *user, int segment, double fraction);

/* Đọc thông tin file, ghi JSON vào out. Trả 0 nếu thành công. */
int cut_probe(const char *path, char *out, size_t cap);

/* Lấy danh sách keyframe của track video (µs, tăng dần). *out cấp phát bằng malloc. */
int cut_keyframes(const char *path, int64_t **out, int *count);

/*
 * Cắt các đoạn và ghi tất cả vào MỘT file đầu ra theo thứ tự (gộp nếu nseg > 1).
 * muxer: tên muxer FFmpeg ("mp4", "mov", "matroska", "webm", "mpegts", "avi", "flv").
 * cancel: con trỏ tới cờ; khác 0 thì dừng và trả CUT_ERR_CANCELLED.
 */
int cut_export(const char *in_path, const char *out_path, const char *muxer,
               const CutSegment *segs, int nseg, int keep_audio,
               cut_progress_fn cb, void *user, volatile int *cancel,
               char *err, size_t errcap);

/*
 * Như cut_export nhưng mỗi đoạn có thể lấy từ một file khác nhau. Các file phải có cùng
 * codec, độ phân giải, số track và thông số mã hóa; nếu không trả CUT_ERR_INCOMPATIBLE.
 */
int cut_export_parts(const CutPart *parts, int nparts, const char *out_path, const char *muxer,
                     int keep_audio, cut_progress_fn cb, void *user, volatile int *cancel,
                     char *err, size_t errcap);

#ifdef __cplusplus
}
#endif

#endif
