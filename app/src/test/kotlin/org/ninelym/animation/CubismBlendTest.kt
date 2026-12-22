package org.ninelym.animation

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ninelym.animation.CubismBlend.ALPHA_ATOP
import org.ninelym.animation.CubismBlend.ALPHA_CONJOINT_OVER
import org.ninelym.animation.CubismBlend.ALPHA_DISJOINT_OVER
import org.ninelym.animation.CubismBlend.ALPHA_OUT
import org.ninelym.animation.CubismBlend.ALPHA_OVER
import kotlin.random.Random

/**
 * The plain-Kotlin reference of the blend math ([CubismBlend], mirrored by the GLSL of
 * [CubismBlendShader]) against hand-computed values from the W3C Compositing and Blending formulas
 * and Porter-Duff, and against identities of the modes.
 */
class CubismBlendTest {

    private fun rgb(r: Float, g: Float, b: Float) = floatArrayOf(r, g, b)

    private fun assertColor(expected: FloatArray, actual: FloatArray, tolerance: Float = 1e-5f) =
        assertArrayEquals("expected ${expected.toList()}, got ${actual.toList()}", expected, actual, tolerance)

    /** Opaque source over opaque backdrop: the result is exactly B(Cb, Cs). */
    private fun opaque(mode: Int, cb: FloatArray, cs: FloatArray): FloatArray =
        CubismBlend.composite(mode, ALPHA_OVER, cs + 1f, cb + 1f).copyOf(3)

    // ---- separable modes, hand-computed -------------------------------------------------------

    @Test
    fun separableModesMatchTheW3cFormulas() {
        val b = rgb(0.5f, 0.25f, 0.75f)
        val s = rgb(0.2f, 0.5f, 0.5f)
        assertColor(rgb(0.2f, 0.5f, 0.5f), opaque(CubismBlend.COLOR_NORMAL, b, s))
        assertColor(rgb(0.7f, 0.75f, 1f), opaque(CubismBlend.COLOR_ADD, b, s))           // min(1, b + s)
        assertColor(rgb(0.2f, 0.25f, 0.5f), opaque(CubismBlend.COLOR_DARKEN, b, s))
        assertColor(rgb(0.1f, 0.125f, 0.375f), opaque(CubismBlend.COLOR_MULTIPLY, b, s))
        assertColor(rgb(0f, 0f, 0.25f), opaque(CubismBlend.COLOR_LINEAR_BURN, b, s))     // max(0, b + s − 1)
        assertColor(rgb(0.5f, 0.5f, 0.75f), opaque(CubismBlend.COLOR_LIGHTEN, b, s))
        assertColor(rgb(0.6f, 0.625f, 0.875f), opaque(CubismBlend.COLOR_SCREEN, b, s))   // b + s − b·s
        assertColor(rgb(0f, 0.25f, 0.75f), opaque(CubismBlend.COLOR_LINEAR_LIGHT, b, s))  // clamp(b + 2s − 1)
    }

    @Test
    fun dodgeAndBurnFollowTheW3cCases() {
        val dodge = CubismBlend.COLOR_COLOR_DODGE
        assertEquals(1f, CubismBlend.blendChannel(dodge, 0.5f, 0.5f), 1e-6f)      // min(1, 0.5 / 0.5)
        assertEquals(0.5f, CubismBlend.blendChannel(dodge, 0.25f, 0.5f), 1e-6f)
        assertEquals(0f, CubismBlend.blendChannel(dodge, 0f, 1f), 0f)             // Cb = 0 → 0
        assertEquals(1f, CubismBlend.blendChannel(dodge, 0.5f, 1f), 0f)           // Cs = 1 → 1
        val burn = CubismBlend.COLOR_COLOR_BURN
        assertEquals(0f, CubismBlend.blendChannel(burn, 0.5f, 0.5f), 1e-6f)       // 1 − min(1, 0.5 / 0.5)
        assertEquals(0.5f, CubismBlend.blendChannel(burn, 0.75f, 0.5f), 1e-6f)
        assertEquals(1f, CubismBlend.blendChannel(burn, 1f, 0f), 0f)              // Cb = 1 → 1
        assertEquals(0f, CubismBlend.blendChannel(burn, 0.5f, 0f), 0f)            // Cs = 0 → 0
    }

