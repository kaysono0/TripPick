# Fixed large preprocessing native probe

This is an experiment-only ARM64/API30 JNI library, not the product App.
`LargeNative.transform(Bitmap, orientation, srcIcc, dstIcc)` locks a software
RGBA_8888 bitmap for read access, makes a separate Pillow RGB work image, applies
EXIF 1–8, transforms embedded ICC to sRGB with LittleCMS 2.19, and calls the
unmodified Pillow 12.3.0 integer Reduce/Lanczos Resample implementation. It returns
packed RGB bytes with no row padding. The source bitmap is never modified.

The output size is calculated from the source dimensions and EXIF orientation,
using Pillow's aspect-error rounding, max edge 1024, no enlargement. It does not
read reference dimensions/pixels. The original full source Bitmap remains owned
by Java; the RGB work image and native resize intermediates are released before
return. This is shared decode, not zero-copy preprocessing.

The destination is `cmsCreate_sRGBProfile()`, matching the desktop's
`ImageCms.createProfile('sRGB')` in-memory profile exactly. Reopening the serialized
sRGB ICC quantizes profile tags and can change uint8 rounding. The existing
`dstIcc` argument is retained for the agreed Java interface; it is not used to
construct the transform. `srcIcc` is the actual original embedded profile; null
means assume existing RGB is sRGB. Rendering intent is perceptual, flags 0,
matching `profileToProfile` defaults. RGB mode uses `TYPE_RGBA_8` with a fourth
storage byte, matching Pillow's internal representation.

`pillow/` contains unchanged upstream source and headers; `shim/Python.h` only
provides declarations needed by the standalone core. `imaging_rgb.c` supplies a
minimal RGB allocator, copy, error and no-op section adapter. No Python runtime
is linked. No image-decoding implementation is included: Android owns decoding.
Transparent/wide precision/unusual formats have not been accepted by this probe.

Build from the repository root:

```sh
bash android/nima-probe/native/build.sh
```

The script uses the local NDK r27d and pinned LittleCMS archive, checks all compiled
LittleCMS sources/headers and vendored Pillow files against `dependencies.json`,
and produces `native/build/arm64-v8a/liblargenative.so` for APK packaging. Native
build outputs and downloaded dependencies are ignored. Source licenses are
`PILLOW-LICENSE`, `LCMS-LICENSE`, and `ARROW-APACHE-2.0-LICENSE` (Arrow C interface header); source URLs and hashes are in
`dependencies.json`. Compile flags disable floating-point contraction/fast math.

For diagnosis, the exact same transform core can be built as a macOS dylib and
run with `check_host.py` against the private frozen reference. These checks
isolate resampling/color/EXIF behavior and do not constitute Android validation.

Profiling adds `LargeNative.lastTimings(): double[7]`, a same-thread snapshot
immediately after `transform`. The entries are RGBA/EXIF work-image allocation
and copy, ICC profile/transform creation, ICC pixel conversion, integer Reduce,
Lanczos Resample, packed RGB allocation/copy plus image release, and native total,
all in milliseconds from `CLOCK_MONOTONIC`. Unused stages are zero. ICC resource
cleanup and small orchestration gaps are included in total, but not a separate
stage. Java/JNI array handling and Bitmap locking are outside native total and
remain visible in the caller's whole-transform measurement. Profiling does not
change filters, LCMS flags, or caching behavior.

Explicit CPU experiments use `LargeNative.configure(int)` on the same calling
thread before transforms. The standalone core default remains 0 (reference);
the Java probe entry adopts mode 5 after the P60 batch checks. Mode 1 uses row
`memcpy` for unrotated RGB input; other EXIF mappings stay unchanged. Modes 2 and
3 add respectively two or four ICC workers over disjoint row blocks. Each worker
owns an independent LittleCMS transform with the original intent/flags. Transform
creation, pthread creation/join, and resource release occur each call; there is
no thread pool or transform cache. A thread failure reports an error, with no
silent sequential fallback. The ICC pixel timing is elapsed wall time including
thread creation/join, not summed CPU time. These modes require opaque decoded
RGB fixtures and remain diagnostic alternatives to the adopted mode 5.
No GPL fast_float/threaded plugins or changed floating-point flags are included.

Mode 4 (`parallel4-resize`) adds four joined resize workers per H/V phase to mode
3. `resample_parallel.c` includes the unchanged upstream source, renames its
serial entry, and calls the original `ImagingResampleInner` with row-partitioned
callbacks. Each callback invokes the original 8-bit RGB kernel on an output row
view. Horizontal workers get independent full coefficient copies; vertical
workers get independent coefficient slices and corresponding bounds slices.
This prevents races because upstream coefficient normalization writes in place.
The phase joins before the next phase reads intermediate pixels. Thread and
allocation failures discard the output and report failure. Mode 0–3 still call
the original serial entry. All thread creation/join and coefficient copies count
in the Lanczos wall timing. No thread pool, filter arithmetic changes, vendor
patch, or new dependency is introduced.

Mode 5 (`balanced`) keeps four independent ICC transforms but assigns work with
a C11 atomic row cursor (32 rows per claim). Resize phases normalize the original
Pillow coefficients once on the calling thread, then publish those coefficients
read-only to four workers taking 16 output rows per claim. RGB3 row kernels are
extracted from the Pillow 12.3.0 horizontal/vertical branches in the included
source: integer accumulation, coefficient order, rounding and `clip8` remain
identical. This removes per-worker coefficient copies and adapts work distribution
to heterogeneous CPU speeds. Atomics only assign disjoint rows; workers do not
share a mutable LCMS transform. Each phase joins before its buffers are read or
freed. Modes 0–4 retain their earlier scheduling and arithmetic. Mode 5 is an
explicit experiment and does not select affinity, modify global CPU settings,
cache transforms, or add a thread pool. Same pixel/ranking/performance gates apply.
