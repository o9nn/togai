package org.ninelym.animation

import java.io.Closeable

/** The model's canvas as the `.moc3` file defines it. */
data class CanvasInfo(
    /** Canvas width, pixels. */
    val widthPixels: Float,
    /** Canvas height, pixels. */
    val heightPixels: Float,
    /** Model origin x from the canvas's left edge, pixels. */
    val originXPixels: Float,
    /** Model origin y from the canvas's top edge, pixels. */
    val originYPixels: Float,
    /** Pixels per model-space unit. */
    val pixelsPerUnit: Float
) {
    /** Left edge in model space. */
    val left: Float get() = -originXPixels / pixelsPerUnit
    /** Right edge in model space. */
    val right: Float get() = (widthPixels - originXPixels) / pixelsPerUnit
    /** Top edge in model space (y points up). */
    val top: Float get() = originYPixels / pixelsPerUnit
    /** Bottom edge in model space. */
    val bottom: Float get() = -(heightPixels - originYPixels) / pixelsPerUnit
    /** Width in model units. */
    val width: Float get() = widthPixels / pixelsPerUnit
    /** Height in model units. */
    val height: Float get() = heightPixels / pixelsPerUnit
}

/**
 * A Live2D model loaded by Purism Core through `libcubism-jni.so`.
 *
 * [state] holds the parameter values and part opacities the animation writes; [update] copies them
 * into the native model, deforms it and reads back the drawables' per-frame data into the arrays
 * below (vertex positions packed per drawable at [vertexOffsets], two floats per vertex).
 * Single-threaded: use one model from one thread (the GL thread). [close] frees it.
 */
class CubismCoreModel private constructor(private var handle: Long) : Closeable {

    /** Format version of the `.moc3` file (csmMocVersion numbering, 1 = 3.0 … 6 = 5.3). */
    val mocVersion: Int = CubismJni.mocVersion(handle)

    /** The canvas. */
    val canvas: CanvasInfo = CubismJni.canvasInfo(handle).let { CanvasInfo(it[0], it[1], it[2], it[3], it[4]) }

    /** Parameter values and part opacities (see the class description). */
    val state: ModelState

    /** Parent part of each part (-1 for none). */
    val partParents: IntArray = CubismJni.partParents(handle)

    /** Drawable ids. */
    val drawableIds: List<String> = CubismJni.drawableIds(handle).toList()

    /** Number of drawables. */
    val drawableCount: Int get() = drawableIds.size

    /** Constant flags of each drawable ([FLAG_BLEND_ADDITIVE] …). */
    val constantFlags: ByteArray = CubismJni.drawableConstantFlags(handle)

    /** Texture index of each drawable. */
    val textureIndices: IntArray = CubismJni.drawableTextureIndices(handle)

    /** Blend mode of each drawable (color blend in bits 0-7, alpha blend in bits 8-15). */
    val blendModes: IntArray = CubismJni.drawableBlendModes(handle)

    /** Vertex count of each drawable. */
    val vertexCounts: IntArray = CubismJni.drawableVertexCounts(handle)

    /** First vertex of each drawable in the packed arrays. */
    val vertexOffsets: IntArray = IntArray(vertexCounts.size).also { offsets ->
        var total = 0
        vertexCounts.forEachIndexed { i, c -> offsets[i] = total; total += c }
    }

    /** Total number of vertices. */
    val totalVertices: Int = vertexCounts.sum()

    /** UVs of every drawable, packed (texture space, v pointing up). */
    val uvs: FloatArray = FloatArray(totalVertices * 2).also { CubismJni.drawableUvs(handle, it) }

    /** Triangle indices of each drawable. */
    val indices: List<ShortArray> = List(drawableIds.size) { CubismJni.drawableIndices(handle, it) }

    /** Mask drawables of each drawable (empty when unmasked). */
    val masks: List<IntArray> = CubismJni.drawableMasks(handle).toList()

    /** Parent part of each drawable. */
    val drawableParentParts: IntArray = CubismJni.drawableParentParts(handle)

    /**
     * Number of offscreen groups (Cubism 5.3; 0 for older models). The renderer draws each group's
     * contents into a texture and composites it with the group's blend mode, opacity, colors and
     * masks.
     */
    val offscreenCount: Int = CubismJni.offscreenCount(handle)

    /** Offscreen group of each part (-1 for none). */
    val partOffscreenIndices: IntArray = CubismJni.partOffscreenIndices(handle)

    /** Blend mode of each offscreen group (color blend in bits 0-7, alpha blend in bits 8-15). */
    val offscreenBlendModes: IntArray = CubismJni.offscreenBlendModes(handle)

    /** Part owning each offscreen group. */
    val offscreenOwnerParts: IntArray = CubismJni.offscreenOwnerParts(handle)

    /** Constant flags of each offscreen group ([FLAG_INVERTED_MASK]). */
    val offscreenConstantFlags: ByteArray = CubismJni.offscreenConstantFlags(handle)

    /** Mask drawables of each offscreen group (empty when unmasked). */
    val offscreenMasks: List<IntArray> = CubismJni.offscreenMasks(handle).toList()

    /** Which drawable goes into which offscreen group, and the per-frame drawing sequence. */
    val renderPlan: CubismRenderPlan =
        CubismRenderPlan(partParents, partOffscreenIndices, offscreenOwnerParts, drawableParentParts)

