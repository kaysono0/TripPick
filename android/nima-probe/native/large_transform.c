/* Standalone exact Pillow thumbnail orchestration, LittleCMS color transform,
 * and EXIF mapping. The source RGBA bitmap is always read-only. */
#include "Imaging.h"
#include "lcms2.h"
#include <math.h>
#include <stdlib.h>
#include <stdint.h>
#include <time.h>
#include <string.h>
#include <pthread.h>
#include <stdatomic.h>

static _Thread_local double phase_ms[7];
static _Thread_local int experiment_mode;
int large_configure(int mode) {
    if (mode < 0 || mode > 6) return -1;
    experiment_mode = mode;
    return 0;
}
int large_resize_workers(void) { return experiment_mode >= 4 ? 4 : 1; }
int large_resize_balanced(void) { return experiment_mode == 5; }
struct color_chunk { Imaging image; cmsHTRANSFORM transform; int first_row; int last_row; atomic_int *next_row; };
static void *convert_chunk(void *data) {
    struct color_chunk *chunk = data;
    if (chunk->next_row) {
        for (;;) {
            int first = atomic_fetch_add_explicit(chunk->next_row, 32, memory_order_relaxed);
            if (first >= chunk->image->ysize) break;
            int last = first + 32;
            if (last > chunk->image->ysize) last = chunk->image->ysize;
            for (int y = first; y < last; y++)
                cmsDoTransform(chunk->transform, chunk->image->image[y], chunk->image->image[y], chunk->image->xsize);
        }
    } else for (int y = chunk->first_row; y < chunk->last_row; y++)
        cmsDoTransform(chunk->transform, chunk->image->image[y], chunk->image->image[y], chunk->image->xsize);
    return NULL;
}
static double monotonic_ms(void) {
    struct timespec value;
    clock_gettime(CLOCK_MONOTONIC, &value);
    return value.tv_sec * 1000.0 + value.tv_nsec / 1000000.0;
}
void large_last_timings(double out[7]) { memcpy(out, phase_ms, sizeof(phase_ms)); }
extern const char *large_error(void);
extern void large_reset_error(void);

static int aspect_round(double number, double aspect, int fixed, int choosing_width) {
    int low = (int)floor(number), high = (int)ceil(number);
    double a = choosing_width ? fabs(aspect - (double)low / fixed) : (low ? fabs(aspect - (double)fixed / low) : 0);
    double b = choosing_width ? fabs(aspect - (double)high / fixed) : (high ? fabs(aspect - (double)fixed / high) : 0);
    int result = a <= b ? low : high; /* Python min keeps floor on equal keys. */
    return result > 0 ? result : 1;
}
void large_dimensions(int width, int height, int orientation, int *out_width, int *out_height) {
    if (orientation >= 5 && orientation <= 8) { int t = width; width = height; height = t; }
    int w = width, h = height;
    if (width > 1024 || height > 1024) {
        double aspect = (double)width / height;
        w = h = 1024;
        if (1.0 >= aspect) w = aspect_round(1024.0 * aspect, aspect, 1024, 1);
        else h = aspect_round(1024.0 / aspect, aspect, 1024, 0);
    }
    *out_width = w; *out_height = h;
}

static Imaging resize_thumbnail(Imaging image, int width, int height, int orientation,
        double *reduce_ms, double *resample_ms) {
    int w, h;
    large_dimensions(width, height, orientation, &w, &h);
    if (w == image->xsize && h == image->ysize) return image;
    int original_width = image->xsize, original_height = image->ysize;
    int factor_x = (int)((double)original_width / w / 2.0);
    int factor_y = (int)((double)original_height / h / 2.0);
    if (factor_x < 1) factor_x = 1;
    if (factor_y < 1) factor_y = 1;
    if (factor_x > 1 || factor_y > 1) {
        int box[4] = {0, 0, original_width, original_height};
        double start = monotonic_ms();
        Imaging reduced = ImagingReduce(image, factor_x, factor_y, box);
        ImagingDelete(image); image = reduced;
        if (reduce_ms) *reduce_ms = monotonic_ms() - start;
        if (!image) return NULL;
    }
    double start = monotonic_ms();
    float box[4] = {0, 0, (float)((double)original_width / factor_x), (float)((double)original_height / factor_y)};
    Imaging resized;
    if ((int64_t)image->ysize > (int64_t)image->xsize * 100 && h < image->ysize) {
        float vertical_box[4] = {0, box[1], image->xsize, box[3]};
        Imaging vertical = ImagingResample(image, image->xsize, h, IMAGING_TRANSFORM_LANCZOS, vertical_box);
        ImagingDelete(image); image = vertical;
        if (!image) return NULL;
        float horizontal_box[4] = {box[0], 0, box[2], h};
        resized = ImagingResample(image, w, h, IMAGING_TRANSFORM_LANCZOS, horizontal_box);
    } else {
        resized = ImagingResample(image, w, h, IMAGING_TRANSFORM_LANCZOS, box);
    }
    ImagingDelete(image); image = resized;
    if (resample_ms) *resample_ms = monotonic_ms() - start;
    return image;
}

