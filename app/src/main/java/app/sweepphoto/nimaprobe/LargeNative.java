package app.sweepphoto.nimaprobe;

import android.graphics.Bitmap;

/**
 * JNI bindings for the frozen {@code liblargenative.so} built from the probe's native sources
 * (LittleCMS 2.19 + Pillow 12.3.0 resize-first transform). The class/package name is pinned to the
 * native symbol names; the Wrapper lives in the probe package intentionally so the verified
 * binary can be reused unchanged in D4. Rename when the native build moves into Gradle/CMake.
 */
public final class LargeNative {
    static {
        System.loadLibrary("largenative");
    }

    private LargeNative() {
    }

    /**
     * Transforms a software RGBA_8888 bitmap: optional EXIF rotation/copy, resize-first to max 1024,
     * ICC (source -> sRGB, LCMS creates the destination profile itself), and returns packed RGB8.
     */
    public static native byte[] transform(
            Bitmap source, int orientation, byte[] sourceIcc, byte[] srgbProfile);

    /** Same-thread snapshot of the most recent transform timings (7 doubles, milliseconds). */
    public static native double[] lastTimings();

    /**
     * Probe mode ids: 5 = balanced (ICC then resize), 6 = resize-first (validated D4 production
     * mode, ADR-0001); other values are probe diagnostics only.
     */
    public static native void configure(int mode);
}
