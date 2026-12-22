package org.ninelym.animation

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The blend modes of Cubism 5.3 models (as Purism Core reports them: color blend in bits 0-7 and
 * alpha blend in bits 8-15 of `csmGetDrawableBlendModes` / `csmGetOffscreenBlendModes`) and a
 * plain-Kotlin reference of the compositing math [CubismBlendShader] runs in GLSL.
 *
 * The math is the published, standard one, not Live2D Inc.'s shaders:
 * - color blend functions B(Cb, Cs) from W3C *Compositing and Blending Level 1* (separable modes
 *   and the non-separable hue/color modes with Lum/ClipColor/SetLum/Sat/SetSat);
 * - alpha modes as Porter-Duff operators with the over/atop/out weights and the uncorrelated,
 *   conjoint and disjoint overlap fractions (p0 both, p1 source only, p2 backdrop only):
 *   `color = X·p0·B(Cb, Cs) + Y·p1·Cs + Z·p2·Cb`, `alpha = X·p0 + Y·p1 + Z·p2`.
 *
 * Colors passed to [composite] are premultiplied RGBA in 0..1 (as stored in textures and
 * framebuffers); the [blend] functions take non-premultiplied RGB. Interpretations where the
 * name alone does not pin down the formula: [COLOR_ADD] is linear dodge (B = min(1, Cb + Cs)) under
 * the alpha mode; [COLOR_ADD_GLOW] is W3C `plus-lighter` (premultiplied colors and alphas added,
 * clamped; the alpha mode is ignored); [COLOR_ADD_COMPATIBLE] and [COLOR_MULTIPLY_COMPATIBLE] are
 * the pre-5.3 additive and multiplicative blending (the backdrop's alpha is kept; the alpha mode is
 * ignored).
 */
object CubismBlend {
    /** Color blend: normal (source over). */
    const val COLOR_NORMAL = 0
    /** Color blend: pre-5.3 additive (backdrop + premultiplied source, backdrop alpha kept). */
    const val COLOR_ADD_COMPATIBLE = 1
    /** Color blend: pre-5.3 multiplicative (source × backdrop + backdrop × (1 − source alpha)). */
    const val COLOR_MULTIPLY_COMPATIBLE = 2
    /** Color blend: add (linear dodge). */
    const val COLOR_ADD = 3
    /** Color blend: add (glow), W3C plus-lighter. */
    const val COLOR_ADD_GLOW = 4
    /** Color blend: darken. */
    const val COLOR_DARKEN = 5
    /** Color blend: multiply. */
    const val COLOR_MULTIPLY = 6
    /** Color blend: color burn. */
    const val COLOR_COLOR_BURN = 7
    /** Color blend: linear burn. */
    const val COLOR_LINEAR_BURN = 8
    /** Color blend: lighten. */
    const val COLOR_LIGHTEN = 9
    /** Color blend: screen. */
    const val COLOR_SCREEN = 10
    /** Color blend: color dodge. */
    const val COLOR_COLOR_DODGE = 11
    /** Color blend: overlay. */
    const val COLOR_OVERLAY = 12
    /** Color blend: soft light. */
    const val COLOR_SOFT_LIGHT = 13
    /** Color blend: hard light. */
    const val COLOR_HARD_LIGHT = 14
    /** Color blend: linear light. */
    const val COLOR_LINEAR_LIGHT = 15
    /** Color blend: hue (non-separable). */
    const val COLOR_HUE = 16
    /** Color blend: color (non-separable). */
    const val COLOR_COLOR = 17

    /** Alpha blend: source over backdrop. */
    const val ALPHA_OVER = 0
    /** Alpha blend: source atop backdrop (result alpha = backdrop alpha). */
    const val ALPHA_ATOP = 1
    /** Alpha blend: source out of backdrop (only where the backdrop is transparent). */
    const val ALPHA_OUT = 2
    /** Alpha blend: over with conjoint (maximally overlapping) coverage. */
    const val ALPHA_CONJOINT_OVER = 3
    /** Alpha blend: over with disjoint (minimally overlapping) coverage. */
    const val ALPHA_DISJOINT_OVER = 4

    /** Names of the color blend modes, by value. */
    val COLOR_MODE_NAMES: List<String> = listOf(
        "normal", "add (compatible)", "multiply (compatible)", "add", "add (glow)", "darken", "multiply",
        "color burn", "linear burn", "lighten", "screen", "color dodge", "overlay", "soft light", "hard light",
        "linear light", "hue", "color"
    )

    /** Names of the alpha blend modes, by value. */
    val ALPHA_MODE_NAMES: List<String> = listOf("over", "atop", "out", "conjoint over", "disjoint over")