unsigned char *large_transform_rgba(const unsigned char *rgba, int width, int height, int stride,
        int orientation, const unsigned char *src_icc, int src_size, const unsigned char *dst_icc,
        int dst_size, int *out_width, int *out_height) {
    large_reset_error();
    memset(phase_ms, 0, sizeof(phase_ms));
    double total_start = monotonic_ms();
    double phase_start = total_start;
    int rotated = orientation >= 5 && orientation <= 8;
    Imaging image = ImagingNewDirty(IMAGING_MODE_RGB, rotated ? height : width, rotated ? width : height);
    if (!image) return NULL;
    if (experiment_mode && (orientation < 2 || orientation > 8)) {
        /* Only the RGB channels are consumed downstream; opaque alpha remains opaque. */
        for (int y = 0; y < height; y++) memcpy(image->image[y], rgba + (size_t)y * stride, (size_t)width * 4);
    } else for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
        int ox = x, oy = y;
        switch (orientation) {
            case 2: ox = width - 1 - x; break;
            case 3: ox = width - 1 - x; oy = height - 1 - y; break;
            case 4: oy = height - 1 - y; break;
            case 5: ox = y; oy = x; break;
            case 6: ox = height - 1 - y; oy = x; break;
            case 7: ox = height - 1 - y; oy = width - 1 - x; break;
            case 8: ox = y; oy = width - 1 - x; break;
        }
        const unsigned char *p = rgba + (size_t)y * stride + x * 4;
        unsigned char *q = (unsigned char *)image->image[oy] + ox * 4;
        q[0] = p[0]; q[1] = p[1]; q[2] = p[2]; q[3] = 255;
    }
    phase_ms[0] = monotonic_ms() - phase_start;
    int resize_first = experiment_mode == 6;
    if (resize_first) {
        image = resize_thumbnail(image, width, height, orientation, &phase_ms[3], &phase_ms[4]);
        if (!image) return NULL;
    }
    if (src_icc && src_size) {
        phase_start = monotonic_ms();
        cmsHPROFILE src = cmsOpenProfileFromMem(src_icc, src_size);
        /* Pillow passes createProfile("sRGB") directly to LCMS. Reopening serialized
         * ICC bytes quantizes XYZ/TRC tags and can change uint8 rounding. */
        (void)dst_icc; (void)dst_size;
        cmsHPROFILE dst = cmsCreate_sRGBProfile();
        int workers = experiment_mode == 2 ? 2 : experiment_mode >= 3 ? 4 : 1;
        cmsHTRANSFORM transforms[4] = {NULL, NULL, NULL, NULL};
        int valid = src && dst;
        for (int i = 0; i < workers && valid; i++) {
            transforms[i] = cmsCreateTransform(src, TYPE_RGBA_8, dst, TYPE_RGBA_8, INTENT_PERCEPTUAL, 0);
            if (!transforms[i]) valid = 0;
        }
        phase_ms[1] = monotonic_ms() - phase_start;
        const char *failure = valid ? NULL : "ICC profile or transform is invalid";
        if (valid) {
            phase_start = monotonic_ms();
            if (workers == 1) {
                for (int y = 0; y < image->ysize; y++) cmsDoTransform(transforms[0], image->image[y], image->image[y], image->xsize);
            } else {
                pthread_t threads[4];
                struct color_chunk chunks[4];
                atomic_int next_row;
                atomic_init(&next_row, 0);
                int started = 0;
                for (int i = 0; i < workers; i++) {
                    chunks[i] = (struct color_chunk){image, transforms[i], image->ysize * i / workers, image->ysize * (i + 1) / workers, experiment_mode == 5 ? &next_row : NULL};
                    if (pthread_create(&threads[i], NULL, convert_chunk, &chunks[i]) != 0) {
                        failure = "ICC worker thread creation failed";
                        break;
                    }
                    started++;
                }
                for (int i = 0; i < started; i++) if (pthread_join(threads[i], NULL) != 0)
                    failure = "ICC worker thread join failed";
            }
            phase_ms[2] = monotonic_ms() - phase_start;
        }
        for (int i = 0; i < workers; i++) if (transforms[i]) cmsDeleteTransform(transforms[i]);
        if (src) cmsCloseProfile(src);
        if (dst) cmsCloseProfile(dst);
        if (failure) { ImagingDelete(image); ImagingError_ValueError(failure); return NULL; }
    }
    int w, h;
    if (resize_first) {
        w = image->xsize; h = image->ysize;
    } else {
        image = resize_thumbnail(image, width, height, orientation, &phase_ms[3], &phase_ms[4]);
        if (!image) return NULL;
        w = image->xsize; h = image->ysize;
    }
    phase_start = monotonic_ms();
    unsigned char *out = malloc((size_t)w * h * 3);
    if (!out) { ImagingDelete(image); ImagingError_MemoryError(); return NULL; }
    for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
        unsigned char *p = (unsigned char *)image->image[y] + x * 4;
        unsigned char *q = out + ((size_t)y * w + x) * 3;
        q[0] = p[0]; q[1] = p[1]; q[2] = p[2];
    }
    ImagingDelete(image); *out_width = w; *out_height = h;
    phase_ms[5] = monotonic_ms() - phase_start;
    phase_ms[6] = monotonic_ms() - total_start;
    return out;
}
void large_free(void *ptr) { free(ptr); }
