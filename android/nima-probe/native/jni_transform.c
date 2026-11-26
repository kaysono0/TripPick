#include <jni.h>
#include <android/bitmap.h>
#include <stdlib.h>
extern unsigned char *large_transform_rgba(const unsigned char *, int, int, int, int,
    const unsigned char *, int, const unsigned char *, int, int *, int *);
extern const char *large_error(void);
static void fail(JNIEnv *env, const char *message) {
    jclass cls = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (cls) (*env)->ThrowNew(env, cls, message);
}
JNIEXPORT jbyteArray JNICALL Java_app_sweepphoto_nimaprobe_LargeNative_transform(
        JNIEnv *env, jclass cls, jobject bitmap, jint orientation, jbyteArray src_icc, jbyteArray dst_icc) {
    (void)cls;
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        fail(env, "large requires a software RGBA_8888 bitmap"); return NULL;
    }
    int src_size = src_icc ? (*env)->GetArrayLength(env, src_icc) : 0;
    int dst_size = dst_icc ? (*env)->GetArrayLength(env, dst_icc) : 0;
    if (src_size && !dst_size) { fail(env, "Destination ICC profile is missing"); return NULL; }
    jbyte *src = src_size ? (*env)->GetByteArrayElements(env, src_icc, NULL) : NULL;
    if (src_size && !src) return NULL;
    jbyte *dst = dst_size ? (*env)->GetByteArrayElements(env, dst_icc, NULL) : NULL;
    if (dst_size && !dst) { if (src) (*env)->ReleaseByteArrayElements(env, src_icc, src, JNI_ABORT); return NULL; }
    void *pixels = NULL;
    unsigned char *output = NULL;
    int width = 0, height = 0;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) == ANDROID_BITMAP_RESULT_SUCCESS) {
        output = large_transform_rgba(pixels, info.width, info.height, info.stride, orientation,
            (unsigned char *)src, src_size, (unsigned char *)dst, dst_size, &width, &height);
        AndroidBitmap_unlockPixels(env, bitmap);
    }
    if (src) (*env)->ReleaseByteArrayElements(env, src_icc, src, JNI_ABORT);
    if (dst) (*env)->ReleaseByteArrayElements(env, dst_icc, dst, JNI_ABORT);
    if (!output) { fail(env, large_error()); return NULL; }
    jsize size = width * height * 3; /* thumbnail output is bounded to 1024 per edge */
    jbyteArray result = (*env)->NewByteArray(env, size);
    if (result) (*env)->SetByteArrayRegion(env, result, 0, size, (jbyte *)output);
    free(output);
    return result;
}

/* Same-thread snapshot of the most recent transform; all values in milliseconds. */
extern void large_last_timings(double out[7]);
JNIEXPORT jdoubleArray JNICALL Java_app_sweepphoto_nimaprobe_LargeNative_lastTimings(
        JNIEnv *env, jclass cls) {
    (void)cls;
    double times[7];
    large_last_timings(times);
    jdoubleArray result = (*env)->NewDoubleArray(env, 7);
    if (result) (*env)->SetDoubleArrayRegion(env, result, 0, 7, times);
    return result;
}

/* Explicit experiment selection on the transform's calling thread; default 0. */
extern int large_configure(int mode);
JNIEXPORT void JNICALL Java_app_sweepphoto_nimaprobe_LargeNative_configure(
        JNIEnv *env, jclass cls, jint mode) {
    (void)cls;
    if (large_configure(mode) != 0) fail(env, "Unknown native large experiment mode");
}
