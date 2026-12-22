package org.ninelym.togai

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.animation.CubismBlend
import org.ninelym.animation.CubismBlendShader
import org.ninelym.animation.CubismCoreModel
import org.ninelym.animation.CubismReferenceRasterizer
import org.ninelym.animation.CubismRenderer
import org.ninelym.animation.Live2DAvatar
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Runs on a device or emulator: loads PurismCore's CC0 test model (packaged into the test APK from
 * app/src/test/resources/live2d) through the shipped libcubism-jni.so, and renders one frame
 * offscreen (EGL pbuffer) with [CubismRenderer], using a generated opaque white texture. Also
 * composites synthetic quads through [CubismBlendShader] — straight from a texture (drawable path)
 * and from an offscreen group texture with opacity and multiply/screen colors (group path) — for
 * every color and alpha blend mode, and compares the read-back pixels with [CubismBlend.composite].
 *
 * Textured rendering is checked against [CubismReferenceRasterizer] (an independent CPU renderer):
 * the CC0 model is drawn with [CubismReferenceRasterizer.orientationTexture] (four hue quadrants
 * and gradients, so a flipped or mirrored texture changes the colors) at its default pose and
 * with its head turned, and the GPU frame must match the reference, show the expected hues at
 * interior points, and match the flipped/mirrored-texture and mask-less references clearly worse
 * (negative controls proving the comparison can see those mistakes). The frames and references are
 * kept as PNGs in the app's external cache directory (live2d-textured/).
 */
@RunWith(AndroidJUnit4::class)
class Live2DDeviceTest {

    private val moc: ByteArray =
        Live2DDeviceTest::class.java.getResourceAsStream("/3d8e869a678a1dac.moc3")!!.use { it.readBytes() }

    @Test
    fun theTestModelLoadsAndDeformsOnTheDevice() {
        CubismCoreModel.load(moc).use { model ->
            assertEquals(32, model.state.parameterCount)
            assertEquals(29, model.drawableCount)
            val before = model.vertexPositions.copyOf()
            model.state.set("ParamAngleX", -30f)
            model.update()
            assertTrue(!before.contentEquals(model.vertexPositions))
        }
    }

