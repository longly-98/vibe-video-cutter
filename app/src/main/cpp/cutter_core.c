/*
 * Lõi cắt/ghép video lossless. Xem cutter_core.h.
 *
 * Quy tắc giữ hình và tiếng không lệch (xem tài liệu kế hoạch):
 *  1. Mỗi đoạn bắt đầu ở keyframe K <= điểm đầu; MỌI track bắt đầu từ K.
 *  2. Mọi track của một đoạn dời cùng một lượng (base - K).
 *  3. Thông tin track (edit list, độ trễ đầu, góc xoay...) được chép nguyên.
 *  4. Video có B-frame: lọc theo dts ở điểm cuối để không làm hỏng khung.
 *  5. Âm thanh dừng ở cùng điểm cuối E.
 *  6. Khi ghép, base của đoạn sau tính từ điểm kết thúc video của đoạn trước.
 */
#include "cutter_core.h"

#include <libavformat/avformat.h>
#include <libavcodec/avcodec.h>
#include <libavutil/avutil.h>
#include <libavutil/display.h>
#include <libavutil/mathematics.h>
#include <libavutil/time.h>

#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define US_Q ((AVRational){1, 1000000})
#define MAX_QUEUE 4096
#define SEEK_MARGIN_US 3000000

static void set_err(char *err, size_t cap, const char *what, int code) {
    if (!err || cap == 0) return;
    char buf[AV_ERROR_MAX_STRING_SIZE] = {0};
    if (code < 0 && code > -100000) av_strerror(code, buf, sizeof(buf));
    snprintf(err, cap, "%s%s%s", what, buf[0] ? ": " : "", buf);
}

static int open_input(const char *path, AVFormatContext **ctx) {
    *ctx = NULL;
    int ret = avformat_open_input(ctx, path, NULL, NULL);
    if (ret < 0) return ret;
    ret = avformat_find_stream_info(*ctx, NULL);
    if (ret < 0) {
        avformat_close_input(ctx);
        return ret;
    }
    return 0;
}

static int64_t file_start_us(const AVFormatContext *ctx) {
    return ctx->start_time == AV_NOPTS_VALUE ? 0 : ctx->start_time;
}

static int find_video(const AVFormatContext *ctx) {
    for (unsigned i = 0; i < ctx->nb_streams; i++) {
        const AVStream *st = ctx->streams[i];
        if (st->codecpar->codec_type == AVMEDIA_TYPE_VIDEO &&
            !(st->disposition & AV_DISPOSITION_ATTACHED_PIC))
            return (int)i;
    }
    return -1;
}

static int find_audio(const AVFormatContext *ctx) {
    for (unsigned i = 0; i < ctx->nb_streams; i++)
        if (ctx->streams[i]->codecpar->codec_type == AVMEDIA_TYPE_AUDIO) return (int)i;
    return -1;
}

static int stream_rotation(const AVStream *st) {
    const AVPacketSideData *sd = av_packet_side_data_get(
        st->codecpar->coded_side_data, st->codecpar->nb_coded_side_data,
        AV_PKT_DATA_DISPLAYMATRIX);
    if (!sd || sd->size < 9 * 4) return 0;
    double r = av_display_rotation_get((const int32_t *)sd->data);
    if (isnan(r)) return 0;
    int deg = (int)lround(-r) % 360;
    if (deg < 0) deg += 360;
    return deg;
}

/* -------------------------------------------------------------- probe */

static void json_escape(char *dst, size_t cap, const char *src) {
    size_t j = 0;
    for (size_t i = 0; src && src[i] && j + 2 < cap; i++) {
        char c = src[i];
        if (c == '"' || c == '\\') { dst[j++] = '\\'; }
        if ((unsigned char)c < 0x20) c = ' ';
        dst[j++] = c;
    }
    dst[j] = 0;
}