    /** Every color blend mode the renderer implements. */
    val COLOR_MODES: IntRange = COLOR_NORMAL..COLOR_COLOR

    /** Every alpha blend mode the renderer implements. */
    val ALPHA_MODES: IntRange = ALPHA_OVER..ALPHA_DISJOINT_OVER

    /** Color blend of an encoded blend mode (bits 0-7). */
    fun colorMode(encoded: Int): Int = encoded and 0xff

    /** Alpha blend of an encoded blend mode (bits 8-15). */
    fun alphaMode(encoded: Int): Int = (encoded shr 8) and 0xff

    /** Encodes [colorMode] and [alphaMode] the way the core reports them. */
    fun encode(colorMode: Int, alphaMode: Int = ALPHA_OVER): Int = (colorMode and 0xff) or ((alphaMode and 0xff) shl 8)

    /**
     * The color mode to draw a drawable with: its [encoded] blend mode's color blend, or, when that
     * is normal, the pre-5.3 additive/multiplicative constant [flags] mapped to the compatible modes.
     * Unknown values are drawn as normal.
     */
    fun effectiveColorMode(encoded: Int, flags: Int = 0): Int {
        val mode = colorMode(encoded)
        if (mode == COLOR_NORMAL) {
            if (flags and CubismCoreModel.FLAG_BLEND_ADDITIVE != 0) return COLOR_ADD_COMPATIBLE
            if (flags and CubismCoreModel.FLAG_BLEND_MULTIPLICATIVE != 0) return COLOR_MULTIPLY_COMPATIBLE
        }
        return if (mode in COLOR_MODES) mode else COLOR_NORMAL
    }

    /** The alpha mode to draw with: the [encoded] alpha blend, or over when unknown. */
    fun effectiveAlphaMode(encoded: Int): Int = alphaMode(encoded).let { if (it in ALPHA_MODES) it else ALPHA_OVER }

    /**
     * True when the mode needs the backdrop color in the shader (everything but normal-over and the
     * two compatible modes, which fixed-function GL blending does exactly).
     */
    fun needsBackdrop(colorMode: Int, alphaMode: Int): Boolean = when (colorMode) {
        COLOR_ADD_COMPATIBLE, COLOR_MULTIPLY_COMPATIBLE -> false
        COLOR_NORMAL -> alphaMode != ALPHA_OVER
        else -> true
    }

    // ---- W3C helpers (non-premultiplied RGB) -----------------------------------------------------

    /** Luminosity: 0.3 R + 0.59 G + 0.11 B. */
    fun lum(c: FloatArray): Float = 0.3f * c[0] + 0.59f * c[1] + 0.11f * c[2]

    /** Brings a color with out-of-range channels back into 0..1, keeping its luminosity. */
    fun clipColor(c: FloatArray): FloatArray {
        val l = lum(c)
        val n = min(c[0], min(c[1], c[2]))
        val x = max(c[0], max(c[1], c[2]))
        var r = c.copyOf()
        if (n < 0f && l > n) r = FloatArray(3) { l + (r[it] - l) * l / (l - n) }
        if (x > 1f && x > l) r = FloatArray(3) { l + (r[it] - l) * (1f - l) / (x - l) }
        return r
    }

    /** [c] shifted to luminosity [l], then clipped. */
    fun setLum(c: FloatArray, l: Float): FloatArray {
        val d = l - lum(c)
        return clipColor(FloatArray(3) { c[it] + d })
    }

    /** Saturation: max − min channel. */
    fun sat(c: FloatArray): Float = max(c[0], max(c[1], c[2])) - min(c[0], min(c[1], c[2]))

    /** [c] with saturation [s] (min channel → 0, max → s, middle scaled); grey stays black. */
    fun setSat(c: FloatArray, s: Float): FloatArray {
        val n = min(c[0], min(c[1], c[2]))
        val x = max(c[0], max(c[1], c[2]))
        return if (x > n) FloatArray(3) { (c[it] - n) * s / (x - n) } else FloatArray(3)
    }

    /** W3C hard light of one channel (backdrop [b], source [s]). */
    fun hardLight(b: Float, s: Float): Float =
        if (s <= 0.5f) b * (2f * s) else screen(b, 2f * s - 1f)

    /** W3C screen of one channel. */
    fun screen(b: Float, s: Float): Float = b + s - b * s

    /** W3C soft light of one channel. */
    fun softLight(b: Float, s: Float): Float {
        if (s <= 0.5f) return b - (1f - 2f * s) * b * (1f - b)
        val d = if (b <= 0.25f) ((16f * b - 12f) * b + 4f) * b else sqrt(b)
        return b + (2f * s - 1f) * (d - b)
    }