    @Test
    fun aFrameIsRenderedOffscreen() {
        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "live2d-device-test").apply {
            deleteRecursively(); mkdirs()
        }
        File(dir, "test.moc3").writeBytes(moc)
        val white = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.WHITE) }
        File(dir, "texture.png").outputStream().use { white.compress(Bitmap.CompressFormat.PNG, 100, it) }
        File(dir, "test.model3.json").writeText("""{"Version":3,"FileReferences":{"Moc":"test.moc3","Textures":["texture.png"]}}""")
        val avatar = Live2DAvatar.load(File(dir, "test.model3.json"))
        val size = 256
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        assertTrue(EGL14.eglInitialize(display, version, 0, version, 1))
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        EGL14.eglChooseConfig(
            display,
            intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_NONE
            ), 0, configs, 0, 1, count, 0
        )
        assertTrue(count[0] > 0)
        val context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        val surface = EGL14.eglCreatePbufferSurface(display, configs[0], intArrayOf(EGL14.EGL_WIDTH, size, EGL14.EGL_HEIGHT, size, EGL14.EGL_NONE), 0)
        assertTrue(EGL14.eglMakeCurrent(display, surface, surface, context))
        try {
            var error: String? = null
            val renderer = CubismRenderer(avatar, floatArrayOf(0f, 0f, 0f, 1f)) { error = it }
            renderer.onSurfaceCreated(null, null)
            renderer.onSurfaceChanged(null, size, size)
            renderer.onDrawFrame(null)
            renderer.onDrawFrame(null)
            assertEquals(null, error)
            val pixels = ByteBuffer.allocateDirect(size * size * 4).order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(0, 0, size, size, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
            var lit = 0
            for (i in 0 until size * size) if (pixels.get(i * 4).toInt() and 0xff > 16) lit++
            // The white model covers part of the black background, not all of it
            assertTrue("lit pixels: $lit", lit > size * size / 50 && lit < size * size)
        } finally {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
            avatar.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun aTexturedFrameMatchesTheCpuReference() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.externalCacheDir ?: context.cacheDir, "live2d-textured").apply { deleteRecursively(); mkdirs() }
        File(dir, "test.moc3").writeBytes(moc)
        val texture = CubismReferenceRasterizer.orientationTexture(256)
        savePng(texture.argb, texture.width, File(dir, "texture.png"))
        File(dir, "test.model3.json").writeText("""{"Version":3,"FileReferences":{"Moc":"test.moc3","Textures":["texture.png"]}}""")
        val avatar = Live2DAvatar.load(File(dir, "test.model3.json"))
        val size = 512
        val report = StringBuilder()
        val failures = ArrayList<String>()
        try {
            withGl(size) {
                for ((pose, parameters) in listOf("default" to emptyList(), "angle_x_-30" to listOf("ParamAngleX" to -30f))) {
                    val state = avatar.core.state
                    state.reset()
                    parameters.forEach { (id, value) -> assertTrue(state.set(id, value)) }
                    state.saveParameters()
                    var error: String? = null
                    val renderer = CubismRenderer(avatar, floatArrayOf(0f, 0f, 0f, 1f)) { error = it }
                    renderer.onSurfaceCreated(null, null)
                    renderer.onSurfaceChanged(null, size, size)
                    renderer.onDrawFrame(null)
                    renderer.onDrawFrame(null)
                    assertEquals(null, error)
                    val gpu = readFrame(size)
                    assertEquals(GLES20.GL_NO_ERROR, GLES20.glGetError())
                    // The reference draws the same deformed frame the renderer just drew
                    val frame = CubismReferenceRasterizer.Frame.of(avatar.core)
                    val rasterizer = CubismReferenceRasterizer()
                    val reference = rasterizer.render(frame, listOf(texture), size, size)
                    val flipped = rasterizer.render(frame, listOf(texture.flippedVertically()), size, size)
                    val mirrored = rasterizer.render(frame, listOf(texture.flippedHorizontally()), size, size)
                    val unmasked = rasterizer.render(frame.withoutMasks(), listOf(texture), size, size)
                    val inverted = rasterizer.render(frame.withInvertedMasks(), listOf(texture), size, size)
                    savePng(gpu, size, File(dir, "gpu_$pose.png"))
                    savePng(reference, size, File(dir, "reference_$pose.png"))
                    savePng(flipped, size, File(dir, "reference_flipped_$pose.png"))
                    savePng(diffImage(gpu, reference), size, File(dir, "diff_$pose.png"))

                    val model = gpu.indices.filter { gpu[it] and 0xffffff != 0 || reference[it] and 0xffffff != 0 }
                    val match = matching(gpu, reference, gpu.indices)
                    val modelMatch = matching(gpu, reference, model)
                    val flippedMatch = matching(gpu, flipped, gpu.indices)
                    val mirroredMatch = matching(gpu, mirrored, gpu.indices)
                    val orientation = orientationPoints(reference)
                    val hues = orientation.mapNotNull { hue(reference[it]) }.toSet()
                    val orientationOk = orientation.count { hue(gpu[it]) == hue(reference[it]) && within(gpu[it], reference[it], TEXTURE_TOLERANCE) }
                    val flipChangesHue = orientation.count { hue(flipped[it]) != hue(reference[it]) }
                    val maskRegion = gpu.indices.filter { distance(reference[it], unmasked[it]) > MASK_DISTANCE }
                    val maskCloser = maskRegion.count { distance(gpu[it], reference[it]) < distance(gpu[it], unmasked[it]) }
                    val invertRegion = gpu.indices.filter { distance(reference[it], inverted[it]) > MASK_DISTANCE }
                    val invertCloser = invertRegion.count { distance(gpu[it], reference[it]) < distance(gpu[it], inverted[it]) }
                    report.append("$pose: match ${pct(match)} (model pixels ${model.size}, ${pct(modelMatch)}); ")
                        .append("flipped texture ${pct(flippedMatch)}, mirrored ${pct(mirroredMatch)}; ")
                        .append("orientation points ${orientation.size} hues ${hues.sorted()} ok $orientationOk, flip changes hue at $flipChangesHue; ")
                        .append("mask region ${maskRegion.size} closer to masked $maskCloser; inverted-mask region ${invertRegion.size} closer $invertCloser\n")

                    fun check(ok: Boolean, what: String) { if (!ok) failures += "$pose: $what" }
                    check(match >= 0.98, "only ${pct(match)} of the pixels match the reference")
                    check(modelMatch >= 0.97, "only ${pct(modelMatch)} of the model's pixels match the reference")
                    check(flippedMatch < 0.98 && flippedMatch < match - 0.05, "a vertically flipped texture is not detected (${pct(flippedMatch)})")
                    check(mirroredMatch < 0.98 && mirroredMatch < match - 0.05, "a mirrored texture is not detected (${pct(mirroredMatch)})")
                    check(hues.size >= 3, "the orientation points show only the hues $hues")
                    check(orientationOk == orientation.size, "only $orientationOk of ${orientation.size} orientation points show the reference's hue")
                    check(flipChangesHue * 2 >= orientation.size, "flipping changes the hue at only $flipChangesHue of ${orientation.size} orientation points")
                    check(maskRegion.size >= 50 && maskCloser * 10 >= maskRegion.size * 8,
                        "the clipping masks are not visible: ${maskRegion.size} pixels, $maskCloser closer to the masked reference")
                    check(invertRegion.size >= 50 && invertCloser * 10 >= invertRegion.size * 8,
                        "the mask direction is not visible: ${invertRegion.size} pixels, $invertCloser closer to the reference")
                }
            }
        } finally {
            avatar.close()
            File(dir, "report.txt").writeText(report.toString() + failures.joinToString("\n"))
            android.util.Log.i("Live2DDeviceTest", "textured frames in $dir:\n$report")
        }
        assertTrue(report.toString() + failures.joinToString("\n"), failures.isEmpty())
    }

    /** The bound framebuffer's [size]² pixels as ARGB ints, top row first. */
    private fun readFrame(size: Int): IntArray {
        val pixels = ByteBuffer.allocateDirect(size * size * 4).order(ByteOrder.nativeOrder())
        GLES20.glReadPixels(0, 0, size, size, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
        return IntArray(size * size) { k ->
            val p = ((size - 1 - k / size) * size + k % size) * 4
            fun byte(c: Int) = pixels.get(p + c).toInt() and 0xff
            (byte(3) shl 24) or (byte(0) shl 16) or (byte(1) shl 8) or byte(2)
        }
    }

    private fun channel(c: Int, i: Int) = (c shr (16 - 8 * i)) and 0xff

    private fun within(a: Int, b: Int, tolerance: Int) = (0..3).all { kotlin.math.abs(((a ushr (8 * it)) and 0xff) - ((b ushr (8 * it)) and 0xff)) <= tolerance }

    private fun distance(a: Int, b: Int) = (0..2).sumOf { kotlin.math.abs(channel(a, it) - channel(b, it)) }

    private fun matching(a: IntArray, b: IntArray, pixels: Iterable<Int>): Double {
        val list = pixels.toList()
        return if (list.isEmpty()) 1.0 else list.count { within(a[it], b[it], PIXEL_TOLERANCE) }.toDouble() / list.size
    }

    private fun pct(f: Double) = "%.2f%%".format(f * 100)

    /** Which quadrant hue of the orientation texture [c] shows: R, G, B, Y, or null. */
    private fun hue(c: Int): Char? {
        val r = channel(c, 0)
        val g = channel(c, 1)
        val b = channel(c, 2)
        return when {
            maxOf(r, g, b) < 60 -> null
            r > 2 * g && r > 2 * b -> 'R'
            g > 2 * r && g > 2 * b -> 'G'
            b > 2 * r && b > 2 * g -> 'B'
            r > 2 * b && g > 2 * b && minOf(r, g) * 10 > maxOf(r, g) * 7 -> 'Y'
            else -> null
        }
    }

    /**
     * Up to 6 interior points per hue of [reference] (the reference is flat around them, so edges
     * and sampling differences do not matter there), spread over the image.
     */
    private fun orientationPoints(reference: IntArray): List<Int> {
        val size = kotlin.math.sqrt(reference.size.toDouble()).toInt()
        val byHue = HashMap<Char, ArrayList<Int>>()
        for (y in 4 until size - 4 step 3) for (x in 4 until size - 4 step 3) {
            val c = reference[y * size + x]
            val h = hue(c) ?: continue
            var flat = true
            for (dy in -3..3) for (dx in -3..3) if (!within(reference[(y + dy) * size + x + dx], c, 6)) flat = false
            if (flat) byHue.getOrPut(h) { ArrayList() } += y * size + x
        }
        return byHue.values.flatMap { list -> List(minOf(6, list.size)) { list[it * list.size / minOf(6, list.size)] } }
    }

    /** |a − b| per channel, ×4, opaque: where the GPU and the reference disagree. */
    private fun diffImage(a: IntArray, b: IntArray) = IntArray(a.size) { i ->
        var out = 0xff shl 24
        for (c in 0..2) out = out or (minOf(255, 4 * kotlin.math.abs(channel(a[i], c) - channel(b[i], c))) shl (16 - 8 * c))
        out
    }

    private fun savePng(argb: IntArray, width: Int, file: File) {
        val bitmap = Bitmap.createBitmap(argb, width, argb.size / width, Bitmap.Config.ARGB_8888)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    /** Runs [block] with a current ES 2.0 context on a [size]² pbuffer, then tears it down. */
    private fun withGl(size: Int, block: () -> Unit) {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        assertTrue(EGL14.eglInitialize(display, version, 0, version, 1))
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        EGL14.eglChooseConfig(
            display,
            intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_NONE
            ), 0, configs, 0, 1, count, 0
        )
        assertTrue(count[0] > 0)
        val context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        val surface = EGL14.eglCreatePbufferSurface(display, configs[0], intArrayOf(EGL14.EGL_WIDTH, size, EGL14.EGL_HEIGHT, size, EGL14.EGL_NONE), 0)
        assertTrue(EGL14.eglMakeCurrent(display, surface, surface, context))
        try {
            block()
        } finally {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
    }

    private fun clear(rgba: IntArray) {
        GLES20.glClearColor(rgba[0] / 255f, rgba[1] / 255f, rgba[2] / 255f, rgba[3] / 255f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    }

    private fun readPixel(x: Int, y: Int): FloatArray {
        val pixel = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        GLES20.glReadPixels(x, y, 1, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixel)
        return FloatArray(4) { (pixel.get(it).toInt() and 0xff) / 255f }
    }

    private fun assertPixel(what: String, expected: FloatArray, actual: FloatArray) {
        for (c in 0..3) {
            assertTrue(
                "$what: expected ${expected.toList()}, got ${actual.toList()}",
                kotlin.math.abs(expected[c] - actual[c]) <= TOLERANCE
            )
        }
    }

    @Test
    fun theBlendShaderMatchesTheKotlinReferenceForEveryMode() {
        val size = 8
        withGl(size) {
            val shader = CubismBlendShader().apply { create(); resize(size, size, backdrop = true) }
            val targetTexture = CubismBlendShader.createTargetTexture(size, size)
            val target = CubismBlendShader.createFramebuffer(targetTexture)
            val groupTexture = CubismBlendShader.createTargetTexture(size, size)
            val group = CubismBlendShader.createFramebuffer(groupTexture)
            val sourceTexture = IntArray(1).also { GLES20.glGenTextures(1, it, 0) }[0]
            val white = floatArrayOf(1f, 1f, 1f, 1f)
            val black = floatArrayOf(0f, 0f, 0f, 0f)
            val multiply = floatArrayOf(1f, 0.6f, 0.4f, 1f)
            val screen = floatArrayOf(0.1f, 0.2f, 0f, 1f)
            var compared = 0
            for (src in SOURCES) for (dst in BACKDROPS) {
                val srcF = FloatArray(4) { src[it] / 255f }
                val dstF = FloatArray(4) { dst[it] / 255f }
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, sourceTexture)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                val texel = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()).apply {
                    src.forEach { put(it.toByte()) }; position(0)
                }
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, texel)
                for (color in CubismBlend.COLOR_MODES) for (alpha in CubismBlend.ALPHA_MODES) {
                    val name = "${CubismBlend.COLOR_MODE_NAMES[color]}/${CubismBlend.ALPHA_MODE_NAMES[alpha]} src=${src.toList()} dst=${dst.toList()}"

                    // Drawable path: a textured quad straight onto the backdrop
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, target)
                    GLES20.glViewport(0, 0, size, size)
                    clear(dst)
                    shader.copyBackdrop()
                    shader.use(CubismBlendShader.IDENTITY, sourceTexture, CubismBlendShader.SOURCE_UV, color, alpha, 1f, white, black)
                    shader.drawFullTarget()
                    assertPixel("drawable $name", CubismBlend.composite(color, alpha, srcF, dstF), readPixel(size / 2, size / 2))

                    // Offscreen path: the source drawn into a group texture, composited with opacity and colors
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, group)
                    clear(src)
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, target)
                    clear(dst)
                    shader.copyBackdrop()
                    shader.use(CubismBlendShader.IDENTITY, groupTexture, CubismBlendShader.SOURCE_TARGET, color, alpha, 0.8f, multiply, screen)
                    shader.drawFullTarget()
                    val colored = CubismBlend.applyColors(srcF, multiply, screen, 0.8f)
                    assertPixel("offscreen $name", CubismBlend.composite(color, alpha, colored, dstF), readPixel(1, size - 2))
                    compared += 2
                }

                // The fixed-function path of normal and the compatible modes gives the same result
                for (color in listOf(CubismBlend.COLOR_NORMAL, CubismBlend.COLOR_ADD_COMPATIBLE, CubismBlend.COLOR_MULTIPLY_COMPATIBLE)) {
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, target)
                    clear(dst)
                    shader.use(CubismBlendShader.IDENTITY, sourceTexture, CubismBlendShader.SOURCE_UV, CubismBlendShader.DIRECT,
                        CubismBlend.ALPHA_OVER, 1f, white, black, directBlend = color)
                    shader.drawFullTarget()
                    assertPixel("fixed-function ${CubismBlend.COLOR_MODE_NAMES[color]}",
                        CubismBlend.composite(color, CubismBlend.ALPHA_OVER, srcF, dstF), readPixel(size / 2, size / 2))
                    compared++
                }
            }
            assertEquals(GLES20.GL_NO_ERROR, GLES20.glGetError())
            assertEquals(SOURCES.size * BACKDROPS.size * (2 * 18 * 5 + 3), compared)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glDeleteFramebuffers(2, intArrayOf(target, group), 0)
            GLES20.glDeleteTextures(3, intArrayOf(targetTexture, groupTexture, sourceTexture), 0)
            shader.release()
        }
    }

    private companion object {
        /** Per-channel tolerance of the textured-frame comparison (edges, rasterization and filtering details). */
        const val PIXEL_TOLERANCE = 24

        /** Per-channel tolerance at the orientation points (flat texture regions). */
        const val TEXTURE_TOLERANCE = 12

        /** Summed RGB difference that makes a pixel part of the masks' (or inverted masks') region. */
        const val MASK_DISTANCE = 24

        /** 8-bit output rounding plus shader arithmetic. */
        const val TOLERANCE = 4f / 255f

        /** Premultiplied source colors (bytes): saturated and semi-transparent, light and dark. */
        val SOURCES = listOf(intArrayOf(200, 60, 20, 220), intArrayOf(40, 90, 30, 128), intArrayOf(255, 255, 255, 255))

        /** Premultiplied backdrops: opaque and semi-transparent. */
        val BACKDROPS = listOf(intArrayOf(40, 120, 180, 255), intArrayOf(30, 60, 90, 128), intArrayOf(0, 0, 0, 0))
    }
}