int cut_probe(const char *path, char *out, size_t cap) {
    AVFormatContext *ctx;
    int ret = open_input(path, &ctx);
    if (ret < 0) return ret;

    int v = find_video(ctx);
    int a = find_audio(ctx);
    int audio_tracks = 0;
    for (unsigned i = 0; i < ctx->nb_streams; i++)
        if (ctx->streams[i]->codecpar->codec_type == AVMEDIA_TYPE_AUDIO) audio_tracks++;

    int w = 0, h = 0, rot = 0;
    double fps = 0;
    const char *vcodec = "", *acodec = "";
    if (v >= 0) {
        AVStream *st = ctx->streams[v];
        w = st->codecpar->width;
        h = st->codecpar->height;
        rot = stream_rotation(st);
        AVRational fr = av_guess_frame_rate(ctx, st, NULL);
        if (fr.num > 0 && fr.den > 0) fps = av_q2d(fr);
        vcodec = avcodec_get_name(st->codecpar->codec_id);
    }
    if (a >= 0) acodec = avcodec_get_name(ctx->streams[a]->codecpar->codec_id);

    char fmt[128];
    json_escape(fmt, sizeof(fmt), ctx->iformat ? ctx->iformat->name : "");
    int64_t dur = ctx->duration == AV_NOPTS_VALUE ? 0 : ctx->duration;

    snprintf(out, cap,
             "{\"format\":\"%s\",\"durationUs\":%lld,\"hasVideo\":%s,\"width\":%d,"
             "\"height\":%d,\"rotation\":%d,\"fps\":%.4f,\"videoCodec\":\"%s\","
             "\"audioCodec\":\"%s\",\"audioTracks\":%d}",
             fmt, (long long)dur, v >= 0 ? "true" : "false", w, h, rot, fps, vcodec,
             acodec, audio_tracks);
    avformat_close_input(&ctx);
    return 0;
}

/* ---------------------------------------------------------- keyframes */

static int cmp_i64(const void *x, const void *y) {
    int64_t a = *(const int64_t *)x, b = *(const int64_t *)y;
    return a < b ? -1 : a > b;
}

/* Trả keyframe theo thời gian TUYỆT ĐỐI (µs) của file. */
static int keyframes_abs(const char *path, int64_t **out, int *count) {
    *out = NULL;
    *count = 0;
    AVFormatContext *ctx;
    int ret = open_input(path, &ctx);
    if (ret < 0) return ret;
    int v = find_video(ctx);
    if (v < 0) {
        avformat_close_input(&ctx);
        return CUT_ERR_NO_STREAM;
    }
    for (unsigned i = 0; i < ctx->nb_streams; i++)
        ctx->streams[i]->discard = (int)i == v ? AVDISCARD_NONKEY : AVDISCARD_ALL;

    AVRational tb = ctx->streams[v]->time_base;
    int cap = 256, n = 0;
    int64_t *arr = malloc(sizeof(int64_t) * cap);
    AVPacket *pkt = av_packet_alloc();
    if (!arr || !pkt) ret = AVERROR(ENOMEM);
    while (ret >= 0 && av_read_frame(ctx, pkt) >= 0) {
        if (pkt->stream_index == v && (pkt->flags & AV_PKT_FLAG_KEY)) {
            int64_t ts = pkt->pts != AV_NOPTS_VALUE ? pkt->pts : pkt->dts;
            if (ts != AV_NOPTS_VALUE) {
                if (n == cap) {
                    cap *= 2;
                    int64_t *na = realloc(arr, sizeof(int64_t) * cap);
                    if (!na) { ret = AVERROR(ENOMEM); av_packet_unref(pkt); break; }
                    arr = na;
                }
                arr[n++] = av_rescale_q(ts, tb, US_Q);
            }
        }
        av_packet_unref(pkt);
    }
    av_packet_free(&pkt);
    avformat_close_input(&ctx);
    if (ret < 0) { free(arr); return ret; }
    qsort(arr, n, sizeof(int64_t), cmp_i64);
    /* bỏ trùng */
    int m = 0;
    for (int i = 0; i < n; i++)
        if (m == 0 || arr[i] != arr[m - 1]) arr[m++] = arr[i];
    *out = arr;
    *count = m;
    return 0;
}

