/*
 * Test tự động cho lõi cắt/ghép, chạy trên máy tính (Linux) với FFmpeg hệ thống.
 *
 * Cách kiểm:
 *  - Cắt N đoạn và gộp thành một file.
 *  - Lossless: mọi gói trong file ra phải trùng từng byte với một gói của file gốc.
 *  - Không lệch tiếng: với mỗi gói, độ dời thời gian (ra - gốc) của âm thanh phải
 *    bằng độ dời của video ở cùng thời điểm (sai số <= 1 ms).
 *  - Mỗi đoạn bắt đầu bằng keyframe, số đoạn và độ dài từng đoạn đúng.
 *
 * Cách dùng: test_sync <file_gốc> <file_ra> <muxer> <số_đoạn>
 */
#include "cutter_core.h"

#include <libavformat/avformat.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define US_Q ((AVRational){1, 1000000})
#define SYNC_TOL_US 1000

typedef struct {
    int type;          /* 0 = video, 1 = audio */
    int key;
    int64_t pts_us, dur_us;
    int size;
    uint64_t hash;
} Pkt;

typedef struct { Pkt *p; int n, cap; } PktList;

static void push(PktList *l, Pkt p) {
    if (l->n == l->cap) {
        l->cap = l->cap ? l->cap * 2 : 1024;
        l->p = realloc(l->p, sizeof(Pkt) * l->cap);
    }
    l->p[l->n++] = p;
}

static uint64_t fnv(const uint8_t *d, int n) {
    uint64_t h = 1469598103934665603ULL;
    for (int i = 0; i < n; i++) { h ^= d[i]; h *= 1099511628211ULL; }
    return h;
}

static int read_packets(const char *path, PktList *out, int64_t *start_us) {
    AVFormatContext *ic = NULL;
    if (avformat_open_input(&ic, path, NULL, NULL) < 0) return -1;
    if (avformat_find_stream_info(ic, NULL) < 0) return -1;
    *start_us = ic->start_time == AV_NOPTS_VALUE ? 0 : ic->start_time;
    int v = av_find_best_stream(ic, AVMEDIA_TYPE_VIDEO, -1, -1, NULL, 0);
    int a = av_find_best_stream(ic, AVMEDIA_TYPE_AUDIO, -1, -1, NULL, 0);
    AVPacket *pkt = av_packet_alloc();
    while (av_read_frame(ic, pkt) >= 0) {
        int t = pkt->stream_index == v ? 0 : pkt->stream_index == a ? 1 : -1;
        if (t >= 0 && pkt->pts != AV_NOPTS_VALUE) {
            AVRational tb = ic->streams[pkt->stream_index]->time_base;
            Pkt p = {t, !!(pkt->flags & AV_PKT_FLAG_KEY), av_rescale_q(pkt->pts, tb, US_Q),
                     av_rescale_q(pkt->duration, tb, US_Q), pkt->size, fnv(pkt->data, pkt->size)};
            push(out, p);
        }
        av_packet_unref(pkt);
    }
    av_packet_free(&pkt);
    avformat_close_input(&ic);
    return 0;
}

static int cmp_pts(const void *x, const void *y) {
    const Pkt *a = x, *b = y;
    return a->pts_us < b->pts_us ? -1 : a->pts_us > b->pts_us;
}

static int fails = 0;
#define CHECK(cond, ...) do { if (!(cond)) { fails++; printf("  FAIL: " __VA_ARGS__); printf("\n"); } } while (0)

static void progress(void *u, int seg, double f) { (void)u; (void)seg; (void)f; }

static long long json_ll(const char *info, const char *key) {
    char *d = strstr(info, key);
    return d ? atoll(d + strlen(key)) : 0;
}

