/* Cầu nối JNI giữa Kotlin (NativeCutter) và cutter_core. */
#include <jni.h>
#include <android/log.h>
#include <stdlib.h>
#include <string.h>

#include <libavutil/log.h>

#include "cutter_core.h"

#define TAG "VideoCutter"

static volatile int g_cancel = 0;

static void log_cb(void *avcl, int level, const char *fmt, va_list vl) {
    (void)avcl;
    if (level > AV_LOG_WARNING) return;
    __android_log_vprint(level <= AV_LOG_ERROR ? ANDROID_LOG_ERROR : ANDROID_LOG_WARN, TAG, fmt, vl);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)vm; (void)reserved;
    av_log_set_callback(log_cb);
    return JNI_VERSION_1_6;
}

JNIEXPORT jstring JNICALL
Java_com_vibe_videocutter_core_NativeCutter_probe(JNIEnv *env, jobject thiz, jstring jpath) {
    (void)thiz;
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    char buf[2048];
    int ret = cut_probe(path, buf, sizeof(buf));
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    if (ret < 0) return NULL;
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT jlongArray JNICALL
Java_com_vibe_videocutter_core_NativeCutter_keyframes(JNIEnv *env, jobject thiz, jstring jpath) {
    (void)thiz;
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    int64_t *kf = NULL;
    int n = 0;
    int ret = cut_keyframes(path, &kf, &n);
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    if (ret < 0) { free(kf); return NULL; }
    jlongArray arr = (*env)->NewLongArray(env, n);
    if (arr && n > 0) (*env)->SetLongArrayRegion(env, arr, 0, n, (const jlong *)kf);
    free(kf);
    return arr;
}

typedef struct {
    JNIEnv *env;
    jobject listener;
    jmethodID method;
} CbCtx;

static void progress_cb(void *user, int seg, double f) {
    CbCtx *c = (CbCtx *)user;
    if (!c->listener || !c->method) return;
    (*c->env)->CallVoidMethod(c->env, c->listener, c->method, (jint)seg, (jfloat)f);
    if ((*c->env)->ExceptionCheck(c->env)) (*c->env)->ExceptionClear(c->env);
}

/* Mỗi đoạn i lấy từ jpaths[i]. Trả null nếu thành công, ngược lại là thông báo lỗi
 * ("CANCELLED" nếu bị hủy). */
JNIEXPORT jstring JNICALL
Java_com_vibe_videocutter_core_NativeCutter_export(JNIEnv *env, jobject thiz, jobjectArray jpaths,
                                                    jstring jout, jstring jmuxer,
                                                    jlongArray jstarts, jlongArray jends,
                                                    jboolean keep_audio, jobject listener) {
    (void)thiz;
    g_cancel = 0;
    jsize n = (*env)->GetArrayLength(env, jstarts);
    if (n <= 0 || n != (*env)->GetArrayLength(env, jends) || n != (*env)->GetArrayLength(env, jpaths))
        return (*env)->NewStringUTF(env, "Danh sách đoạn không hợp lệ");

    CutPart *parts = calloc((size_t)n, sizeof(CutPart));
    jstring *jstrs = calloc((size_t)n, sizeof(jstring));
    jlong *s = (*env)->GetLongArrayElements(env, jstarts, NULL);
    jlong *e = (*env)->GetLongArrayElements(env, jends, NULL);
    for (jsize i = 0; i < n; i++) {
        jstrs[i] = (jstring)(*env)->GetObjectArrayElement(env, jpaths, i);
        parts[i].path = (*env)->GetStringUTFChars(env, jstrs[i], NULL);
        parts[i].start_us = s[i];
        parts[i].end_us = e[i];
    }
    (*env)->ReleaseLongArrayElements(env, jstarts, s, JNI_ABORT);
    (*env)->ReleaseLongArrayElements(env, jends, e, JNI_ABORT);

    CbCtx ctx = {env, listener, NULL};
    if (listener) {
        jclass cls = (*env)->GetObjectClass(env, listener);
        ctx.method = (*env)->GetMethodID(env, cls, "onProgress", "(IF)V");
    }

    const char *out = (*env)->GetStringUTFChars(env, jout, NULL);
    const char *mux = (*env)->GetStringUTFChars(env, jmuxer, NULL);
    char err[512] = {0};
    int ret = cut_export_parts(parts, (int)n, out, mux, keep_audio ? 1 : 0, progress_cb, &ctx,
                               &g_cancel, err, sizeof(err));
    (*env)->ReleaseStringUTFChars(env, jout, out);
    (*env)->ReleaseStringUTFChars(env, jmuxer, mux);
    for (jsize i = 0; i < n; i++) {
        (*env)->ReleaseStringUTFChars(env, jstrs[i], parts[i].path);
        (*env)->DeleteLocalRef(env, jstrs[i]);
    }
    free(jstrs);
    free(parts);

    if (ret == 0) return NULL;
    if (ret == CUT_ERR_CANCELLED) return (*env)->NewStringUTF(env, "CANCELLED");
    if (!err[0]) strcpy(err, "Lỗi không xác định");
    __android_log_print(ANDROID_LOG_ERROR, TAG, "export lỗi %d: %s", ret, err);
    return (*env)->NewStringUTF(env, err);
}

JNIEXPORT void JNICALL
Java_com_vibe_videocutter_core_NativeCutter_cancel(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    g_cancel = 1;
}