int cut_keyframes(const char *path, int64_t **out, int *count) {
    AVFormatContext *ctx;
    int ret = open_input(path, &ctx);
    if (ret < 0) return ret;
    int64_t start = file_start_us(ctx);
    avformat_close_input(&ctx);
    ret = keyframes_abs(path, out, count);
    if (ret < 0) return ret;
    for (int i = 0; i < *count; i++) (*out)[i] -= start;
    return 0;
}

/* ------------------------------------------------------------- export */

typedef struct {
    int out_index;          /* -1 = bỏ track này */
    int is_master;
    int done;               /* đã qua điểm cuối của đoạn hiện tại */
} InState;

typedef struct {
    AVFormatContext *ic;
    const char *path;
    InState *st;
    int master;             /* track chính (video, hoặc âm thanh nếu không có video) */
    int video;
    int64_t start0;         /* thời điểm bắt đầu của file (µs) */
    int64_t *kf;
    int nkf;
} Input;

static int keep_codec_tag(const AVOutputFormat *ofmt, const AVCodecParameters *par) {
    unsigned int tmp;
    return !ofmt->codec_tag ||
           av_codec_get_id(ofmt->codec_tag, par->codec_tag) == par->codec_id ||
           !av_codec_get_tag2(ofmt->codec_tag, par->codec_id, &tmp);
}

static void close_input(Input *in) {
    if (in->ic) avformat_close_input(&in->ic);
    free(in->st);
    free(in->kf);
    memset(in, 0, sizeof(*in));
}

/* Chọn các track sẽ giữ theo thứ tự: video trước, rồi các track âm thanh. */
static int pick_tracks(AVFormatContext *ic, int keep_audio, int *list, int *video, int *master) {
    int n = 0;
    *video = find_video(ic);
    *master = *video >= 0 ? *video : find_audio(ic);
    if (*video >= 0) list[n++] = *video;
    for (unsigned i = 0; i < ic->nb_streams && n < 64; i++) {
        if (ic->streams[i]->codecpar->codec_type != AVMEDIA_TYPE_AUDIO) continue;
        if ((int)i == *master || keep_audio) list[n++] = (int)i;
    }
    return n;
}

/* Hai track có ghép lossless được không (cùng codec, thông số, extradata). */
static const char *incompatible(const AVCodecParameters *a, const AVCodecParameters *b) {
    if (a->codec_type != b->codec_type) return "loại track";
    if (a->codec_id != b->codec_id) return "codec";
    if (a->codec_type == AVMEDIA_TYPE_VIDEO) {
        if (a->width != b->width || a->height != b->height) return "độ phân giải";
    } else if (a->codec_type == AVMEDIA_TYPE_AUDIO) {
        if (a->sample_rate != b->sample_rate) return "tần số âm thanh";
        if (a->ch_layout.nb_channels != b->ch_layout.nb_channels) return "số kênh âm thanh";
    }
    if (a->extradata_size != b->extradata_size ||
        (a->extradata_size > 0 && memcmp(a->extradata, b->extradata, a->extradata_size) != 0))
        return "thông số mã hóa";
    return NULL;
}

/* Mở một file nguồn và nối các track của nó vào các track đầu ra. */
static int open_part_input(Input *in, const char *path, AVFormatContext *oc,
                           AVCodecParameters **ref, int nref, int keep_audio, int part,
                           char *err, size_t errcap) {
    int ret = open_input(path, &in->ic);
    if (ret < 0) { set_err(err, errcap, "Không mở được file nguồn", ret); return ret; }
    in->path = path;
    in->start0 = file_start_us(in->ic);
    in->st = calloc(in->ic->nb_streams, sizeof(InState));
    if (!in->st) return AVERROR(ENOMEM);
    for (unsigned i = 0; i < in->ic->nb_streams; i++) in->st[i].out_index = -1;

    int list[64];
    int n = pick_tracks(in->ic, keep_audio, list, &in->video, &in->master);
    if (in->master < 0) {
        set_err(err, errcap, "Không có track video/âm thanh", 0);
        return CUT_ERR_NO_STREAM;
    }
    if (n != nref) {
        snprintf(err, errcap, "Đoạn %d: video có số track khác video đầu tiên, không ghép lossless được", part + 1);
        return CUT_ERR_INCOMPATIBLE;
    }
    for (int k = 0; k < n; k++) {
        const char *why = incompatible(ref[k], in->ic->streams[list[k]]->codecpar);
        if (why) {
            snprintf(err, errcap, "Đoạn %d: video khác %s so với đoạn đầu, không ghép lossless được", part + 1, why);
            return CUT_ERR_INCOMPATIBLE;
        }
        in->st[list[k]].out_index = k;
        in->st[list[k]].is_master = list[k] == in->master;
    }
    (void)oc;
    if (in->video >= 0) {
        ret = keyframes_abs(path, &in->kf, &in->nkf);
        if (ret < 0) { set_err(err, errcap, "Không đọc được keyframe", ret); return ret; }
        if (in->nkf == 0) { set_err(err, errcap, "Video không có keyframe", 0); return CUT_ERR_NO_STREAM; }
    }
    return 0;
}

