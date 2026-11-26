/* Keep the upstream coefficient generation and arithmetic kernels unmodified.
 * Only mode 4 replaces the whole-image H/V callbacks with joined row workers. */
#define ImagingResample PillowSerialResample
#include "pillow/Resample.c"
#undef ImagingResample
#include <pthread.h>
#include <stdatomic.h>

extern int large_resize_workers(void);
extern int large_resize_balanced(void);
static _Thread_local const char *parallel_failure;

struct resize_chunk {
    struct ImagingMemoryInstance output_view;
    Imaging input;
    int offset;
    int ksize;
    int *bounds;
    double *coefficients;
    int vertical;
};
static void *resample_chunk(void *data) {
    struct resize_chunk *chunk = data;
    if (chunk->vertical) _ImagingResampleVertical_8bpc(&chunk->output_view, chunk->input,
        chunk->offset, chunk->ksize, chunk->bounds, chunk->coefficients);
    else _ImagingResampleHorizontal_8bpc(&chunk->output_view, chunk->input,
        chunk->offset, chunk->ksize, chunk->bounds, chunk->coefficients);
    return NULL;
}
static void parallel_phase(Imaging output, Imaging input, int offset, int ksize,
        int *bounds, double *coefficients, int vertical) {
    if (parallel_failure) return;
    int workers = large_resize_workers();
    if (workers > output->ysize) workers = output->ysize;
    struct resize_chunk chunks[4];
    pthread_t threads[4];
    memset(chunks, 0, sizeof(chunks));
    int allocated = 0;
    for (int i = 0; i < workers; i++) {
        int first = output->ysize * i / workers;
        int last = output->ysize * (i + 1) / workers;
        chunks[i].output_view = *output;
        chunks[i].output_view.ysize = last - first;
        chunks[i].output_view.image = output->image + first;
        chunks[i].output_view.image32 = output->image32 + first;
        chunks[i].input = input;
        chunks[i].offset = vertical ? offset : offset + first;
        chunks[i].ksize = ksize;
        chunks[i].bounds = vertical ? bounds + first * 2 : bounds;
        chunks[i].vertical = vertical;
        size_t elements = (size_t)(vertical ? last - first : output->xsize) * ksize;
        chunks[i].coefficients = malloc(elements * sizeof(double));
        if (!chunks[i].coefficients) { parallel_failure = "Resize worker coefficient allocation failed"; break; }
        allocated++;
        /* Every worker normalizes its own copy; upstream overwrites prekk in place. */
        memcpy(chunks[i].coefficients, coefficients + (vertical ? (size_t)first * ksize : 0), elements * sizeof(double));
    }
    int started = 0;
    if (!parallel_failure) for (int i = 0; i < workers; i++) {
        if (pthread_create(&threads[i], NULL, resample_chunk, &chunks[i]) != 0) {
            parallel_failure = "Resize worker thread creation failed";
            break;
        }
        started++;
    }
    for (int i = 0; i < started; i++) if (pthread_join(threads[i], NULL) != 0)
        parallel_failure = "Resize worker thread join failed";
    for (int i = 0; i < allocated; i++) free(chunks[i].coefficients);
}
/* RGB3 arithmetic extracted from Pillow 12.3.0 Resample.c (PILLOW-LICENSE).
 * Normalization and per-pixel accumulation/clip order are unchanged. */