    @Test
    fun lightModesMatchTheW3cFormulas() {
        val hard = CubismBlend.COLOR_HARD_LIGHT
        assertEquals(0.25f, CubismBlend.blendChannel(hard, 0.5f, 0.25f), 1e-6f)   // multiply(0.5, 0.5)
        assertEquals(0.75f, CubismBlend.blendChannel(hard, 0.5f, 0.75f), 1e-6f)   // screen(0.5, 0.5)
        val overlay = CubismBlend.COLOR_OVERLAY                                   // hard light, operands swapped
        assertEquals(0.25f, CubismBlend.blendChannel(overlay, 0.25f, 0.5f), 1e-6f)
        assertEquals(0.75f, CubismBlend.blendChannel(overlay, 0.75f, 0.5f), 1e-6f)
        val soft = CubismBlend.COLOR_SOFT_LIGHT
        assertEquals(0.375f, CubismBlend.blendChannel(soft, 0.5f, 0.25f), 1e-6f)  // 0.5 − 0.5·0.5·0.5
        assertEquals(0.72f, CubismBlend.blendChannel(soft, 0.64f, 0.75f), 1e-6f)  // D = √0.64
        assertEquals(0.375f, CubismBlend.blendChannel(soft, 0.25f, 0.75f), 1e-6f) // D = ((16·b − 12)·b + 4)·b
        assertEquals(0.5f, CubismBlend.blendChannel(soft, 0.5f, 0.5f), 1e-6f)     // Cs = 0.5 is neutral
    }

    // ---- non-separable modes ------------------------------------------------------------------

    @Test
    fun hueAndColorMatchHandComputedValues() {
        // Hue: red's hue with the backdrop's saturation (0.4) and luminosity (0.362)
        assertColor(rgb(0.642f, 0.242f, 0.242f), CubismBlend.blend(CubismBlend.COLOR_HUE, rgb(0.2f, 0.4f, 0.6f), rgb(1f, 0f, 0f)))
        // Color: red at grey 0.5's luminosity, clipped back into range
        assertColor(rgb(1f, 0.2857143f, 0.2857143f), CubismBlend.blend(CubismBlend.COLOR_COLOR, rgb(0.5f, 0.5f, 0.5f), rgb(1f, 0f, 0f)))
    }

    @Test
    fun lumSatHelpersRoundTrip() {
        val r = Random(7)
        repeat(500) {
            val c = rgb(r.nextFloat(), r.nextFloat(), r.nextFloat())
            assertColor(c, CubismBlend.setLum(c, CubismBlend.lum(c)))
            val l = r.nextFloat()
            assertEquals(l, CubismBlend.lum(CubismBlend.setLum(c, l)), 1e-5f)
            val shifted = CubismBlend.setSat(c, 0.3f)
            assertEquals(if (CubismBlend.sat(c) > 0f) 0.3f else 0f, CubismBlend.sat(shifted), 1e-5f)
        }
        val minZero = rgb(0f, 0.3f, 0.7f)
        assertColor(minZero, CubismBlend.setSat(minZero, CubismBlend.sat(minZero)))
        assertColor(rgb(0f, 0f, 0f), CubismBlend.setSat(rgb(0.4f, 0.4f, 0.4f), 0.8f))
        assertEquals(0.3f, CubismBlend.lum(rgb(1f, 0f, 0f)), 1e-6f)
        assertEquals(0.59f, CubismBlend.lum(rgb(0f, 1f, 0f)), 1e-6f)
        assertEquals(0.11f, CubismBlend.lum(rgb(0f, 0f, 1f)), 1e-6f)
    }

    @Test
    fun hueAndColorKeepTheBackdropsLuminosityAndRoundTrip() {
        val r = Random(11)
        repeat(500) {
            val cb = rgb(r.nextFloat(), r.nextFloat(), r.nextFloat())
            val cs = rgb(r.nextFloat(), r.nextFloat(), r.nextFloat())
            for (mode in listOf(CubismBlend.COLOR_HUE, CubismBlend.COLOR_COLOR)) {
                val out = CubismBlend.blend(mode, cb, cs)
                assertEquals("lum of mode $mode", CubismBlend.lum(cb), CubismBlend.lum(out), 1e-4f)
                assertTrue(out.all { it in -1e-5f..1.00001f })
                // Blending a color with itself gives it back
                assertColor(cb, CubismBlend.blend(mode, cb, cb), 1e-4f)
            }
            // Color mode with a grey source gives grey at the backdrop's luminosity
            val grey = CubismBlend.blend(CubismBlend.COLOR_COLOR, cb, rgb(0.3f, 0.3f, 0.3f))
            assertColor(FloatArray(3) { CubismBlend.lum(cb) }, grey, 1e-5f)
        }
    }

    // ---- identities -----------------------------------------------------------------------------

