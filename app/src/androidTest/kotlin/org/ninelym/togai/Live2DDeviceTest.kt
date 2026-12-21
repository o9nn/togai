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
import org.ninelym.animation.CubismCoreModel
import org.ninelym.animation.CubismRenderer
import org.ninelym.animation.Live2DAvatar
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Runs on a device or emulator: loads PurismCore's CC0 test model (packaged into the test APK from
 * app/src/test/resources/live2d) through the shipped libcubism-jni.so, and renders one frame
 * offscreen (EGL pbuffer) with [CubismRenderer], using a generated opaque white texture.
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
}
