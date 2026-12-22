package org.ninelym.animation

/**
 * JNI functions of `libcubism-jni.so` (app/src/main/cpp/cubism_jni.cpp), a thin layer over Purism
 * Core — the MIT-licensed reimplementation of the Live2D Cubism Core bundled with the app
 * (app/src/main/cpp/third_party/purism-core). No Live2D Inc. code is involved.
 *
 * Use [CubismCoreModel] rather than these functions. Handles come from [loadModel] and must be
 * freed with [release]; per-drawable data is packed drawable after drawable, two floats per vertex.
 */
object CubismJni {
    /** Name of the JNI library (`libcubism-jni.so`). */
    const val LIBRARY = "cubism-jni"

    @Volatile
    private var loaded = false

    /**
     * Loads the library through [org.ninelym.native.NativeLibraryLoader.requireLibrary].
     * @throws IllegalStateException naming the library when it cannot be loaded
     */
    fun ensureLoaded() {
        if (loaded) return
        org.ninelym.native.NativeLibraryLoader.requireLibrary(LIBRARY)
        loaded = true
    }

    /** Marks the library as loaded by other means (host tests load it with System.load). */
    fun markLoaded() {
        loaded = true
    }

    /** Version string of the core, e.g. `1.1.0 (togai-vendored-1.1.0)`. */
    @JvmStatic external fun coreVersion(): String

    /** Newest `.moc3` format version the core reads (csmMocVersion numbering). */
    @JvmStatic external fun latestMocVersion(): Int

    /**
     * Validates [moc] and creates a model from it; returns its handle.
     * @throws IllegalArgumentException saying why the file is unusable
     */
    @JvmStatic external fun loadModel(moc: ByteArray): Long

    /** Frees the model [handle]. */
    @JvmStatic external fun release(handle: Long)

    /** Format version of the model's `.moc3` file. */
    @JvmStatic external fun mocVersion(handle: Long): Int

    /** The core's last error for the model, or null. */
    @JvmStatic external fun lastError(handle: Long): String?

    /** Canvas: width and height in pixels, origin x and y in pixels, pixels per model unit. */
    @JvmStatic external fun canvasInfo(handle: Long): FloatArray

    /** Parameter ids. */
    @JvmStatic external fun parameterIds(handle: Long): Array<String>

    /** Parameter types (0 normal, 1 blend shape). */
    @JvmStatic external fun parameterTypes(handle: Long): IntArray

    /** Fills [min], [max] and [def] with the parameters' ranges and defaults. */
    @JvmStatic external fun parameterRanges(handle: Long, min: FloatArray, max: FloatArray, def: FloatArray)

    /** Copies the parameter values into [out]. */
    @JvmStatic external fun getParameterValues(handle: Long, out: FloatArray)

    /** Sets the parameter values from [values]. */
    @JvmStatic external fun setParameterValues(handle: Long, values: FloatArray)

    /** Part ids. */
    @JvmStatic external fun partIds(handle: Long): Array<String>

    /** Parent part index of each part (-1 for none). */
    @JvmStatic external fun partParents(handle: Long): IntArray

    /** Copies the part opacities into [out]. */
    @JvmStatic external fun getPartOpacities(handle: Long, out: FloatArray)

    /** Sets the part opacities from [values]. */
    @JvmStatic external fun setPartOpacities(handle: Long, values: FloatArray)

    /** Deforms the model for the current parameter values and part opacities. */
    @JvmStatic external fun update(handle: Long)

    /** Clears the drawables' "did change" flags. */
    @JvmStatic external fun resetDynamicFlags(handle: Long)

    /** Drawable ids. */
    @JvmStatic external fun drawableIds(handle: Long): Array<String>

    /** Constant flags of each drawable (blend bits, double-sided, inverted mask). */
    @JvmStatic external fun drawableConstantFlags(handle: Long): ByteArray

    /** Texture index of each drawable. */
    @JvmStatic external fun drawableTextureIndices(handle: Long): IntArray

    /** Blend mode of each drawable: color blend in bits 0-7, alpha blend in bits 8-15. */
    @JvmStatic external fun drawableBlendModes(handle: Long): IntArray

    /** Vertex count of each drawable. */
    @JvmStatic external fun drawableVertexCounts(handle: Long): IntArray

    /** Parent part index of each drawable. */
    @JvmStatic external fun drawableParentParts(handle: Long): IntArray

    /** Copies every drawable's UVs, packed, into [out]. */
    @JvmStatic external fun drawableUvs(handle: Long, out: FloatArray)

    /** Triangle indices of [drawable]. */
    @JvmStatic external fun drawableIndices(handle: Long, drawable: Int): ShortArray

    /** Mask drawable indices of each drawable. */
    @JvmStatic external fun drawableMasks(handle: Long): Array<IntArray>

    /** Number of offscreen groups (Cubism 5.3 feature; 0 for older models). */
    @JvmStatic external fun offscreenCount(handle: Long): Int

    /** Offscreen group of each part (-1 for none; all -1 for models without offscreens). */
    @JvmStatic external fun partOffscreenIndices(handle: Long): IntArray

    /** Blend mode of each offscreen group: color blend in bits 0-7, alpha blend in bits 8-15. */
    @JvmStatic external fun offscreenBlendModes(handle: Long): IntArray

    /** Part that owns each offscreen group (its contents are that part's drawables and child parts). */
    @JvmStatic external fun offscreenOwnerParts(handle: Long): IntArray

    /** Constant flags of each offscreen group (inverted mask bit as for drawables). */
    @JvmStatic external fun offscreenConstantFlags(handle: Long): ByteArray

    /** Mask drawable indices of each offscreen group (empty when unmasked). */
    @JvmStatic external fun offscreenMasks(handle: Long): Array<IntArray>

    /**
     * Copies the offscreen groups' per-frame data: opacity (already including the owner part's
     * opacity), render order (same numbering as the drawables' render orders) and RGBA
     * multiply/screen colors.
     */
    @JvmStatic external fun readOffscreens(
        handle: Long,
        opacities: FloatArray,
        renderOrders: IntArray,
        multiplyColors: FloatArray,
        screenColors: FloatArray
    )

    /** Copies the drawables' per-frame data; colors are RGBA quadruples. */
    @JvmStatic external fun readDrawables(
        handle: Long,
        dynamicFlags: ByteArray,
        opacities: FloatArray,
        drawOrders: IntArray,
        renderOrders: IntArray,
        multiplyColors: FloatArray,
        screenColors: FloatArray
    )

    /** Copies every drawable's deformed vertex positions, packed, into [out]. */
    @JvmStatic external fun readVertexPositions(handle: Long, out: FloatArray)
}
