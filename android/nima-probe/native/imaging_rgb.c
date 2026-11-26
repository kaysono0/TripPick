/* RGB-only allocation/error/section adapter for unmodified Pillow algorithms. */
#include "Imaging.h"
#include <stdlib.h>
#include <string.h>

static _Thread_local const char *last_error;
const char *large_error(void) { return last_error ? last_error : "Native image transform failed"; }
void large_reset_error(void) { last_error = NULL; }
void *ImagingError_MemoryError(void) { last_error = "Native allocation failed"; return NULL; }
void *ImagingError_ModeError(void) { last_error = "Native image mode unsupported"; return NULL; }
void *ImagingError_ValueError(const char *message) { last_error = message; return NULL; }
void ImagingSectionEnter(ImagingSectionCookie *cookie) { *cookie = NULL; }
void ImagingSectionLeave(ImagingSectionCookie *cookie) { (void)cookie; }
Imaging ImagingNewDirty(ModeID mode, int width, int height) {
    if (mode != IMAGING_MODE_RGB || width <= 0 || height <= 0) return ImagingError_ModeError();
    Imaging im = calloc(1, sizeof(*im));
    if (!im) return ImagingError_MemoryError();
    im->mode = mode; im->type = IMAGING_TYPE_UINT8; im->bands = 3;
    im->xsize = width; im->ysize = height; im->pixelsize = 4; im->linesize = width * 4;
    im->block = malloc((size_t)im->linesize * height);
    im->image = malloc(sizeof(char *) * height);
    if (!im->block || !im->image) { free(im->block); free(im->image); free(im); return ImagingError_MemoryError(); }
    for (int y = 0; y < height; y++) im->image[y] = im->block + (size_t)y * im->linesize;
    im->image32 = (INT32 **)im->image;
    return im;
}
void ImagingDelete(Imaging im) { if (im) { free(im->image); free(im->block); free(im); } }
Imaging ImagingCopy(Imaging source) {
    Imaging out = ImagingNewDirty(source->mode, source->xsize, source->ysize);
    if (out) memcpy(out->block, source->block, (size_t)source->linesize * source->ysize);
    return out;
}