int main(int argc, char **argv) {
    if (argc < 5) { fprintf(stderr, "usage: %s out muxer nseg in1 [in2 ...]\n", argv[0]); return 2; }
    const char *out = argv[1], *muxer = argv[2];
    int nseg = atoi(argv[3]);
    int nin = argc - 4;
    char **ins = argv + 4;
    const char *in = ins[0];
    const int expect_incompat = getenv("EXPECT_INCOMPATIBLE") != NULL;
    printf("== %d file -> %s (%s), %d đoạn%s\n", nin, out, muxer, nseg, expect_incompat ? " (mong đợi báo khác thông số)" : "");

    char info[1024];
    if (cut_probe(in, info, sizeof(info)) != 0) { printf("  FAIL: probe\n"); return 1; }
    printf("  probe: %s\n", info);
    char *f = strstr(info, "\"fps\":");
    double fps = f ? atof(f + 6) : 30;
    int64_t frame_us = (int64_t)(1e6 / (fps > 0 ? fps : 30));

    /* Keyframe và thời lượng của từng file nguồn */
    int64_t *kfs[8]; int nkfs[8]; long long durs[8];
    for (int i = 0; i < nin && i < 8; i++) {
        char inf[1024];
        if (cut_probe(ins[i], inf, sizeof(inf)) != 0) { printf("  FAIL: probe %s\n", ins[i]); return 1; }
        durs[i] = json_ll(inf, "\"durationUs\":");
        if (cut_keyframes(ins[i], &kfs[i], &nkfs[i]) != 0 || nkfs[i] == 0) { printf("  FAIL: keyframes\n"); return 1; }
    }
    printf("  %d keyframe, đầu tiên %lld us\n", nkfs[0], (long long)kfs[0][0]);

    /* Các đoạn rải đều, điểm đầu cố ý không trùng keyframe; đoạn i lấy từ file i % nin. */
    CutPart segs[8];
    int64_t *kf; int nkf;
    for (int i = 0; i < nseg; i++) {
        int src_i = i % nin;
        long long dur = durs[src_i];
        double a = (double)(2 * i + 1) / (2 * nseg + 1);
        double b = (double)(2 * i + 2) / (2 * nseg + 1);
        segs[i].path = ins[src_i];
        segs[i].start_us = (int64_t)(dur * a) + 123457;
        segs[i].end_us = (int64_t)(dur * b) + 7777;
    }
    volatile int cancel = 0;
    char err[256] = {0};
    int ret = cut_export_parts(segs, nseg, out, muxer, 1, progress, NULL, &cancel, err, sizeof(err));
    if (expect_incompat) {
        CHECK(ret == CUT_ERR_INCOMPATIBLE, "mong đợi báo khác thông số, nhận %d", ret);
        printf("  thông báo: %s\n", err);
        printf(fails ? "  => KHÔNG ĐẠT\n" : "  => ĐẠT\n");
        return fails ? 1 : 0;
    }
    if (ret != 0) { printf("  FAIL: export %d %s\n", ret, err); return 1; }

    PktList src = {0}, dst = {0};
    int64_t s0, o0;
    for (int i = 0; i < nin; i++) read_packets(ins[i], &src, &s0);
    read_packets(out, &dst, &o0);
    qsort(dst.p, dst.n, sizeof(Pkt), cmp_pts);
    printf("  gói nguồn %d, gói ra %d\n", src.n, dst.n);
    CHECK(dst.n > 0, "file ra không có gói nào");

    /* Ghép mỗi gói ra với gói gốc trùng dữ liệu -> độ dời. */
    int64_t *off = calloc(dst.n, sizeof(int64_t));
    int64_t last_off[2] = {INT64_MIN, INT64_MIN};
    int unmatched = 0;
    for (int i = 0; i < dst.n; i++) {
        Pkt *o = &dst.p[i];
        int best = -1;
        int64_t bestd = INT64_MAX;
        for (int j = 0; j < src.n; j++) {
            Pkt *s = &src.p[j];
            if (s->type != o->type || s->size != o->size || s->hash != o->hash) continue;
            int64_t cand = o->pts_us - s->pts_us;
            int64_t dd = last_off[o->type] == INT64_MIN ? 0 : llabs(cand - last_off[o->type]);
            if (dd < bestd) { bestd = dd; best = j; }
        }
        if (best < 0) { unmatched++; off[i] = INT64_MIN; continue; }
        off[i] = o->pts_us - src.p[best].pts_us;
        last_off[o->type] = off[i];
    }
    CHECK(unmatched == 0, "%d gói ra không trùng gói gốc (không lossless)", unmatched);

    /* Đếm đoạn theo độ dời của video, kiểm keyframe đầu đoạn và độ dài. */
    int segs_found = 0;
    int64_t cur_off = INT64_MIN, seg_min = 0, seg_max = 0;
    int64_t seg_off[16];
    int64_t seg_len[16];
    for (int i = 0; i < dst.n; i++) {
        if (dst.p[i].type != 0 || off[i] == INT64_MIN) continue;
        if (cur_off == INT64_MIN || llabs(off[i] - cur_off) > SYNC_TOL_US) {
            if (segs_found > 0) seg_len[segs_found - 1] = seg_max - seg_min;
            CHECK(dst.p[i].key, "đoạn %d không bắt đầu bằng keyframe", segs_found);
            if (segs_found < 16) seg_off[segs_found] = off[i];
            segs_found++;
            cur_off = off[i];
            seg_min = dst.p[i].pts_us;
            seg_max = seg_min;
        }
        int64_t e = dst.p[i].pts_us + (dst.p[i].dur_us > 0 ? dst.p[i].dur_us : frame_us);
        if (e > seg_max) seg_max = e;
    }
    if (segs_found > 0) seg_len[segs_found - 1] = seg_max - seg_min;
    CHECK(segs_found == nseg, "tìm thấy %d đoạn, mong đợi %d", segs_found, nseg);

    for (int i = 0; i < segs_found && i < nseg && i < 16; i++) {
        /* K = keyframe <= điểm đầu */
        kf = kfs[i % nin]; nkf = nkfs[i % nin];
        int64_t K = kf[0];
        for (int k = 0; k < nkf; k++) if (kf[k] <= segs[i].start_us) K = kf[k];
        int64_t want = segs[i].end_us - K;
        int64_t got = seg_len[i];
        printf("  đoạn %d: dài %.3f s (mong đợi ~%.3f s)\n", i, got / 1e6, want / 1e6);
        CHECK(got >= want - 2 * frame_us && got <= want + 5 * frame_us,
              "đoạn %d dài %lld us, mong đợi %lld us", i, (long long)got, (long long)want);
    }

    /* Đồng bộ: độ dời âm thanh == độ dời video ở cùng thời điểm. */
    int checked = 0, bad = 0;
    int64_t worst = 0;
    for (int i = 0; i < dst.n; i++) {
        if (dst.p[i].type != 1 || off[i] == INT64_MIN) continue;
        int64_t vo = INT64_MIN;
        for (int j = 0; j < dst.n; j++) {
            if (dst.p[j].type != 0 || off[j] == INT64_MIN) continue;
            /* MP4 làm tròn edit list theo ms nên cho phép lệch biên SYNC_TOL_US */
            if (dst.p[j].pts_us <= dst.p[i].pts_us + SYNC_TOL_US || vo == INT64_MIN) vo = off[j];
            if (dst.p[j].pts_us > dst.p[i].pts_us + SYNC_TOL_US) break;
        }
        if (vo == INT64_MIN) continue;
        int64_t diff = llabs(off[i] - vo);
        if (diff > worst) worst = diff;
        if (diff > SYNC_TOL_US) {
            if (bad < 3) printf("  lệch: gói âm thanh ra %lld us, độ dời %lld, video %lld\n",
                               (long long)dst.p[i].pts_us, (long long)off[i], (long long)vo);
            bad++;
        }
        checked++;
    }
    printf("  đồng bộ: %d gói âm thanh, lệch lớn nhất %lld us\n", checked, (long long)worst);
    CHECK(checked > 0, "file ra không có âm thanh");
    CHECK(bad == 0, "%d gói âm thanh lệch hơn %d us so với video", bad, SYNC_TOL_US);
    (void)seg_off;

    /* Góc xoay và độ phân giải phải giữ nguyên. */
    char info2[1024];
    if (cut_probe(out, info2, sizeof(info2)) == 0) {
        const char *keys[] = {"\"rotation\":", "\"width\":", "\"height\":", "\"videoCodec\":"};
        for (int k = 0; k < 4; k++) {
            char *x = strstr(info, keys[k]), *y = strstr(info2, keys[k]);
            int lx = x ? (int)strcspn(x, ",}") : 0, ly = y ? (int)strcspn(y, ",}") : 0;
            CHECK(x && y && lx == ly && strncmp(x, y, lx) == 0, "khác %s: %.*s / %.*s", keys[k], lx, x ? x : "", ly, y ? y : "");
        }
    } else {
        CHECK(0, "không đọc được file ra");
    }

    printf(fails ? "  => KHÔNG ĐẠT\n" : "  => ĐẠT\n");
    return fails ? 1 : 0;
}
