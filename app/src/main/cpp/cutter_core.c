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
    int64_t last_dts;       /* dts cuối đã ghi (time base đầu ra) */
} StreamState;

static int keep_codec_tag(const AVOutputFormat *ofmt, const AVCodecParameters *par) {
    unsigned int tmp;
    return !ofmt->codec_tag ||
           av_codec_get_id(ofmt->codec_tag, par->codec_tag) == par->codec_id ||
           !av_codec_get_tag2(ofmt->codec_tag, par->codec_id, &tmp);
}

int cut_export(const char *in_path, const char *out_path, const char *muxer,
               const CutSegment *segs, int nseg, int keep_audio,
               cut_progress_fn cb, void *user, volatile int *cancel,
               char *err, size_t errcap) {
    if (!in_path || !out_path || !segs || nseg <= 0) {
        set_err(err, errcap, "Tham số không hợp lệ", 0);
        return CUT_ERR_BAD_ARGS;
    }
    for (int i = 0; i < nseg; i++) {
        if (segs[i].end_us <= segs[i].start_us) {
            set_err(err, errcap, "Đoạn rỗng hoặc ngược", 0);
            return CUT_ERR_BAD_ARGS;
        }
    }

    int ret;
    AVFormatContext *ic = NULL, *oc = NULL;
    StreamState *ss = NULL;
    AVPacket *pkt = NULL;
    AVPacket **queue = NULL;
    int qn = 0;
    int64_t *kf = NULL;
    int nkf = 0;
    int header_written = 0;
    int64_t total_written = 0;

    ret = open_input(in_path, &ic);
    if (ret < 0) { set_err(err, errcap, "Không mở được file nguồn", ret); goto end; }

    const int64_t start0 = file_start_us(ic);
    const int v = find_video(ic);
    int master = v;
    if (master < 0) master = find_audio(ic);
    if (master < 0) {
        ret = CUT_ERR_NO_STREAM;
        set_err(err, errcap, "Không có track video/âm thanh", 0);
        goto end;
    }
    if (v >= 0) {
        ret = keyframes_abs(in_path, &kf, &nkf);
        if (ret < 0) { set_err(err, errcap, "Không đọc được keyframe", ret); goto end; }
        if (nkf == 0) {
            ret = CUT_ERR_NO_STREAM;
            set_err(err, errcap, "Video không có keyframe", 0);
            goto end;
        }
    }

    ret = avformat_alloc_output_context2(&oc, NULL, muxer, out_path);
    if (ret < 0 || !oc) { set_err(err, errcap, "Không tạo được file đích", ret); goto end; }

    ss = calloc(ic->nb_streams, sizeof(StreamState));
    queue = calloc(MAX_QUEUE, sizeof(AVPacket *));
    pkt = av_packet_alloc();
    if (!ss || !queue || !pkt) { ret = AVERROR(ENOMEM); set_err(err, errcap, "Hết bộ nhớ", ret); goto end; }

    for (unsigned i = 0; i < ic->nb_streams; i++) {
        AVStream *ist = ic->streams[i];
        enum AVMediaType t = ist->codecpar->codec_type;
        ss[i].out_index = -1;
        ss[i].last_dts = AV_NOPTS_VALUE;
        int keep = ((int)i == v) || ((int)i == master) || (keep_audio && t == AVMEDIA_TYPE_AUDIO);
        if (!keep) continue;
        AVStream *ost = avformat_new_stream(oc, NULL);
        if (!ost) { ret = AVERROR(ENOMEM); goto end; }
        ret = avcodec_parameters_copy(ost->codecpar, ist->codecpar);
        if (ret < 0) { set_err(err, errcap, "Không chép được thông số track", ret); goto end; }
        if (!keep_codec_tag(oc->oformat, ist->codecpar)) ost->codecpar->codec_tag = 0;
        ost->time_base = ist->time_base;
        ost->disposition = ist->disposition;
        av_dict_copy(&ost->metadata, ist->metadata, 0);
        ost->avg_frame_rate = ist->avg_frame_rate;
        ost->r_frame_rate = ist->r_frame_rate;
        ost->sample_aspect_ratio = ist->sample_aspect_ratio;
        ss[i].out_index = ost->index;
        ss[i].is_master = (int)i == master;
    }
    av_dict_copy(&oc->metadata, ic->metadata, 0);

    if (!(oc->oformat->flags & AVFMT_NOFILE)) {
        ret = avio_open(&oc->pb, out_path, AVIO_FLAG_WRITE);
        if (ret < 0) { set_err(err, errcap, "Không ghi được file đích", ret); goto end; }
    }
    ret = avformat_write_header(oc, NULL);
    if (ret < 0) { set_err(err, errcap, "Muxer không nhận các track này", ret); goto end; }
    header_written = 1;

    AVRational master_fr = v >= 0 ? av_guess_frame_rate(ic, ic->streams[v], NULL) : (AVRational){0, 1};
    int64_t frame_us = (master_fr.num > 0 && master_fr.den > 0)
                           ? av_rescale_q(1, av_inv_q(master_fr), US_Q) : 20000;

    int64_t prev_end_out_us = 0;        /* điểm kết thúc video (pts+dur) đã ghi, µs đầu ra */
    int64_t last_master_dts_out_us = AV_NOPTS_VALUE;
    int64_t last_progress = 0;

    for (int si = 0; si < nseg; si++) {
        const int64_t S = segs[si].start_us + start0;
        const int64_t E = segs[si].end_us + start0;

        /* Quy tắc 1: chọn keyframe K <= S. */
        int64_t K_target = S;
        if (v >= 0) {
            K_target = kf[0];
            for (int k = 0; k < nkf; k++) {
                if (kf[k] <= S) K_target = kf[k]; else break;
            }
            if (K_target >= E) {
                ret = CUT_ERR_EMPTY;
                set_err(err, errcap, "Đoạn không chứa keyframe nào", 0);
                goto end;
            }
        }

        /* Tua sớm hơn K một chút: một số định dạng (TS, MKV) tua không chính xác,
         * có thể rơi sau K. Các gói trước K sẽ bị bỏ qua bên dưới. */
        int64_t seek_to = K_target - SEEK_MARGIN_US;
        if (seek_to < start0) seek_to = start0;
        ret = av_seek_frame(ic, -1, seek_to, AVSEEK_FLAG_BACKWARD);
        if (ret < 0) ret = av_seek_frame(ic, -1, seek_to, AVSEEK_FLAG_BACKWARD | AVSEEK_FLAG_ANY);
        if (ret < 0) { set_err(err, errcap, "Không tua được tới điểm cắt", ret); goto end; }

        for (unsigned i = 0; i < ic->nb_streams; i++) ss[i].done = 0;
        int started = 0;
        int64_t K = K_target;
        int64_t base_us = 0;
        int64_t seg_written = 0;
        int64_t seg_end_out_us = prev_end_out_us;

        for (;;) {
            if (cancel && *cancel) { ret = CUT_ERR_CANCELLED; set_err(err, errcap, "Đã hủy", 0); goto end; }

            ret = av_read_frame(ic, pkt);
            if (ret == AVERROR_EOF) { ret = 0; break; }
            if (ret < 0) { set_err(err, errcap, "Lỗi đọc file nguồn", ret); goto end; }

            const int idx = pkt->stream_index;
            if (idx < 0 || (unsigned)idx >= ic->nb_streams || ss[idx].out_index < 0 || ss[idx].done) {
                av_packet_unref(pkt);
                goto check_done;
            }
            AVStream *ist = ic->streams[idx];
            int64_t ts = pkt->pts != AV_NOPTS_VALUE ? pkt->pts : pkt->dts;
            if (ts == AV_NOPTS_VALUE) { av_packet_unref(pkt); goto check_done; }
            int64_t ts_us = av_rescale_q(ts, ist->time_base, US_Q);
            int64_t dts_us = pkt->dts != AV_NOPTS_VALUE ? av_rescale_q(pkt->dts, ist->time_base, US_Q) : ts_us;

            if (ss[idx].is_master) {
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
                    /* Đẩy các gói đang chờ (âm thanh đọc trước keyframe) có pts >= K. */
                    for (int q = 0; q < qn; q++) {
                        AVPacket *qp = queue[q];
                        AVStream *qs = ic->streams[qp->stream_index];
                        int64_t qts = qp->pts != AV_NOPTS_VALUE ? qp->pts : qp->dts;
                        int64_t qus = av_rescale_q(qts, qs->time_base, US_Q);
                        if (qus >= K && qus < E && !ss[qp->stream_index].done) {
                            AVPacket *tmp = qp;
                            /* ghi gói chờ: dùng cùng logic như bên dưới */
                            int sidx = tmp->stream_index;
                            AVStream *ost = oc->streams[ss[sidx].out_index];
                            av_packet_rescale_ts(tmp, qs->time_base, ost->time_base);
                            int64_t off = av_rescale_q(base_us - K, US_Q, ost->time_base);
                            if (tmp->pts != AV_NOPTS_VALUE) tmp->pts += off;
                            if (tmp->dts != AV_NOPTS_VALUE) tmp->dts += off;
                            if (tmp->dts != AV_NOPTS_VALUE && ss[sidx].last_dts != AV_NOPTS_VALUE &&
                                tmp->dts <= ss[sidx].last_dts) {
                                av_packet_free(&queue[q]);
                                continue;
                            }
                            if (tmp->dts != AV_NOPTS_VALUE) ss[sidx].last_dts = tmp->dts;
                            tmp->stream_index = ss[sidx].out_index;
                            tmp->pos = -1;
                            ret = av_interleaved_write_frame(oc, tmp);
                            av_packet_free(&queue[q]);
                            if (ret < 0) { set_err(err, errcap, "Lỗi ghi file", ret); goto end; }
                            seg_written++;
                        } else {
                            av_packet_free(&queue[q]);
                        }
                    }
                    qn = 0;
                } else if (v >= 0 && !(pkt->flags & AV_PKT_FLAG_KEY) && pkt->pts != AV_NOPTS_VALUE &&
                           ts_us < K) {
                    /* Khung đứng trước K (vd. RASL của HEVC open-GOP) tham chiếu GOP trước,
                     * không giải mã được: bỏ. */
                    av_packet_unref(pkt);
                    continue;
                } else if ((v >= 0 ? dts_us : ts_us) >= E) {
                    /* Quy tắc 4: dừng theo dts để không cắt mất khung mà B-frame cần. */
                    ss[idx].done = 1;
                    av_packet_unref(pkt);
                    goto check_done;
                }
            } else {
                /* Track phụ (âm thanh). Quy tắc 5: dừng ở cùng điểm cuối. */
                if (ts_us >= E) {
                    ss[idx].done = 1;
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

            {
                /* Quy tắc 2: cùng một độ dời (base - K) cho mọi track. */
                AVStream *ost = oc->streams[ss[idx].out_index];
                av_packet_rescale_ts(pkt, ist->time_base, ost->time_base);
                int64_t off = av_rescale_q(base_us - K, US_Q, ost->time_base);
                if (pkt->pts != AV_NOPTS_VALUE) pkt->pts += off;
                if (pkt->dts != AV_NOPTS_VALUE) pkt->dts += off;

                if (pkt->dts == AV_NOPTS_VALUE) {
                    /* Một số demuxer (MKV) không cho dts ở vài gói đầu sau khi tua:
                     * tạo dts tăng dần và không lớn hơn pts. */
                    if (ss[idx].last_dts != AV_NOPTS_VALUE) pkt->dts = ss[idx].last_dts + 1;
                    else pkt->dts = pkt->pts - av_rescale_q(3 * frame_us, US_Q, ost->time_base);
                    if (pkt->pts != AV_NOPTS_VALUE && pkt->dts > pkt->pts) pkt->dts = pkt->pts;
                }
                if (pkt->dts != AV_NOPTS_VALUE && ss[idx].last_dts != AV_NOPTS_VALUE &&
                    pkt->dts <= ss[idx].last_dts) {
                    if (ss[idx].is_master) {
                        pkt->dts = ss[idx].last_dts + 1;
                        if (pkt->pts != AV_NOPTS_VALUE && pkt->pts < pkt->dts) pkt->pts = pkt->dts;
                    } else {
                        av_packet_unref(pkt);
                        continue;
                    }
                }
                if (pkt->dts != AV_NOPTS_VALUE) ss[idx].last_dts = pkt->dts;

                if (ss[idx].is_master) {
                    if (pkt->dts != AV_NOPTS_VALUE)
                        last_master_dts_out_us = av_rescale_q(pkt->dts, ost->time_base, US_Q);
                    int64_t p = pkt->pts != AV_NOPTS_VALUE ? pkt->pts : pkt->dts;
                    int64_t dur_us = pkt->duration > 0 ? av_rescale_q(pkt->duration, ost->time_base, US_Q) : frame_us;
                    int64_t end_us = av_rescale_q(p, ost->time_base, US_Q) + dur_us;
                    if (end_us > seg_end_out_us) seg_end_out_us = end_us;

                    if (cb) {
                        int64_t now = av_gettime_relative();
                        if (now - last_progress > 50000) {
                            last_progress = now;
                            double f = (double)(ts_us - K) / (double)(E - K);
                            cb(user, si, f < 0 ? 0 : (f > 1 ? 1 : f));
                        }
                    }
                }
                pkt->stream_index = ss[idx].out_index;
                pkt->pos = -1;
                ret = av_interleaved_write_frame(oc, pkt);
                if (ret < 0) { set_err(err, errcap, "Lỗi ghi file", ret); goto end; }
                seg_written++;
            }

        check_done:;
            int all_done = 1;
            for (unsigned i = 0; i < ic->nb_streams; i++)
                if (ss[i].out_index >= 0 && !ss[i].done) { all_done = 0; break; }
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
    av_packet_free(&pkt);
    free(ss);
    free(kf);
    if (ic) avformat_close_input(&ic);
    if (ret < 0) remove(out_path);
    return ret;
}
