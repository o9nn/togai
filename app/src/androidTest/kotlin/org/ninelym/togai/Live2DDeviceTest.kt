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
        /** 8-bit output rounding plus shader arithmetic. */
        const val TOLERANCE = 4f / 255f

        /** Premultiplied source colors (bytes): saturated and semi-transparent, light and dark. */
        val SOURCES = listOf(intArrayOf(200, 60, 20, 220), intArrayOf(40, 90, 30, 128), intArrayOf(255, 255, 255, 255))

        /** Premultiplied backdrops: opaque and semi-transparent. */
        val BACKDROPS = listOf(intArrayOf(40, 120, 180, 255), intArrayOf(30, 60, 90, 128), intArrayOf(0, 0, 0, 0))
    }
}
