package org.ninelym.animation

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Draws a [Live2DAvatar] with OpenGL ES 2.0 (a [GLSurfaceView.Renderer]): every frame it advances
 * the animation by the elapsed time, then draws the drawables in render order with their textures,
 * opacity, multiply/screen colors, blend mode (normal, additive, multiplicative) and backface
 * culling (unless double-sided). Clipped drawables are drawn through a mask texture: the mask
 * drawables are rendered into an offscreen texture (alpha only) and the clipped drawable is
 * multiplied by it (or by its inverse for inverted masks).
 *
 * The model's canvas is fitted into the view, centred, keeping its aspect ratio; [viewToModel]
 * converts touch positions for hit testing. Textures are decoded here (premultiplied alpha). A
 * failure (missing or undecodable texture, shader error) is reported once through [onError] and the
 * view then shows only the background.
 */
class CubismRenderer(
    private val avatar: Live2DAvatar,
    /** Background color (RGBA, 0-1). */
    @Volatile var background: FloatArray = floatArrayOf(0f, 0f, 0f, 1f),
    private val onError: (String) -> Unit = {}
) : GLSurfaceView.Renderer {

    private val core = avatar.core
    private var program = 0
    private var maskProgram = 0
    private var textures = IntArray(0)
    private var maskFramebuffer = 0
    private var maskTexture = 0
    private var width = 1
    private var height = 1
    private var lastFrameNanos = 0L
    @Volatile private var failed = false

    // Model → clip space; written on the GL thread, read for touch conversion
    @Volatile private var scale = 1f
    @Volatile private var centerX = 0f
    @Volatile private var centerY = 0f
    private val mvp = FloatArray(16)

    private val positionBuffer: FloatBuffer = floatBuffer(core.totalVertices * 2)
    private val uvBuffer: FloatBuffer = floatBuffer(core.uvs.size).apply { put(core.uvs); position(0) }
    private val indexBuffers: List<ShortBuffer> = core.indices.map { idx ->
        ByteBuffer.allocateDirect(idx.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer().apply { put(idx); position(0) }
    }
    private val drawOrder = IntArray(core.drawableCount)

    // Uniform/attribute locations
    private var aPos = 0
    private var aUv = 0
    private var uMvp = 0
    private var uTex = 0
    private var uOpacity = 0
    private var uMultiply = 0
    private var uScreen = 0
    private var uMask = 0
    private var uMaskMode = 0
    private var uViewport = 0
    private var mPos = 0
    private var mUv = 0
    private var mMvp = 0
    private var mTex = 0

    /** Converts a point of the view ([x], [y] in pixels, y down) to model space (y up). */
    fun viewToModel(x: Float, y: Float): Pair<Float, Float> =
        ((x - width / 2f) / scale + centerX) to ((height / 2f - y) / scale + centerY)

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        failed = false
        lastFrameNanos = 0L
        try {
            program = link(VERTEX_SHADER, FRAGMENT_SHADER)
            maskProgram = link(VERTEX_SHADER, MASK_FRAGMENT_SHADER)
            aPos = GLES20.glGetAttribLocation(program, "a_pos")
            aUv = GLES20.glGetAttribLocation(program, "a_uv")
            uMvp = GLES20.glGetUniformLocation(program, "u_mvp")
            uTex = GLES20.glGetUniformLocation(program, "u_tex")
            uOpacity = GLES20.glGetUniformLocation(program, "u_opacity")
            uMultiply = GLES20.glGetUniformLocation(program, "u_multiply")
            uScreen = GLES20.glGetUniformLocation(program, "u_screen")
            uMask = GLES20.glGetUniformLocation(program, "u_mask")
            uMaskMode = GLES20.glGetUniformLocation(program, "u_mask_mode")
            uViewport = GLES20.glGetUniformLocation(program, "u_viewport")
            mPos = GLES20.glGetAttribLocation(maskProgram, "a_pos")
            mUv = GLES20.glGetAttribLocation(maskProgram, "a_uv")
            mMvp = GLES20.glGetUniformLocation(maskProgram, "u_mvp")
            mTex = GLES20.glGetUniformLocation(maskProgram, "u_tex")
            textures = loadTextures()
            maskFramebuffer = 0
            maskTexture = 0
        } catch (e: Exception) {
            fail(e.message ?: e.javaClass.simpleName)
        }
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        width = maxOf(1, w)
        height = maxOf(1, h)
        GLES20.glViewport(0, 0, width, height)
        val canvas = core.canvas
        scale = minOf(width / canvas.width, height / canvas.height)
        centerX = (canvas.left + canvas.right) / 2f
        centerY = (canvas.top + canvas.bottom) / 2f
        // Column-major: clip = (model − centre) × scale × 2 / size
        mvp.fill(0f)
        mvp[0] = 2f * scale / width
        mvp[5] = 2f * scale / height
        mvp[10] = 1f
        mvp[12] = -centerX * mvp[0]
        mvp[13] = -centerY * mvp[5]
        mvp[15] = 1f
        if (!failed) createMaskTarget()
    }

    override fun onDrawFrame(gl: GL10?) {
        val bg = background
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(bg[0], bg[1], bg[2], bg[3])
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        if (failed) return
        val now = System.nanoTime()
        val dt = if (lastFrameNanos == 0L) 0f else (now - lastFrameNanos) / 1e9f
        lastFrameNanos = now
        try {
            synchronized(avatar) {
                if (avatar.update(dt)) drawModel()
            }
        } catch (e: Exception) {
            fail(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun drawModel() {
        positionBuffer.position(0)
        positionBuffer.put(core.vertexPositions)
        positionBuffer.position(0)
        for (i in 0 until core.drawableCount) {
            val order = core.renderOrders[i]
            if (order in drawOrder.indices) drawOrder[order] = i
        }
        val modelOpacity = avatar.core.state.opacity
        var currentMask: IntArray? = null
        GLES20.glFrontFace(GLES20.GL_CCW)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        for (i in drawOrder) {
            if (!core.isVisible(i) || core.opacities[i] * modelOpacity <= 0.001f || core.indices[i].isEmpty()) continue
            val masks = core.masks[i]
            val masked = masks.isNotEmpty() && maskFramebuffer != 0
            if (masked && (currentMask == null || !currentMask.contentEquals(masks))) {
                renderMask(masks)
                currentMask = masks
            }
            drawDrawable(i, masked, modelOpacity)
        }
        GLES20.glDisable(GLES20.GL_CULL_FACE)
    }

    private fun bindGeometry(drawable: Int, posAttr: Int, uvAttr: Int) {
        val first = core.vertexOffsets[drawable] * 2
        positionBuffer.position(first)
        GLES20.glVertexAttribPointer(posAttr, 2, GLES20.GL_FLOAT, false, 0, positionBuffer)
        GLES20.glEnableVertexAttribArray(posAttr)
        uvBuffer.position(first)
        GLES20.glVertexAttribPointer(uvAttr, 2, GLES20.GL_FLOAT, false, 0, uvBuffer)
        GLES20.glEnableVertexAttribArray(uvAttr)
    }

    private fun renderMask(masks: IntArray) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, maskFramebuffer)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glDisable(GLES20.GL_CULL_FACE)
        GLES20.glUseProgram(maskProgram)
        GLES20.glUniformMatrix4fv(mMvp, 1, false, mvp, 0)
        GLES20.glUniform1i(mTex, 0)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        for (m in masks) {
            if (m !in 0 until core.drawableCount || core.indices[m].isEmpty()) continue
            bindGeometry(m, mPos, mUv)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[core.textureIndices[m]])
            val idx = indexBuffers[m]
            idx.position(0)
            GLES20.glDrawElements(GLES20.GL_TRIANGLES, core.indices[m].size, GLES20.GL_UNSIGNED_SHORT, idx)
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, width, height)
    }

    private fun drawDrawable(i: Int, masked: Boolean, modelOpacity: Float) {
        GLES20.glUseProgram(program)
        GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
        bindGeometry(i, aPos, aUv)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[core.textureIndices[i]])
        GLES20.glUniform1i(uTex, 0)
        GLES20.glUniform1f(uOpacity, core.opacities[i] * modelOpacity)
        GLES20.glUniform4f(uMultiply, core.multiplyColors[i * 4], core.multiplyColors[i * 4 + 1], core.multiplyColors[i * 4 + 2], 1f)
        GLES20.glUniform4f(uScreen, core.screenColors[i * 4], core.screenColors[i * 4 + 1], core.screenColors[i * 4 + 2], 1f)
        val flags = core.constantFlags[i].toInt()
        if (masked) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexture)
            GLES20.glUniform1i(uMask, 1)
            GLES20.glUniform1i(uMaskMode, if (flags and CubismCoreModel.FLAG_INVERTED_MASK != 0) 2 else 1)
            GLES20.glUniform2f(uViewport, width.toFloat(), height.toFloat())
        } else {
            GLES20.glUniform1i(uMaskMode, 0)
        }
        if (flags and CubismCoreModel.FLAG_DOUBLE_SIDED != 0) {
            GLES20.glDisable(GLES20.GL_CULL_FACE)
        } else {
            GLES20.glEnable(GLES20.GL_CULL_FACE)
            GLES20.glCullFace(GLES20.GL_BACK)
        }
        when (blendKind(core.blendModes[i], flags)) {
            BlendKind.ADDITIVE -> GLES20.glBlendFuncSeparate(GLES20.GL_ONE, GLES20.GL_ONE, GLES20.GL_ZERO, GLES20.GL_ONE)
            BlendKind.MULTIPLICATIVE -> GLES20.glBlendFuncSeparate(GLES20.GL_DST_COLOR, GLES20.GL_ONE_MINUS_SRC_ALPHA, GLES20.GL_ZERO, GLES20.GL_ONE)
            BlendKind.NORMAL -> GLES20.glBlendFuncSeparate(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA, GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        }
        val idx = indexBuffers[i]
        idx.position(0)
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, core.indices[i].size, GLES20.GL_UNSIGNED_SHORT, idx)
    }

    private fun createMaskTarget() {
        if (core.masks.none { it.isNotEmpty() }) return
        if (maskTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(maskTexture), 0)
        if (maskFramebuffer != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(maskFramebuffer), 0)
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        maskTexture = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexture)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glGenFramebuffers(1, ids, 0)
        maskFramebuffer = ids[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, maskFramebuffer)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, maskTexture, 0)
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) fail("The clipping-mask framebuffer is incomplete (status 0x${Integer.toHexString(status)})")
    }

    private fun loadTextures(): IntArray {
        val files = avatar.settings.textures.map { avatar.settings.resolve(avatar.modelDir, it) }
        val needed = (core.textureIndices.maxOrNull() ?: -1) + 1
        if (needed > files.size) throw IllegalStateException("The model uses $needed textures but its settings list ${files.size}")
        val ids = IntArray(files.size)
        GLES20.glGenTextures(ids.size, ids, 0)
        val maxSize = IntArray(1).also { GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, it, 0) }[0].coerceAtLeast(1024)
        files.forEachIndexed { i, file -> upload(ids[i], decode(file, maxSize)) }
        return ids
    }

    private fun decode(file: File, maxSize: Int): Bitmap {
        if (!file.isFile) throw IllegalStateException("Texture ${file.name} is missing")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0) throw IllegalStateException("Texture ${file.name} is not an image Android can decode")
        var sample = 1
        while (bounds.outWidth / sample > maxSize || bounds.outHeight / sample > maxSize) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPremultiplied = true
        }
        return BitmapFactory.decodeFile(file.path, options) ?: throw IllegalStateException("Texture ${file.name} could not be decoded")
    }

    private fun upload(id: Int, bitmap: Bitmap) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
        val powerOfTwo = bitmap.width and (bitmap.width - 1) == 0 && bitmap.height and (bitmap.height - 1) == 0
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, if (powerOfTwo) GLES20.GL_LINEAR_MIPMAP_LINEAR else GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        // Android bitmaps hold premultiplied alpha, and GLUtils uploads them as they are
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        if (powerOfTwo) GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
        bitmap.recycle()
    }

    private fun fail(message: String) {
        if (failed) return
        failed = true
        Log.e(TAG, "Live2D rendering stopped: $message")
        onError(message)
    }

    /** How a drawable's color is combined with what is behind it. */
    enum class BlendKind {
        /** Source over. */
        NORMAL,
        /** Added to the background. */
        ADDITIVE,
        /** Multiplied with the background. */
        MULTIPLICATIVE
    }

    companion object {
        private const val TAG = "CubismRenderer"

        /**
         * The blend this renderer uses for a drawable with color blend mode [blendMode] (low 8 bits)
         * and constant [flags]: additive and multiplicative modes (5.3 and compatibility modes, or
         * the pre-5.3 flag bits) blend so; every other mode is drawn as normal blending (listed in
         * [Live2DAvatar.limitations]).
         */
        fun blendKind(blendMode: Int, flags: Int): BlendKind = when (blendMode and 0xff) {
            CubismCoreModel.BLEND_ADD, CubismCoreModel.BLEND_ADD_COMPATIBLE -> BlendKind.ADDITIVE
            CubismCoreModel.BLEND_MULTIPLY, CubismCoreModel.BLEND_MULTIPLY_COMPATIBLE -> BlendKind.MULTIPLICATIVE
            CubismCoreModel.BLEND_NORMAL -> when {
                flags and CubismCoreModel.FLAG_BLEND_ADDITIVE != 0 -> BlendKind.ADDITIVE
                flags and CubismCoreModel.FLAG_BLEND_MULTIPLICATIVE != 0 -> BlendKind.MULTIPLICATIVE
                else -> BlendKind.NORMAL
            }
            else -> BlendKind.NORMAL
        }

        private fun floatBuffer(size: Int): FloatBuffer =
            ByteBuffer.allocateDirect(maxOf(size, 1) * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

        private fun compile(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) {
                val log = GLES20.glGetShaderInfoLog(shader)
                GLES20.glDeleteShader(shader)
                throw IllegalStateException("Shader compilation failed: $log")
            }
            return shader
        }

        private fun link(vertex: String, fragment: String): Int {
            val program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, compile(GLES20.GL_VERTEX_SHADER, vertex))
            GLES20.glAttachShader(program, compile(GLES20.GL_FRAGMENT_SHADER, fragment))
            GLES20.glLinkProgram(program)
            val ok = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) throw IllegalStateException("Shader link failed: ${GLES20.glGetProgramInfoLog(program)}")
            return program
        }

        // Model UVs have v pointing up; Android bitmaps are uploaded top row first
        private const val VERTEX_SHADER = """
            attribute vec2 a_pos;
            attribute vec2 a_uv;
            uniform mat4 u_mvp;
            varying vec2 v_uv;
            void main() {
                gl_Position = u_mvp * vec4(a_pos, 0.0, 1.0);
                v_uv = vec2(a_uv.x, 1.0 - a_uv.y);
            }
        """

        // Premultiplied texel × multiply color, then screen color, × opacity, × clipping mask
        private const val FRAGMENT_SHADER = """
            precision mediump float;
            varying vec2 v_uv;
            uniform sampler2D u_tex;
            uniform sampler2D u_mask;
            uniform float u_opacity;
            uniform vec4 u_multiply;
            uniform vec4 u_screen;
            uniform int u_mask_mode;
            uniform vec2 u_viewport;
            void main() {
                vec4 c = texture2D(u_tex, v_uv);
                vec3 rgb = c.rgb * u_multiply.rgb;
                rgb = rgb + u_screen.rgb * c.a - rgb * u_screen.rgb;
                vec4 color = vec4(rgb, c.a) * u_opacity;
                if (u_mask_mode > 0) {
                    float m = texture2D(u_mask, gl_FragCoord.xy / u_viewport).a;
                    if (u_mask_mode == 2) m = 1.0 - m;
                    color *= m;
                }
                gl_FragColor = color;
            }
        """

        private const val MASK_FRAGMENT_SHADER = """
            precision mediump float;
            varying vec2 v_uv;
            uniform sampler2D u_tex;
            void main() {
                gl_FragColor = vec4(0.0, 0.0, 0.0, texture2D(u_tex, v_uv).a);
            }
        """
    }
}