    /** Opacity of each offscreen group after the last [update] (includes its owner part's opacity). */
    val offscreenOpacities = FloatArray(offscreenCount)

    /** Render order of each offscreen group after the last [update] (same numbering as [renderOrders]). */
    val offscreenRenderOrders = IntArray(offscreenCount)

    /** Multiply color (RGBA) of each offscreen group after the last [update]. */
    val offscreenMultiplyColors = FloatArray(offscreenCount * 4)

    /** Screen color (RGBA) of each offscreen group after the last [update]. */
    val offscreenScreenColors = FloatArray(offscreenCount * 4)

    /** Dynamic flags of each drawable after the last [update] ([FLAG_IS_VISIBLE] …). */
    val dynamicFlags = ByteArray(drawableIds.size)

    /** Opacity of each drawable after the last [update]. */
    val opacities = FloatArray(drawableIds.size)

    /** Draw order of each drawable after the last [update]. */
    val drawOrders = IntArray(drawableIds.size)

    /** Render order of each drawable after the last [update] (ascending = back to front). */
    val renderOrders = IntArray(drawableIds.size)

    /** Multiply color (RGBA) of each drawable after the last [update]. */
    val multiplyColors = FloatArray(drawableIds.size * 4)

    /** Screen color (RGBA) of each drawable after the last [update]. */
    val screenColors = FloatArray(drawableIds.size * 4)

    /** Deformed vertex positions of every drawable after the last [update], packed, model space. */
    val vertexPositions = FloatArray(totalVertices * 2)

    init {
        val ids = CubismJni.parameterIds(handle).toList()
        val min = FloatArray(ids.size)
        val max = FloatArray(ids.size)
        val def = FloatArray(ids.size)
        CubismJni.parameterRanges(handle, min, max, def)
        state = ModelState(ids, min, max, def, CubismJni.partIds(handle).toList())
        CubismJni.getPartOpacities(handle, state.partOpacities)
        readFrame()
    }

    /** Index of drawable [id], or -1. */
    fun drawableIndex(id: String): Int = drawableIds.indexOf(id)

    /**
     * Copies [state] into the native model, deforms it and reads back the drawables' per-frame
     * data; then clears the native "did change" flags (they stay readable in [dynamicFlags]).
     */
    fun update() {
        check(handle != 0L) { "Live2D model is closed" }
        CubismJni.setParameterValues(handle, state.values)
        CubismJni.setPartOpacities(handle, state.partOpacities)
        CubismJni.update(handle)
        readFrame()
        CubismJni.resetDynamicFlags(handle)
    }

    private fun readFrame() {
        CubismJni.readDrawables(handle, dynamicFlags, opacities, drawOrders, renderOrders, multiplyColors, screenColors)
        CubismJni.readVertexPositions(handle, vertexPositions)
        if (offscreenCount > 0) {
            CubismJni.readOffscreens(handle, offscreenOpacities, offscreenRenderOrders, offscreenMultiplyColors, offscreenScreenColors)
        }
    }

    /** True when drawable [index] was visible after the last [update]. */
    fun isVisible(index: Int): Boolean = dynamicFlags[index].toInt() and FLAG_IS_VISIBLE != 0

    /** True when model-space point ([x], [y]) lies within drawable [index]'s current vertex bounds. */
    fun hitTest(index: Int, x: Float, y: Float): Boolean =
        index >= 0 && HitTesting.contains(vertexPositions, vertexOffsets[index], vertexCounts[index], x, y)

    /** Frees the native model. */
    override fun close() {
        if (handle != 0L) {
            CubismJni.release(handle)
            handle = 0L
        }
    }

    companion object {
        /** Constant flag: additive blending (pre-5.3 models). */
        const val FLAG_BLEND_ADDITIVE = 1
        /** Constant flag: multiplicative blending (pre-5.3 models). */
        const val FLAG_BLEND_MULTIPLICATIVE = 2
        /** Constant flag: draw both faces (no culling). */
        const val FLAG_DOUBLE_SIDED = 4
        /** Constant flag: the clipping mask is inverted. */
        const val FLAG_INVERTED_MASK = 8
        /** Dynamic flag: visible. */
        const val FLAG_IS_VISIBLE = 1

        /** Color blend: normal. */
        const val BLEND_NORMAL = 0
        /** Color blend: additive (compatibility mode of pre-5.3 models). */
        const val BLEND_ADD_COMPATIBLE = 1
        /** Color blend: multiplicative (compatibility mode of pre-5.3 models). */
        const val BLEND_MULTIPLY_COMPATIBLE = 2
        /** Color blend: additive. */
        const val BLEND_ADD = 3
        /** Color blend: multiply. */
        const val BLEND_MULTIPLY = 6
        // The other color and alpha blend modes are listed in CubismBlend.

        /**
         * Loads a model from the bytes of a `.moc3` file.
         * @throws IllegalStateException when `libcubism-jni.so` cannot be loaded
         * @throws IllegalArgumentException when the file is not a usable `.moc3` file
         */
        fun load(moc: ByteArray): CubismCoreModel {
            CubismJni.ensureLoaded()
            return CubismCoreModel(CubismJni.loadModel(moc))
        }

        /**
         * Checks that [moc] is a `.moc3` file the core can load (by loading and freeing it).
         * @throws IllegalArgumentException saying why it can't
         */
        fun validate(moc: ByteArray) {
            load(moc).close()
        }
    }
}