    @Test
    fun identitiesHold() {
        val r = Random(3)
        repeat(300) {
            val c = rgb(r.nextFloat(), r.nextFloat(), r.nextFloat())
            val white = rgb(1f, 1f, 1f)
            val black = rgb(0f, 0f, 0f)
            assertColor(c, CubismBlend.blend(CubismBlend.COLOR_MULTIPLY, c, white))       // × white
            assertColor(c, CubismBlend.blend(CubismBlend.COLOR_MULTIPLY, white, c))
            assertColor(c, CubismBlend.blend(CubismBlend.COLOR_SCREEN, c, black))         // screen black
            assertColor(c, CubismBlend.blend(CubismBlend.COLOR_ADD, c, black))
            assertColor(c, CubismBlend.blend(CubismBlend.COLOR_LINEAR_BURN, c, white))
            assertColor(c, CubismBlend.blend(CubismBlend.COLOR_DARKEN, c, c))
            assertColor(c, CubismBlend.blend(CubismBlend.COLOR_LIGHTEN, c, c))
            assertColor(c, CubismBlend.blend(CubismBlend.COLOR_COLOR_DODGE, c, black))
            assertColor(c, CubismBlend.blend(CubismBlend.COLOR_COLOR_BURN, c, white))
            assertColor(c, CubismBlend.blend(CubismBlend.COLOR_SOFT_LIGHT, c, rgb(0.5f, 0.5f, 0.5f)))
            assertColor(c, CubismBlend.blend(CubismBlend.COLOR_HARD_LIGHT, c, rgb(0.5f, 0.5f, 0.5f)))
            assertColor(c, CubismBlend.blend(CubismBlend.COLOR_OVERLAY, rgb(0.5f, 0.5f, 0.5f), c))
            assertColor(c, CubismBlend.blend(CubismBlend.COLOR_LINEAR_LIGHT, c, rgb(0.5f, 0.5f, 0.5f)))
            // Normal over an opaque backdrop: the source when opaque, the premultiplied mix otherwise
            val a = r.nextFloat()
            val src = floatArrayOf(c[0] * a, c[1] * a, c[2] * a, a)
            val dst = floatArrayOf(r.nextFloat(), r.nextFloat(), r.nextFloat(), 1f)
            assertColor(c + 1f, CubismBlend.composite(CubismBlend.COLOR_NORMAL, ALPHA_OVER, c + 1f, dst))
            assertColor(FloatArray(4) { src[it] + dst[it] * (1f - a) }, CubismBlend.composite(CubismBlend.COLOR_NORMAL, ALPHA_OVER, src, dst))
        }
    }

    @Test
    fun aTransparentSourceLeavesTheBackdropUnderOverAndAtop() {
        val r = Random(5)
        val none = floatArrayOf(0f, 0f, 0f, 0f)
        repeat(100) {
            val a = r.nextFloat()
            val dst = floatArrayOf(r.nextFloat() * a, r.nextFloat() * a, r.nextFloat() * a, a)
            for (mode in CubismBlend.COLOR_MODES) for (alpha in listOf(ALPHA_OVER, ALPHA_ATOP, ALPHA_CONJOINT_OVER, ALPHA_DISJOINT_OVER)) {
                assertColor(dst, CubismBlend.composite(mode, alpha, none, dst), 1e-5f)
            }
        }
    }

    // ---- alpha modes, hand-computed (Porter-Duff) ----------------------------------------------

    @Test
    fun alphaModesMatchPorterDuff() {
        val red = floatArrayOf(0.5f, 0f, 0f, 0.5f)    // Cs red, αs 0.5
        val blue = floatArrayOf(0f, 0f, 0.5f, 0.5f)   // Cb blue, αb 0.5
        val n = CubismBlend.COLOR_NORMAL
        assertColor(floatArrayOf(0.5f, 0f, 0.25f, 0.75f), CubismBlend.composite(n, ALPHA_OVER, red, blue))
        assertColor(floatArrayOf(0.25f, 0f, 0.25f, 0.5f), CubismBlend.composite(n, ALPHA_ATOP, red, blue))
        assertColor(floatArrayOf(0.25f, 0f, 0f, 0.25f), CubismBlend.composite(n, ALPHA_OUT, red, blue))
        assertColor(floatArrayOf(0.5f, 0f, 0f, 0.5f), CubismBlend.composite(n, ALPHA_CONJOINT_OVER, red, blue))
        assertColor(floatArrayOf(0.5f, 0f, 0.5f, 1f), CubismBlend.composite(n, ALPHA_DISJOINT_OVER, red, blue))
        // A blend function applies only where both are present: multiply of red on blue is black
        assertColor(floatArrayOf(0.25f, 0f, 0.25f, 0.75f), CubismBlend.composite(CubismBlend.COLOR_MULTIPLY, ALPHA_OVER, red, blue))
    }