struct balanced_resize {
    Imaging output, input;
    int offset, ksize, vertical;
    int *bounds;
    const INT32 *coefficients;
    atomic_int next_row;
};
static void horizontal_rgb_rows(struct balanced_resize *job, int first, int last) {
    int ss0, ss1, ss2, xx, yy, x, xmin, xmax;
    for (yy = first; yy < last; yy++) {
        const UINT8 *restrict lineIn = (UINT8 *)job->input->image[yy + job->offset];
        UINT8 *restrict lineOut = (UINT8 *)job->output->image[yy];
        for (xx = 0; xx < job->output->xsize; xx++) {
            UINT32 v;
            xmin = job->bounds[xx * 2 + 0];
            xmax = job->bounds[xx * 2 + 1];
            const INT32 *k = &job->coefficients[xx * job->ksize];
            ss0 = ss1 = ss2 = 1 << (PRECISION_BITS - 1);
            for (x = 0; x < xmax; x++) {
                ss0 += lineIn[(x + xmin) * 4 + 0] * k[x];
                ss1 += lineIn[(x + xmin) * 4 + 1] * k[x];
                ss2 += lineIn[(x + xmin) * 4 + 2] * k[x];
            }
            v = MAKE_UINT32(clip8(ss0), clip8(ss1), clip8(ss2), 0);
            memcpy(lineOut + xx * sizeof(v), &v, sizeof(v));
        }
    }
}
static void vertical_rgb_rows(struct balanced_resize *job, int first, int last) {
    int ss0, ss1, ss2, xx, yy, y, ymin, ymax;
    for (yy = first; yy < last; yy++) {
        UINT8 *restrict lineOut = (UINT8 *)job->output->image[yy];
        const INT32 *k = &job->coefficients[yy * job->ksize];
        ymin = job->bounds[yy * 2 + 0];
        ymax = job->bounds[yy * 2 + 1];
        for (xx = 0; xx < job->output->xsize; xx++) {
            UINT32 v;
            ss0 = ss1 = ss2 = 1 << (PRECISION_BITS - 1);
            for (y = 0; y < ymax; y++) {
                ss0 += ((UINT8)job->input->image[y + ymin][xx * 4 + 0]) * k[y];
                ss1 += ((UINT8)job->input->image[y + ymin][xx * 4 + 1]) * k[y];
                ss2 += ((UINT8)job->input->image[y + ymin][xx * 4 + 2]) * k[y];
            }
            v = MAKE_UINT32(clip8(ss0), clip8(ss1), clip8(ss2), 0);
            memcpy(lineOut + xx * sizeof(v), &v, sizeof(v));
        }
    }
}
static void *balanced_resize_chunk(void *data) {
    struct balanced_resize *job = data;
    for (;;) {
        int first = atomic_fetch_add_explicit(&job->next_row, 16, memory_order_relaxed);
        if (first >= job->output->ysize) break;
        int last = first + 16;
        if (last > job->output->ysize) last = job->output->ysize;
        if (job->vertical) vertical_rgb_rows(job, first, last);
        else horizontal_rgb_rows(job, first, last);
    }
    return NULL;
}
static void balanced_phase(Imaging output, Imaging input, int offset, int ksize,
        int *bounds, double *coefficients, int vertical) {
    if (parallel_failure) return;
    normalize_coeffs_8bpc(vertical ? output->ysize : output->xsize, ksize, coefficients);
    struct balanced_resize job = { .output = output, .input = input, .offset = offset,
        .ksize = ksize, .vertical = vertical, .bounds = bounds, .coefficients = (INT32 *)coefficients };
    atomic_init(&job.next_row, 0);
    int workers = large_resize_workers();
    if (workers > output->ysize) workers = output->ysize;
    pthread_t threads[4];
    int started = 0;
    for (int i = 0; i < workers; i++) {
        if (pthread_create(&threads[i], NULL, balanced_resize_chunk, &job) != 0) {
            parallel_failure = "Balanced resize worker thread creation failed";
            break;
        }
        started++;
    }
    for (int i = 0; i < started; i++) if (pthread_join(threads[i], NULL) != 0)
        parallel_failure = "Balanced resize worker thread join failed";
}
static void parallel_horizontal(Imaging out, Imaging in, int offset, int ksize, int *bounds, double *kk) {
    if (large_resize_balanced()) balanced_phase(out, in, offset, ksize, bounds, kk, 0);
    else parallel_phase(out, in, offset, ksize, bounds, kk, 0);
}
static void parallel_vertical(Imaging out, Imaging in, int offset, int ksize, int *bounds, double *kk) {
    if (large_resize_balanced()) balanced_phase(out, in, offset, ksize, bounds, kk, 1);
    else parallel_phase(out, in, offset, ksize, bounds, kk, 1);
}
Imaging ImagingResample(Imaging input, int width, int height, int filter, float box[4]) {
    if (large_resize_workers() == 1) return PillowSerialResample(input, width, height, filter, box);
    if (input->mode != IMAGING_MODE_RGB || filter != IMAGING_TRANSFORM_LANCZOS)
        return ImagingError_ValueError("Parallel resize supports only the fixed RGB Lanczos contract");
    parallel_failure = NULL;
    Imaging output = ImagingResampleInner(input, width, height, &LANCZOS, box,
        parallel_horizontal, parallel_vertical);
    if (parallel_failure) {
        ImagingDelete(output);
        return ImagingError_ValueError(parallel_failure);
    }
    return output;
}