int cut_export_parts(const CutPart *parts, int nparts, const char *out_path, const char *muxer,
                     int keep_audio, cut_progress_fn cb, void *user, volatile int *cancel,
                     char *err, size_t errcap) {
    if (!parts || nparts <= 0 || !out_path) {
        set_err(err, errcap, "Tham số không hợp lệ", 0);
        return CUT_ERR_BAD_ARGS;
    }
    for (int i = 0; i < nparts; i++) {
        if (!parts[i].path || parts[i].end_us <= parts[i].start_us) {
            set_err(err, errcap, "Đoạn rỗng hoặc ngược", 0);
            return CUT_ERR_BAD_ARGS;
        }
    }

    int ret;
    Input in = {0};
    AVFormatContext *oc = NULL;
    AVCodecParameters *ref[64] = {0};
    int64_t last_dts[64];
    int nout = 0;
    AVPacket *pkt = NULL;
    AVPacket **queue = NULL;
    int qn = 0;
    int header_written = 0;
    int64_t total_written = 0;

    /* Track đầu ra lấy theo file của đoạn đầu tiên. */
    {
        AVFormatContext *first = NULL;
        ret = open_input(parts[0].path, &first);
        if (ret < 0) { set_err(err, errcap, "Không mở được file nguồn", ret); goto end; }
        ret = avformat_alloc_output_context2(&oc, NULL, muxer, out_path);
        if (ret < 0 || !oc) {
            avformat_close_input(&first);
            set_err(err, errcap, "Không tạo được file đích", ret);
            if (ret >= 0) ret = AVERROR(EINVAL);
            goto end;
        }
        int list[64], v, m;
        nout = pick_tracks(first, keep_audio, list, &v, &m);
        if (m < 0) {
            avformat_close_input(&first);
            ret = CUT_ERR_NO_STREAM;
            set_err(err, errcap, "Không có track video/âm thanh", 0);
            goto end;
        }
        for (int k = 0; k < nout; k++) {
            AVStream *ist = first->streams[list[k]];
            AVStream *ost = avformat_new_stream(oc, NULL);
            ref[k] = avcodec_parameters_alloc();
            if (!ost || !ref[k]) { ret = AVERROR(ENOMEM); avformat_close_input(&first); goto end; }
            avcodec_parameters_copy(ref[k], ist->codecpar);
            ret = avcodec_parameters_copy(ost->codecpar, ist->codecpar);
            if (ret < 0) { avformat_close_input(&first); set_err(err, errcap, "Không chép được thông số track", ret); goto end; }
            if (!keep_codec_tag(oc->oformat, ist->codecpar)) ost->codecpar->codec_tag = 0;
            ost->time_base = ist->time_base;
            ost->disposition = ist->disposition;
            av_dict_copy(&ost->metadata, ist->metadata, 0);
            ost->avg_frame_rate = ist->avg_frame_rate;
            ost->r_frame_rate = ist->r_frame_rate;
            ost->sample_aspect_ratio = ist->sample_aspect_ratio;
            last_dts[k] = AV_NOPTS_VALUE;
        }
        av_dict_copy(&oc->metadata, first->metadata, 0);
        avformat_close_input(&first);
    }

    queue = calloc(MAX_QUEUE, sizeof(AVPacket *));
    pkt = av_packet_alloc();
    if (!queue || !pkt) { ret = AVERROR(ENOMEM); set_err(err, errcap, "Hết bộ nhớ", ret); goto end; }

    if (!(oc->oformat->flags & AVFMT_NOFILE)) {
        ret = avio_open(&oc->pb, out_path, AVIO_FLAG_WRITE);
        if (ret < 0) { set_err(err, errcap, "Không ghi được file đích", ret); goto end; }
    }
    ret = avformat_write_header(oc, NULL);
    if (ret < 0) { set_err(err, errcap, "Muxer không nhận các track này", ret); goto end; }
    header_written = 1;

    int64_t prev_end_out_us = 0;        /* điểm kết thúc video (pts+dur) đã ghi, µs đầu ra */
    int64_t last_master_dts_out_us = AV_NOPTS_VALUE;
    int64_t last_progress = 0;
    const int master_out = 0;           /* track chính luôn là track đầu ra số 0 */

    for (int si = 0; si < nparts; si++) {
        if (!in.ic || strcmp(in.path, parts[si].path) != 0) {
            close_input(&in);
            ret = open_part_input(&in, parts[si].path, oc, ref, nout, keep_audio, si, err, errcap);
            if (ret < 0) goto end;
        }
        AVFormatContext *ic = in.ic;
        const int v = in.video;
        AVRational fr = v >= 0 ? av_guess_frame_rate(ic, ic->streams[v], NULL) : (AVRational){0, 1};
        int64_t frame_us = (fr.num > 0 && fr.den > 0) ? av_rescale_q(1, av_inv_q(fr), US_Q) : 20000;

        const int64_t S = parts[si].start_us + in.start0;
        const int64_t E = parts[si].end_us + in.start0;

        /* Quy tắc 1: chọn keyframe K <= S. */
        int64_t K_target = S;
        if (v >= 0) {
            K_target = in.kf[0];
            for (int k = 0; k < in.nkf; k++) {
                if (in.kf[k] <= S) K_target = in.kf[k]; else break;
            }
            if (K_target >= E) {
                ret = CUT_ERR_EMPTY;
                snprintf(err, errcap, "Đoạn %d không chứa keyframe nào", si + 1);
                goto end;
            }
        }

        /* Tua sớm hơn K một chút: một số định dạng (TS, MKV) tua không chính xác,
         * có thể rơi sau K. Các gói trước K sẽ bị bỏ qua bên dưới. */
        int64_t seek_to = K_target - SEEK_MARGIN_US;
        if (seek_to < in.start0) seek_to = in.start0;
        ret = av_seek_frame(ic, -1, seek_to, AVSEEK_FLAG_BACKWARD);
        if (ret < 0) ret = av_seek_frame(ic, -1, seek_to, AVSEEK_FLAG_BACKWARD | AVSEEK_FLAG_ANY);
        if (ret < 0) { set_err(err, errcap, "Không tua được tới điểm cắt", ret); goto end; }

        for (unsigned i = 0; i < ic->nb_streams; i++) in.st[i].done = 0;
        int started = 0;
        int64_t K = K_target;
        int64_t base_us = 0;
        int64_t seg_written = 0;
        int64_t seg_end_out_us = prev_end_out_us;

        for (;;) {
            if (cancel && *cancel) { ret = CUT_ERR_CANCELLED; set_err(err, errcap, "Đã hủy", 0); goto end; }

            int draining = 0;          /* đang ghi các gói chờ */
            AVPacket *cur = pkt;
            ret = av_read_frame(ic, pkt);
            if (ret == AVERROR_EOF) { ret = 0; break; }
            if (ret < 0) { set_err(err, errcap, "Lỗi đọc file nguồn", ret); goto end; }

            int idx = pkt->stream_index;
            if (idx < 0 || (unsigned)idx >= ic->nb_streams || in.st[idx].out_index < 0 || in.st[idx].done) {
                av_packet_unref(pkt);
                goto check_done;
            }
            {
                AVStream *ist = ic->streams[idx];
                int64_t ts = pkt->pts != AV_NOPTS_VALUE ? pkt->pts : pkt->dts;
                if (ts == AV_NOPTS_VALUE) { av_packet_unref(pkt); goto check_done; }
                int64_t ts_us = av_rescale_q(ts, ist->time_base, US_Q);
                int64_t dts_us = pkt->dts != AV_NOPTS_VALUE ? av_rescale_q(pkt->dts, ist->time_base, US_Q) : ts_us;

                if (in.st[idx].is_master) {
                    if (!started) {
                        int is_key = (pkt->flags & AV_PKT_FLAG_KEY) || v < 0;
                        if (!is_key || ts_us < K_target - 1000) { av_packet_unref(pkt); continue; }
                        started = 1;
                        K = ts_us;
                        /* Quy tắc 6: base sao cho đoạn này nối liền đoạn trước, dts tăng dần. */
                        base_us = prev_end_out_us;
                        if (last_master_dts_out_us != AV_NOPTS_VALUE) {
                            int64_t need = last_master_dts_out_us + 1 + (K - dts_us);
                            if (need > base_us) base_us = need;
                        }
                        draining = 1;
                    } else if (v >= 0 && !(pkt->flags & AV_PKT_FLAG_KEY) && pkt->pts != AV_NOPTS_VALUE &&
                               ts_us < K) {
                        /* Khung đứng trước K (vd. RASL của HEVC open-GOP) tham chiếu GOP trước. */
                        av_packet_unref(pkt);
                        continue;
                    } else if ((v >= 0 ? dts_us : ts_us) >= E) {
                        /* Quy tắc 4: dừng theo dts để không cắt mất khung mà B-frame cần. */
                        in.st[idx].done = 1;
                        av_packet_unref(pkt);
                        goto check_done;
                    }
                } else {
                    /* Track phụ (âm thanh). Quy tắc 5: dừng ở cùng điểm cuối. */
                    if (ts_us >= E) {
                        in.st[idx].done = 1;
                        av_packet_unref(pkt);
                        goto check_done;
                    }
                    if (!started) {
                        if (ts_us >= K_target - 5000 && qn < MAX_QUEUE) {
                            queue[qn] = av_packet_clone(pkt);
                            if (queue[qn]) qn++;
                        }
                        av_packet_unref(pkt);
                        continue;
                    }
                    if (ts_us < K) { av_packet_unref(pkt); continue; }
                }
            }

            /* Ghi gói hiện tại; nếu vừa bắt đầu đoạn thì ghi luôn các gói âm thanh đang chờ. */
            for (int q = -1; q < (draining ? qn : 0); q++) {
                AVPacket *w;
                if (q < 0) {
                    w = cur;
                } else {
                    w = queue[q];
                    queue[q] = NULL;
                    AVStream *qs = ic->streams[w->stream_index];
                    int64_t qts = w->pts != AV_NOPTS_VALUE ? w->pts : w->dts;
                    int64_t qus = av_rescale_q(qts, qs->time_base, US_Q);
                    if (qus < K || qus >= E || in.st[w->stream_index].done) { av_packet_free(&w); continue; }
                }
                int sidx = w->stream_index;
                int o = in.st[sidx].out_index;
                AVStream *ist = ic->streams[sidx];
                AVStream *ost = oc->streams[o];
                /* Quy tắc 2: cùng một độ dời (base - K) cho mọi track. */
                av_packet_rescale_ts(w, ist->time_base, ost->time_base);
                int64_t off = av_rescale_q(base_us - K, US_Q, ost->time_base);
                if (w->pts != AV_NOPTS_VALUE) w->pts += off;
                if (w->dts != AV_NOPTS_VALUE) w->dts += off;
                if (w->dts == AV_NOPTS_VALUE) {
                    /* Một số demuxer (MKV) không cho dts ở vài gói đầu sau khi tua. */
                    if (last_dts[o] != AV_NOPTS_VALUE) w->dts = last_dts[o] + 1;
                    else w->dts = w->pts - av_rescale_q(3 * frame_us, US_Q, ost->time_base);
                    if (w->pts != AV_NOPTS_VALUE && w->dts > w->pts) w->dts = w->pts;
                }
                if (last_dts[o] != AV_NOPTS_VALUE && w->dts <= last_dts[o]) {
                    if (o == master_out) {
                        w->dts = last_dts[o] + 1;
                        if (w->pts != AV_NOPTS_VALUE && w->pts < w->dts) w->pts = w->dts;
                    } else {
                        if (q < 0) av_packet_unref(w); else av_packet_free(&w);
                        continue;
                    }
                }
                last_dts[o] = w->dts;

                if (o == master_out) {
                    last_master_dts_out_us = av_rescale_q(w->dts, ost->time_base, US_Q);
                    int64_t p = w->pts != AV_NOPTS_VALUE ? w->pts : w->dts;
                    int64_t dur_us = w->duration > 0 ? av_rescale_q(w->duration, ost->time_base, US_Q) : frame_us;
                    int64_t end_us = av_rescale_q(p, ost->time_base, US_Q) + dur_us;
                    if (end_us > seg_end_out_us) seg_end_out_us = end_us;
                    if (cb) {
                        int64_t now = av_gettime_relative();
                        if (now - last_progress > 50000) {
                            last_progress = now;
                            int64_t pin = av_rescale_q(p, ost->time_base, US_Q) - base_us;
                            double f = (double)pin / (double)(E - K);
                            cb(user, si, f < 0 ? 0 : (f > 1 ? 1 : f));
                        }
                    }
                }
                w->stream_index = o;
                w->pos = -1;
                ret = av_interleaved_write_frame(oc, w);
                if (q >= 0) av_packet_free(&w);
                if (ret < 0) { set_err(err, errcap, "Lỗi ghi file", ret); goto end; }
                seg_written++;
            }
            if (draining) qn = 0;

        check_done:;
            int all_done = 1;
            for (unsigned i = 0; i < ic->nb_streams; i++)
                if (in.st[i].out_index >= 0 && !in.st[i].done) { all_done = 0; break; }
            if (all_done) break;
        }

        for (int q = 0; q < qn; q++) av_packet_free(&queue[q]);
        qn = 0;
        prev_end_out_us = seg_end_out_us;
        total_written += seg_written;
        if (cb) cb(user, si, 1.0);
    }

    if (total_written == 0) {
        ret = CUT_ERR_EMPTY;
        set_err(err, errcap, "Không có dữ liệu trong các đoạn đã chọn", 0);
        goto end;
    }
    ret = av_write_trailer(oc);
    header_written = 0;
    if (ret < 0) set_err(err, errcap, "Lỗi hoàn tất file", ret);

end:
    if (queue) {
        for (int q = 0; q < qn; q++) av_packet_free(&queue[q]);
        free(queue);
    }
    if (header_written && oc) av_write_trailer(oc);
    if (oc) {
        if (!(oc->oformat->flags & AVFMT_NOFILE)) avio_closep(&oc->pb);
        avformat_free_context(oc);
    }
    for (int k = 0; k < 64; k++) avcodec_parameters_free(&ref[k]);
    av_packet_free(&pkt);
    close_input(&in);
    if (ret < 0) remove(out_path);
    return ret;
}

int cut_export(const char *in_path, const char *out_path, const char *muxer,
               const CutSegment *segs, int nseg, int keep_audio,
               cut_progress_fn cb, void *user, volatile int *cancel,
               char *err, size_t errcap) {
    if (!segs || nseg <= 0 || nseg > 4096) {
        set_err(err, errcap, "Tham số không hợp lệ", 0);
        return CUT_ERR_BAD_ARGS;
    }
    CutPart *parts = calloc((size_t)nseg, sizeof(CutPart));
    if (!parts) return AVERROR(ENOMEM);
    for (int i = 0; i < nseg; i++) {
        parts[i].path = in_path;
        parts[i].start_us = segs[i].start_us;
        parts[i].end_us = segs[i].end_us;
    }
    int ret = cut_export_parts(parts, nseg, out_path, muxer, keep_audio, cb, user, cancel, err, errcap);
    free(parts);
    return ret;
}
