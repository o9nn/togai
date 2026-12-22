package org.ninelym.animation

import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * A plain-Kotlin (no GL) reference renderer of one Live2D frame, used to check [CubismRenderer]'s
 * GPU output pixel by pixel. It is written from the rules the renderer must follow, not from its GL
 * code path:
 *
 * - **Projection**: the canvas is fitted into the image, centred, keeping its aspect ratio
 *   (`window = (model − canvas centre) × scale + size / 2`, `scale = min(w / canvas width,
 *   h / canvas height)`, window y up as in GL).
 * - **Rasterization**: triangles are sampled at pixel centres (no multisampling) with a top-left
 *   style tie rule so shared edges are drawn once; UVs are interpolated linearly (affine, w = 1).
 * - **Textures**: sampled bilinearly (GL_LINEAR, clamp to edge) from premultiplied 8-bit texels;
 *   texture coordinate t = 1 − v, row 0 being the image's top row (how Android bitmaps upload).
 * - **Order and culling**: drawables in ascending render order; invisible ones, those with opacity
 *   ≤ 0.001 and those without triangles are skipped. Unless [CubismCoreModel.FLAG_DOUBLE_SIDED],
 *   only front faces are drawn — counter-clockwise in model space (y up), the renderer's GL_CCW.
 * - **Color**: texel × multiply color, then screened (`rgb + screen·a − rgb·screen`), × opacity
 *   (× the model's opacity); clipped drawables are multiplied by the mask coverage at the pixel
 *   (or 1 − coverage when [CubismCoreModel.FLAG_INVERTED_MASK]). Mask coverage is the texel alphas
 *   of the mask drawables composited "over" one another (both faces, whatever their opacity or
 *   visibility).
 * - **Blending**: premultiplied source over; the pre-5.3 additive and multiplicative modes keep the
 *   backdrop's alpha; every other Cubism 5.3 mode uses [CubismBlend.composite]. The target is
 *   rounded to 8 bits per channel after every drawable, as a GL RGBA8 framebuffer is.
 *
 * Offscreen groups (Cubism 5.3) are not modelled: [Frame.of] rejects models that have them.
 */
class CubismReferenceRasterizer {

    /**
     * A texture: [width] × [height] straight-alpha ARGB pixels ([android.graphics.Color] packing),
     * row 0 at the top.
     */
    class Texture(
        /** Width, pixels. */
        val width: Int,
        /** Height, pixels. */
        val height: Int,
        /** Straight (non-premultiplied) ARGB pixels, row by row from the top. */
        val argb: IntArray
    ) {
        init {
            require(width > 0 && height > 0 && argb.size == width * height) { "Texture size does not match its pixels" }
        }

        /** Premultiplied RGBA bytes (0-255), rounded as Android premultiplies bitmaps. */
        internal val premultiplied: IntArray = IntArray(argb.size * 4).also { out ->
            for (i in argb.indices) {
                val c = argb[i]
                val a = (c ushr 24) and 0xff
                out[i * 4] = premultiply((c shr 16) and 0xff, a)
                out[i * 4 + 1] = premultiply((c shr 8) and 0xff, a)
                out[i * 4 + 2] = premultiply(c and 0xff, a)
                out[i * 4 + 3] = a
            }
        }

        /** This texture upside down (row 0 becomes the last row): a vertical flip of the image. */
        fun flippedVertically(): Texture =
            Texture(width, height, IntArray(argb.size) { argb[(height - 1 - it / width) * width + it % width] })

        /** This texture mirrored left to right. */
        fun flippedHorizontally(): Texture =
            Texture(width, height, IntArray(argb.size) { argb[(it / width) * width + (width - 1 - it % width)] })

        /** Bilinear (GL_LINEAR, clamped) premultiplied sample at ([s], [t]) into [out] (0-1 RGBA). */
        internal fun sample(s: Float, t: Float, out: FloatArray) {
            val x = s * width - 0.5f
            val y = t * height - 0.5f
            val x0 = floor(x).toInt()
            val y0 = floor(y).toInt()
            val fx = x - x0
            val fy = y - y0
            val xa = x0.coerceIn(0, width - 1)
            val xb = (x0 + 1).coerceIn(0, width - 1)
            val ya = y0.coerceIn(0, height - 1)
            val yb = (y0 + 1).coerceIn(0, height - 1)
            val p = premultiplied
            for (c in 0..3) {
                val top = p[(ya * width + xa) * 4 + c] * (1 - fx) + p[(ya * width + xb) * 4 + c] * fx
                val bottom = p[(yb * width + xa) * 4 + c] * (1 - fx) + p[(yb * width + xb) * 4 + c] * fx
                out[c] = (top * (1 - fy) + bottom * fy) / 255f
            }
        }
    }

    /** One drawable's data for a frame. */
    class Mesh(
        /** Deformed vertex positions, model space (x, y pairs, y up). */
        val positions: FloatArray,
        /** UVs (u, v pairs, v up), one pair per vertex. */
        val uvs: FloatArray,
        /** Triangle vertex indices. */
        val indices: IntArray,
        /** Texture index. */
        val texture: Int = 0,
        /** Opacity, 0-1. */
        val opacity: Float = 1f,
        /** Render order (ascending = back to front). */
        val renderOrder: Int = 0,
        /** Indices (into [Frame.meshes]) of the drawables clipping this one; empty when unclipped. */
        val masks: IntArray = IntArray(0),
        /** Constant flags ([CubismCoreModel.FLAG_DOUBLE_SIDED], [CubismCoreModel.FLAG_INVERTED_MASK] …). */
        val flags: Int = 0,
        /** Blend mode (color blend in bits 0-7, alpha blend in bits 8-15). */
        val blendMode: Int = 0,
        /** Multiply color, RGB 0-1. */
        val multiply: FloatArray = floatArrayOf(1f, 1f, 1f),
        /** Screen color, RGB 0-1. */
        val screen: FloatArray = floatArrayOf(0f, 0f, 0f),
        /** Whether the drawable is visible this frame. */
        val visible: Boolean = true
    )

    /** Everything drawn in one frame: the [canvas], the [meshes] and the model's [opacity]. */
    class Frame(
        /** The model's canvas (what is fitted into the image). */
        val canvas: CanvasInfo,
        /** The drawables, in drawable index order. */
        val meshes: List<Mesh>,
        /** The model's opacity (multiplies every drawable's). */
        val opacity: Float = 1f
    ) {
        /** This frame with every clipping mask removed (to show what the masks change). */
        fun withoutMasks(): Frame = map { Mesh(it.positions, it.uvs, it.indices, it.texture, it.opacity, it.renderOrder, IntArray(0),
            it.flags, it.blendMode, it.multiply, it.screen, it.visible) }

        /** This frame with every clipping mask inverted (clipped drawables show only outside their masks). */
        fun withInvertedMasks(): Frame = map { Mesh(it.positions, it.uvs, it.indices, it.texture, it.opacity, it.renderOrder, it.masks,
            it.flags xor CubismCoreModel.FLAG_INVERTED_MASK, it.blendMode, it.multiply, it.screen, it.visible) }

        private fun map(transform: (Mesh) -> Mesh) = Frame(canvas, meshes.map(transform), opacity)

        companion object {
            /**
             * The current frame of [core] (after its last update) with [opacity] as the model opacity.
             * @throws IllegalArgumentException when the model has offscreen groups (not modelled)
             */
            fun of(core: CubismCoreModel, opacity: Float = core.state.opacity): Frame {
                require(core.offscreenCount == 0) { "The reference rasterizer does not draw offscreen groups" }
                val meshes = List(core.drawableCount) { i ->
                    val first = core.vertexOffsets[i] * 2
                    val n = core.vertexCounts[i] * 2
                    Mesh(
                        positions = core.vertexPositions.copyOfRange(first, first + n),
                        uvs = core.uvs.copyOfRange(first, first + n),
                        indices = IntArray(core.indices[i].size) { core.indices[i][it].toInt() and 0xffff },
                        texture = core.textureIndices[i],
                        opacity = core.opacities[i],
                        renderOrder = core.renderOrders[i],
                        masks = core.masks[i].copyOf(),
                        flags = core.constantFlags[i].toInt(),
                        blendMode = core.blendModes[i],
                        multiply = core.multiplyColors.copyOfRange(i * 4, i * 4 + 3),
                        screen = core.screenColors.copyOfRange(i * 4, i * 4 + 3),
                        visible = core.isVisible(i)
                    )
                }
                return Frame(core.canvas, meshes, opacity)
            }
        }
    }

    /**
     * Renders [frame] with [textures] into a [width] × [height] image cleared to [background]
     * (premultiplied RGBA, 0-1). Returns the target's bytes packed as ARGB ints, row 0 at the top
     * (what a GL read-back gives once its rows are reversed; with an opaque background they are
     * plain colors).
     */
    fun render(frame: Frame, textures: List<Texture>, width: Int, height: Int, background: FloatArray = floatArrayOf(0f, 0f, 0f, 1f)): IntArray {
        require(width > 0 && height > 0)
        val target = FloatArray(width * height * 4)
        for (i in 0 until width * height) for (c in 0..3) target[i * 4 + c] = quantize(background[c])
        val canvas = frame.canvas
        val scale = minOf(width / canvas.width, height / canvas.height)
        val centerX = (canvas.left + canvas.right) / 2f
        val centerY = (canvas.top + canvas.bottom) / 2f
        val project = Projection(scale, centerX, centerY, width, height)
        val order = frame.meshes.indices.sortedWith(compareBy({ frame.meshes[it].renderOrder }, { it }))
        val texel = FloatArray(4)
        val src = FloatArray(4)
        val dst = FloatArray(4)
        for (i in order) {
            val mesh = frame.meshes[i]
            val opacity = mesh.opacity * frame.opacity
            if (!mesh.visible || opacity <= MIN_OPACITY || mesh.indices.isEmpty()) continue
            val texture = textures[mesh.texture]
            val mask = if (mesh.masks.isEmpty()) null else maskCoverage(frame, mesh.masks, textures, project)
            val inverted = mesh.flags and CubismCoreModel.FLAG_INVERTED_MASK != 0
            val colorMode = CubismBlend.effectiveColorMode(mesh.blendMode, mesh.flags)
            val alphaMode = CubismBlend.effectiveAlphaMode(mesh.blendMode)
            val cull = mesh.flags and CubismCoreModel.FLAG_DOUBLE_SIDED == 0
            rasterize(mesh, project, cull) { pixel, s, t ->
                texture.sample(s, t, texel)
                val a = texel[3]
                for (c in 0..2) {
                    val rgb = texel[c] * mesh.multiply[c]
                    src[c] = (rgb + mesh.screen[c] * a - rgb * mesh.screen[c]) * opacity
                }
                src[3] = a * opacity
                if (mask != null) {
                    val m = if (inverted) 1f - mask[pixel] else mask[pixel]
                    for (c in 0..3) src[c] *= m
                }
                for (c in 0..3) dst[c] = target[pixel * 4 + c]
                val out = blend(colorMode, alphaMode, src, dst)
                for (c in 0..3) target[pixel * 4 + c] = quantize(out[c])
            }
        }
        // GL rows run bottom-up; images top-down
        return IntArray(width * height) { k ->
            val row = height - 1 - k / width
            val p = (row * width + k % width) * 4
            fun byte(c: Int) = (target[p + c] * 255f).roundToInt().coerceIn(0, 255)
            (byte(3) shl 24) or (byte(0) shl 16) or (byte(1) shl 8) or byte(2)
        }
    }

    /** Model space → window coordinates (pixels, y up). */
    private class Projection(val scale: Float, val centerX: Float, val centerY: Float, val width: Int, val height: Int) {
        fun x(modelX: Float) = (modelX - centerX) * scale + width / 2f
        fun y(modelY: Float) = (modelY - centerY) * scale + height / 2f
    }

    /** Mask coverage (0-1, quantized as an RGBA8 target) of the [masks] drawables, per window pixel. */
    private fun maskCoverage(frame: Frame, masks: IntArray, textures: List<Texture>, project: Projection): FloatArray {
        val coverage = FloatArray(project.width * project.height)
        val texel = FloatArray(4)
        for (m in masks) {
            val mesh = frame.meshes.getOrNull(m) ?: continue
            if (mesh.indices.isEmpty()) continue
            val texture = textures[mesh.texture]
            rasterize(mesh, project, cull = false) { pixel, s, t ->
                texture.sample(s, t, texel)
                coverage[pixel] = quantize(texel[3] + coverage[pixel] * (1f - texel[3]))
            }
        }
        return coverage
    }

    /**
     * Calls [fragment] with the window pixel index (GL row order) and texture coordinates (s, t)
     * of every pixel centre each front-facing (or, without [cull], every) triangle of [mesh] covers.
     */
    private inline fun rasterize(mesh: Mesh, project: Projection, cull: Boolean, fragment: (Int, Float, Float) -> Unit) {
        val p = mesh.positions
        val uv = mesh.uvs
        val idx = mesh.indices
        val w = project.width
        val h = project.height
        var t = 0
        while (t + 2 < idx.size) {
            val a = idx[t]
            val b = idx[t + 1]
            val c = idx[t + 2]
            t += 3
            var ax = project.x(p[a * 2]); var ay = project.y(p[a * 2 + 1])
            var bx = project.x(p[b * 2]); var by = project.y(p[b * 2 + 1])
            val cx = project.x(p[c * 2]); val cy = project.y(p[c * 2 + 1])
            var area = (bx - ax) * (cy - ay) - (cx - ax) * (by - ay)
            if (area == 0f) continue
            if (cull && area < 0f) continue // clockwise in window space (y up) = back face for GL_CCW
            var ua = uv[a * 2]; var va = uv[a * 2 + 1]
            var ub = uv[b * 2]; var vb = uv[b * 2 + 1]
            val uc = uv[c * 2]; val vc = uv[c * 2 + 1]
            if (area < 0f) {
                // Make the triangle counter-clockwise so the edge functions are positive inside
                var tmp = ax; ax = bx; bx = tmp
                tmp = ay; ay = by; by = tmp
                tmp = ua; ua = ub; ub = tmp
                tmp = va; va = vb; vb = tmp
                area = -area
            }
            val x0 = maxOf(0, floor(minOf(ax, bx, cx) - 0.5f).toInt())
            val x1 = minOf(w - 1, floor(maxOf(ax, bx, cx) - 0.5f).toInt() + 1)
            val y0 = maxOf(0, floor(minOf(ay, by, cy) - 0.5f).toInt())
            val y1 = minOf(h - 1, floor(maxOf(ay, by, cy) - 0.5f).toInt() + 1)
            for (py in y0..y1) {
                val sy = py + 0.5f
                for (px in x0..x1) {
                    val sx = px + 0.5f
                    // Edge functions: weight of the vertex opposite each edge
                    val wa = edge(bx, by, cx, cy, sx, sy)
                    val wb = edge(cx, cy, ax, ay, sx, sy)
                    val wc = edge(ax, ay, bx, by, sx, sy)
                    if (!inside(wa, bx, by, cx, cy) || !inside(wb, cx, cy, ax, ay) || !inside(wc, ax, ay, bx, by)) continue
                    val la = wa / area
                    val lb = wb / area
                    val lc = 1f - la - lb
                    val u = la * ua + lb * ub + lc * uc
                    val v = la * va + lb * vb + lc * vc
                    fragment(py * w + px, u, 1f - v)
                }
            }
        }
    }

    companion object {
        /** Opacity at or below which the renderer skips a drawable. */
        private const val MIN_OPACITY = 0.001f

        /** Straight-alpha ARGB of the top-left quadrant of [orientationTexture]: red. */
        const val TOP_LEFT = 0xffff0000.toInt()
        /** Straight-alpha ARGB of the top-right quadrant of [orientationTexture]: green. */
        const val TOP_RIGHT = 0xff00ff00.toInt()
        /** Straight-alpha ARGB of the bottom-left quadrant of [orientationTexture]: blue. */
        const val BOTTOM_LEFT = 0xff0000ff.toInt()
        /** Straight-alpha ARGB of the bottom-right quadrant of [orientationTexture]: yellow. */
        const val BOTTOM_RIGHT = 0xffffff00.toInt()

        /**
         * A [size]² texture that shows any flip, rotation or u/v swap: four quadrants of distinct
         * hues ([TOP_LEFT] red, [TOP_RIGHT] green, [BOTTOM_LEFT] blue, [BOTTOM_RIGHT] yellow, as
         * the image is seen, row 0 at the top) blended over a narrow smooth band, darkened from top
         * (×1) to bottom (×0.55), with alpha rising from 0.7 at the left to 1 at the right. Smooth
         * everywhere, so texture filtering differences stay small.
         */
        fun orientationTexture(size: Int = 256): Texture {
            fun smooth(e0: Float, e1: Float, x: Float): Float {
                val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
                return t * t * (3f - 2f * t)
            }
            fun channel(color: Int, shift: Int) = ((color shr shift) and 0xff) / 255f
            val argb = IntArray(size * size) { k ->
                val x = (k % size + 0.5f) / size
                val y = (k / size + 0.5f) / size
                val wx = smooth(0.44f, 0.56f, x)
                val wy = smooth(0.44f, 0.56f, y)
                val brightness = 1f - 0.45f * y
                val alpha = 0.7f + 0.3f * x
                var pixel = ((alpha * 255f).roundToInt() shl 24)
                for (shift in intArrayOf(16, 8, 0)) {
                    val top = channel(TOP_LEFT, shift) * (1 - wx) + channel(TOP_RIGHT, shift) * wx
                    val bottom = channel(BOTTOM_LEFT, shift) * (1 - wx) + channel(BOTTOM_RIGHT, shift) * wx
                    pixel = pixel or (((top * (1 - wy) + bottom * wy) * brightness * 255f).roundToInt() shl shift)
                }
                pixel
            }
            return Texture(size, size, argb)
        }

        private fun premultiply(c: Int, a: Int): Int = (c * a + 127) / 255

        private fun quantize(v: Float): Float = (v.coerceIn(0f, 1f) * 255f).roundToInt() / 255f

        /** Twice the signed area of (x0, y0) (x1, y1) (px, py): positive left of the edge 0 → 1. */
        private fun edge(x0: Float, y0: Float, x1: Float, y1: Float, px: Float, py: Float): Float =
            (x1 - x0) * (py - y0) - (y1 - y0) * (px - x0)

        /** Inside test with a tie rule: a sample exactly on an edge belongs to it only for "top" or "left" edges. */
        private fun inside(e: Float, x0: Float, y0: Float, x1: Float, y1: Float): Boolean {
            if (e > 0f) return true
            if (e < 0f) return false
            val dx = x1 - x0
            val dy = y1 - y0
            // Counter-clockwise, y up: a top edge runs right-to-left horizontally, a left edge runs downwards
            return (dy == 0f && dx < 0f) || dy < 0f
        }

        private fun blend(colorMode: Int, alphaMode: Int, src: FloatArray, dst: FloatArray): FloatArray = when (colorMode) {
            CubismBlend.COLOR_NORMAL -> if (alphaMode == CubismBlend.ALPHA_OVER) {
                FloatArray(4) { src[it] + dst[it] * (1f - src[3]) }
            } else CubismBlend.composite(colorMode, alphaMode, src, dst)
            CubismBlend.COLOR_ADD_COMPATIBLE -> floatArrayOf(
                minOf(1f, dst[0] + src[0]), minOf(1f, dst[1] + src[1]), minOf(1f, dst[2] + src[2]), dst[3]
            )
            CubismBlend.COLOR_MULTIPLY_COMPATIBLE -> floatArrayOf(
                src[0] * dst[0] + dst[0] * (1f - src[3]), src[1] * dst[1] + dst[1] * (1f - src[3]),
                src[2] * dst[2] + dst[2] * (1f - src[3]), dst[3]
            )
            else -> CubismBlend.composite(colorMode, alphaMode, src, dst)
        }
    }
}