    @Test
    fun compatibleAndGlowModesMatchTheirFormulas() {
        val src = floatArrayOf(0.2f, 0.3f, 0.4f, 0.5f)
        val dst = floatArrayOf(0.5f, 0.5f, 0.5f, 0.8f)
        assertColor(floatArrayOf(0.7f, 0.8f, 0.9f, 0.8f), CubismBlend.composite(CubismBlend.COLOR_ADD_COMPATIBLE, ALPHA_OUT, src, dst))
        assertColor(floatArrayOf(0.35f, 0.4f, 0.45f, 0.8f), CubismBlend.composite(CubismBlend.COLOR_MULTIPLY_COMPATIBLE, ALPHA_OVER, src, dst))
        assertColor(floatArrayOf(0.7f, 0.8f, 0.9f, 1f), CubismBlend.composite(CubismBlend.COLOR_ADD_GLOW, ALPHA_ATOP, src, dst))
    }

    @Test
    fun resultsArePremultipliedAndInRange() {
        val r = Random(13)
        repeat(400) {
            val sa = r.nextFloat()
            val da = r.nextFloat()
            val src = floatArrayOf(r.nextFloat() * sa, r.nextFloat() * sa, r.nextFloat() * sa, sa)
            val dst = floatArrayOf(r.nextFloat() * da, r.nextFloat() * da, r.nextFloat() * da, da)
            for (mode in CubismBlend.COLOR_MODES) for (alpha in CubismBlend.ALPHA_MODES) {
                val out = CubismBlend.composite(mode, alpha, src, dst)
                assertTrue("mode $mode/$alpha: ${out.toList()}", out.all { it in -1e-5f..1.00001f })
                if (mode != CubismBlend.COLOR_ADD_COMPATIBLE && mode != CubismBlend.COLOR_ADD_GLOW) {
                    assertTrue("mode $mode/$alpha premultiplied: ${out.toList()}", out.take(3).all { it <= out[3] + 1e-5f })
                }
            }
        }
    }

    @Test
    fun colorsAreAppliedAsInTheShader() {
        val out = CubismBlend.applyColors(floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f), floatArrayOf(1f, 0.5f, 0f, 1f), floatArrayOf(0f, 0f, 1f, 1f), 0.5f)
        assertColor(floatArrayOf(0.25f, 0.125f, 0.25f, 0.25f), out)
        // Neutral colors leave the texel as it is
        assertColor(floatArrayOf(0.3f, 0.2f, 0.1f, 0.4f),
            CubismBlend.applyColors(floatArrayOf(0.3f, 0.2f, 0.1f, 0.4f), floatArrayOf(1f, 1f, 1f, 1f), floatArrayOf(0f, 0f, 0f, 1f), 1f))
    }

    // ---- encoding --------------------------------------------------------------------------------

    @Test
    fun modesAreDecodedAndClassified() {
        val encoded = CubismBlend.encode(CubismBlend.COLOR_SCREEN, ALPHA_ATOP)
        assertEquals(10 or (1 shl 8), encoded)
        assertEquals(CubismBlend.COLOR_SCREEN, CubismBlend.colorMode(encoded))
        assertEquals(ALPHA_ATOP, CubismBlend.alphaMode(encoded))
        assertEquals(18, CubismBlend.COLOR_MODE_NAMES.size)
        assertEquals(5, CubismBlend.ALPHA_MODE_NAMES.size)
        // Pre-5.3 flag bits map to the compatible modes; unknown values to normal
        assertEquals(CubismBlend.COLOR_ADD_COMPATIBLE, CubismBlend.effectiveColorMode(0, CubismCoreModel.FLAG_BLEND_ADDITIVE))
        assertEquals(CubismBlend.COLOR_MULTIPLY_COMPATIBLE, CubismBlend.effectiveColorMode(0, CubismCoreModel.FLAG_BLEND_MULTIPLICATIVE))
        assertEquals(CubismBlend.COLOR_SCREEN, CubismBlend.effectiveColorMode(10, CubismCoreModel.FLAG_BLEND_ADDITIVE))
        assertEquals(CubismBlend.COLOR_NORMAL, CubismBlend.effectiveColorMode(77))
        assertEquals(ALPHA_OVER, CubismBlend.effectiveAlphaMode(9 shl 8))
        // Only normal-over and the compatible modes go without the backdrop
        assertFalse(CubismBlend.needsBackdrop(CubismBlend.COLOR_NORMAL, ALPHA_OVER))
        assertFalse(CubismBlend.needsBackdrop(CubismBlend.COLOR_ADD_COMPATIBLE, ALPHA_ATOP))
        assertFalse(CubismBlend.needsBackdrop(CubismBlend.COLOR_MULTIPLY_COMPATIBLE, ALPHA_OVER))
        assertTrue(CubismBlend.needsBackdrop(CubismBlend.COLOR_NORMAL, ALPHA_OUT))
        for (mode in 3..17) assertTrue(CubismBlend.needsBackdrop(mode, ALPHA_OVER))
    }

    private operator fun FloatArray.plus(alpha: Float): FloatArray = floatArrayOf(this[0], this[1], this[2], alpha)
}