    /** Separable blend function B(b, s) of one channel for [mode] (normal for non-separable modes). */
    fun blendChannel(mode: Int, b: Float, s: Float): Float = when (mode) {
        COLOR_ADD, COLOR_ADD_GLOW -> min(1f, b + s)
        COLOR_DARKEN -> min(b, s)
        COLOR_MULTIPLY -> b * s
        COLOR_COLOR_BURN -> when {
            b >= 1f -> 1f
            s <= 0f -> 0f
            else -> 1f - min(1f, (1f - b) / s)
        }
        COLOR_LINEAR_BURN -> max(0f, b + s - 1f)
        COLOR_LIGHTEN -> max(b, s)
        COLOR_SCREEN -> screen(b, s)
        COLOR_COLOR_DODGE -> when {
            b <= 0f -> 0f
            s >= 1f -> 1f
            else -> min(1f, b / (1f - s))
        }
        COLOR_OVERLAY -> hardLight(s, b)
        COLOR_SOFT_LIGHT -> softLight(b, s)
        COLOR_HARD_LIGHT -> hardLight(b, s)
        COLOR_LINEAR_LIGHT -> (b + 2f * s - 1f).coerceIn(0f, 1f)
        else -> s
    }

    /** Blend function B(Cb, Cs) for [mode] on non-premultiplied RGB backdrop [cb] and source [cs]. */
    fun blend(mode: Int, cb: FloatArray, cs: FloatArray): FloatArray = when (mode) {
        COLOR_HUE -> setLum(setSat(cs, sat(cb)), lum(cb))
        COLOR_COLOR -> setLum(cs, lum(cb))
        else -> FloatArray(3) { blendChannel(mode, cb[it], cs[it]) }
    }

    /**
     * The fragment color before compositing, as the shader computes it: premultiplied texel [texel]
     * times the multiply color, then screened with the screen color, times [opacity] (and a mask
     * value, which is just another factor of opacity).
     */
    fun applyColors(texel: FloatArray, multiply: FloatArray, screen: FloatArray, opacity: Float): FloatArray {
        val out = FloatArray(4)
        for (i in 0..2) {
            val m = texel[i] * multiply[i]
            out[i] = (m + screen[i] * texel[3] - m * screen[i]) * opacity
        }
        out[3] = texel[3] * opacity
        return out
    }

    /**
     * Composites premultiplied RGBA [src] onto premultiplied RGBA [dst] with [colorMode] and
     * [alphaMode]; returns the premultiplied result (what the framebuffer holds afterwards).
     */
    fun composite(colorMode: Int, alphaMode: Int, src: FloatArray, dst: FloatArray): FloatArray {
        when (colorMode) {
            COLOR_ADD_COMPATIBLE -> return floatArrayOf(min(1f, dst[0] + src[0]), min(1f, dst[1] + src[1]), min(1f, dst[2] + src[2]), dst[3])
            COLOR_MULTIPLY_COMPATIBLE -> return FloatArray(4) { if (it == 3) dst[3] else src[it] * dst[it] + dst[it] * (1f - src[3]) }
            COLOR_ADD_GLOW -> return FloatArray(4) { min(1f, src[it] + dst[it]) }
        }
        val sa = src[3]
        val da = dst[3]
        val cs = FloatArray(3) { if (sa > 0f) (src[it] / sa).coerceIn(0f, 1f) else 0f }
        val cb = FloatArray(3) { if (da > 0f) (dst[it] / da).coerceIn(0f, 1f) else 0f }
        val p0: Float
        val p1: Float
        val p2: Float
        when (alphaMode) {
            ALPHA_CONJOINT_OVER -> { p0 = min(sa, da); p1 = max(sa - da, 0f); p2 = max(da - sa, 0f) }
            ALPHA_DISJOINT_OVER -> { p0 = max(sa + da - 1f, 0f); p1 = min(sa, 1f - da); p2 = min(da, 1f - sa) }
            else -> { p0 = sa * da; p1 = sa * (1f - da); p2 = da * (1f - sa) }
        }
        val x = if (alphaMode == ALPHA_OUT) 0f else 1f
        val y = if (alphaMode == ALPHA_ATOP) 0f else 1f
        val z = if (alphaMode == ALPHA_OUT) 0f else 1f
        val b = blend(colorMode, cb, cs)
        return floatArrayOf(
            x * p0 * b[0] + y * p1 * cs[0] + z * p2 * cb[0],
            x * p0 * b[1] + y * p1 * cs[1] + z * p2 * cb[1],
            x * p0 * b[2] + y * p1 * cs[2] + z * p2 * cb[2],
            x * p0 + y * p1 + z * p2
        )
    }
}
