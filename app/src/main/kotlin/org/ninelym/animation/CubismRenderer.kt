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
 * opacity, multiply/screen colors, blend mode and backface culling (unless double-sided). Clipped
 * drawables are drawn through a mask texture: the mask drawables are rendered into an offscreen
 * texture (alpha only) and the clipped drawable is multiplied by it (or by its inverse for inverted
 * masks).
 *
 * Blend modes ([CubismBlend]): normal and the pre-5.3 additive/multiplicative modes use
 * fixed-function blending; every other Cubism 5.3 color mode (add, add glow, darken, multiply,
 * color/linear burn, lighten, screen, color dodge, overlay, soft/hard/linear light, hue, color) and
 * every alpha mode (over, atop, out, conjoint/disjoint over) is composited in the fragment shader
 * ([CubismBlendShader]) against a copy of the backdrop taken just before the draw.
 *
 * Offscreen groups (Cubism 5.3, [CubismRenderPlan]): a group's contents are drawn into a texture of
 * their own (cleared to transparent, one per nesting level), which is then composited onto the
 * target below with the group's blend mode, opacity, multiply/screen colors and masks, limited to
 * the contents' bounding box. Models using advanced modes or groups are drawn into an RGBA texture
 * first (so the backdrop can be copied whatever the window's pixel format) and then copied to the
 * view.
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
    private val plan = core.renderPlan
    private val shader = CubismBlendShader()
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

    /** Draw steps of the current frame (see [CubismRenderPlan.sequence]). */
    private val steps = IntArray(core.drawableCount + 2 * core.offscreenCount)

    /** True when some drawable or group needs its backdrop in the shader. */
    private val usesBackdrop: Boolean =
        (0 until core.drawableCount).any {
            val flags = core.constantFlags[it].toInt()
            CubismBlend.needsBackdrop(CubismBlend.effectiveColorMode(core.blendModes[it], flags), CubismBlend.effectiveAlphaMode(core.blendModes[it]))
        } || (0 until core.offscreenCount).any {
            CubismBlend.needsBackdrop(CubismBlend.effectiveColorMode(core.offscreenBlendModes[it]), CubismBlend.effectiveAlphaMode(core.offscreenBlendModes[it]))
        }

    /** True when the model is drawn into [rootTexture] first (advanced modes or offscreen groups). */
    private val composited: Boolean = usesBackdrop || core.offscreenCount > 0

    // Targets: the root texture (when composited) and one texture per group nesting level
    private var rootTexture = 0
    private var rootFramebuffer = 0
    private var groupTextures = IntArray(0)
    private var groupFramebuffers = IntArray(0)
    private var depth = 0
    private var currentFramebuffer = 0

    // Pixel bounding boxes (x0, y0, x1, y1) of what was drawn at each nesting level, and of the last drawable
    private val levelBounds = FloatArray((plan.maxDepth + 1) * 4)
    private val drawableBounds = FloatArray(4)

    // Mask program locations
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
        // A new context: every GL object of the old one is gone
        maskFramebuffer = 0
        maskTexture = 0
        rootTexture = 0
        rootFramebuffer = 0
        groupTextures = IntArray(0)
        groupFramebuffers = IntArray(0)
        try {
            shader.create()
            maskProgram = CubismBlendShader.link(CubismBlendShader.VERTEX_SHADER, MASK_FRAGMENT_SHADER)
            mPos = GLES20.glGetAttribLocation(maskProgram, "a_pos")
            mUv = GLES20.glGetAttribLocation(maskProgram, "a_uv")
            mMvp = GLES20.glGetUniformLocation(maskProgram, "u_mvp")
            mTex = GLES20.glGetUniformLocation(maskProgram, "u_tex")
            textures = loadTextures()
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
        if (failed) return
        try {
            createMaskTarget()
            createCompositingTargets()
        } catch (e: Exception) {
            fail(e.message ?: e.javaClass.simpleName)
        }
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
                if (avatar.update(dt)) drawModel(bg)
            }
        } catch (e: Exception) {
            fail(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun bindTarget(framebuffer: Int) {
        currentFramebuffer = framebuffer
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer)
        GLES20.glViewport(0, 0, width, height)
    }

    private fun drawModel(bg: FloatArray) {
        positionBuffer.position(0)
        positionBuffer.put(core.vertexPositions)
        positionBuffer.position(0)
        val modelOpacity = core.state.opacity
        val count = plan.sequence(core.renderOrders, core.offscreenRenderOrders, steps)
        depth = 0
        resetBounds(0)
        if (composited && rootFramebuffer != 0) {
            bindTarget(rootFramebuffer)
            GLES20.glClearColor(bg[0], bg[1], bg[2], bg[3])
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        } else {
            bindTarget(0)
        }
        var currentMask: IntArray? = null
        GLES20.glFrontFace(GLES20.GL_CCW)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        var s = 0
        while (s < count) {
            val step = steps[s]
            when {
                plan.isDraw(step) -> {
                    val i = step
                    val opacity = core.opacities[i] * if (plan.drawableGroups[i] < 0) modelOpacity else 1f
                    if (core.isVisible(i) && opacity > 0.001f && core.indices[i].isNotEmpty()) {
                        val masks = core.masks[i]
                        val masked = masks.isNotEmpty() && maskFramebuffer != 0
                        if (masked && (currentMask == null || !currentMask.contentEquals(masks))) {
                            renderMask(masks)
                            currentMask = masks
                        }
                        drawDrawable(i, masked, opacity)
                    }
                }
                plan.isBegin(step) -> {
                    val g = plan.group(step)
                    val opacity = core.offscreenOpacities[g] * if (plan.offscreenParents[g] < 0) modelOpacity else 1f
                    if (opacity <= 0.001f || depth >= groupFramebuffers.size) {
                        // Invisible (or no target): skip the group's contents up to its end step
                        val end = plan.drawableCount + plan.offscreenCount + g
                        while (s < count && steps[s] != end) s++
                    } else {
                        depth++
                        resetBounds(depth)
                        bindTarget(groupFramebuffers[depth - 1])
                        GLES20.glClearColor(0f, 0f, 0f, 0f)
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                    }
                }
                else -> {
                    val g = plan.group(step)
                    val texture = groupTextures[depth - 1]
                    val inner = depth * 4
                    depth--
                    bindTarget(if (depth == 0) (if (composited) rootFramebuffer else 0) else groupFramebuffers[depth - 1])
                    if (levelBounds[inner + 2] > levelBounds[inner] && levelBounds[inner + 3] > levelBounds[inner + 1]) {
                        for (k in 0..3) drawableBounds[k] = levelBounds[inner + k]
                        val masks = core.offscreenMasks[g]
                        val masked = masks.isNotEmpty() && maskFramebuffer != 0
                        if (masked && (currentMask == null || !currentMask.contentEquals(masks))) {
                            renderMask(masks)
                            currentMask = masks
                        }
                        compositeGroup(g, texture, masked, core.offscreenOpacities[g] * if (plan.offscreenParents[g] < 0) modelOpacity else 1f)
                        growBounds(depth)
                    }
                }
            }
            s++
        }
        GLES20.glDisable(GLES20.GL_CULL_FACE)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        if (composited && rootFramebuffer != 0) {
            // Copy the composited model to the view
            bindTarget(0)
            shader.use(CubismBlendShader.IDENTITY, rootTexture, CubismBlendShader.SOURCE_TARGET, CubismBlendShader.DIRECT,
                CubismBlend.ALPHA_OVER, 1f, WHITE, BLACK)
            GLES20.glDisable(GLES20.GL_BLEND)
            shader.drawFullTarget()
        }
        GLES20.glEnable(GLES20.GL_BLEND)
    }

    private fun resetBounds(level: Int) {
        levelBounds[level * 4] = Float.MAX_VALUE
        levelBounds[level * 4 + 1] = Float.MAX_VALUE
        levelBounds[level * 4 + 2] = -Float.MAX_VALUE
        levelBounds[level * 4 + 3] = -Float.MAX_VALUE
    }

    /** Adds [drawableBounds] to the bounds of nesting [level]. */
    private fun growBounds(level: Int) {
        val b = level * 4
        levelBounds[b] = minOf(levelBounds[b], drawableBounds[0])
        levelBounds[b + 1] = minOf(levelBounds[b + 1], drawableBounds[1])
        levelBounds[b + 2] = maxOf(levelBounds[b + 2], drawableBounds[2])
        levelBounds[b + 3] = maxOf(levelBounds[b + 3], drawableBounds[3])
    }

    /** Pixel bounding box of drawable [i]'s deformed vertices into [drawableBounds], one pixel of margin. */
    private fun measure(i: Int) {
        val v = core.vertexPositions
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        val first = core.vertexOffsets[i] * 2
        for (k in 0 until core.vertexCounts[i]) {
            val x = v[first + 2 * k]
            val y = v[first + 2 * k + 1]
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
        }
        drawableBounds[0] = ((minX * mvp[0] + mvp[12] + 1f) * 0.5f * width - 1f).coerceIn(0f, width.toFloat())
        drawableBounds[1] = ((minY * mvp[5] + mvp[13] + 1f) * 0.5f * height - 1f).coerceIn(0f, height.toFloat())
        drawableBounds[2] = ((maxX * mvp[0] + mvp[12] + 1f) * 0.5f * width + 1f).coerceIn(0f, width.toFloat())
        drawableBounds[3] = ((maxY * mvp[5] + mvp[13] + 1f) * 0.5f * height + 1f).coerceIn(0f, height.toFloat())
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
        val scissor = GLES20.glIsEnabled(GLES20.GL_SCISSOR_TEST)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, maskFramebuffer)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glDisable(GLES20.GL_CULL_FACE)
        GLES20.glUseProgram(maskProgram)
        GLES20.glUniformMatrix4fv(mMvp, 1, false, mvp, 0)
        GLES20.glUniform1i(mTex, 0)
        GLES20.glEnable(GLES20.GL_BLEND)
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
        bindTarget(currentFramebuffer)
        if (scissor) GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
    }

    private fun drawDrawable(i: Int, masked: Boolean, opacity: Float) {
        val flags = core.constantFlags[i].toInt()
        val colorMode = CubismBlend.effectiveColorMode(core.blendModes[i], flags)
        val alphaMode = CubismBlend.effectiveAlphaMode(core.blendModes[i])
        val advanced = CubismBlend.needsBackdrop(colorMode, alphaMode) && shader.backdropTexture != 0
        measure(i)
        growBounds(depth)
        if (advanced) {
            val x0 = drawableBounds[0].toInt()
            val y0 = drawableBounds[1].toInt()
            shader.copyBackdrop(x0, y0, kotlin.math.ceil(drawableBounds[2]).toInt() - x0, kotlin.math.ceil(drawableBounds[3]).toInt() - y0)
        }
        val maskMode = if (!masked) 0 else if (flags and CubismCoreModel.FLAG_INVERTED_MASK != 0) 2 else 1
        shader.use(
            mvp, textures[core.textureIndices[i]], CubismBlendShader.SOURCE_UV,
            if (advanced) colorMode else CubismBlendShader.DIRECT, alphaMode, opacity,
            core.multiplyColors, core.screenColors, i * 4, maskTexture, maskMode,
            directBlend = if (advanced) CubismBlend.COLOR_NORMAL else colorMode
        )
        bindGeometry(i, shader.aPos, shader.aUv)
        if (flags and CubismCoreModel.FLAG_DOUBLE_SIDED != 0) {
            GLES20.glDisable(GLES20.GL_CULL_FACE)
        } else {
            GLES20.glEnable(GLES20.GL_CULL_FACE)
            GLES20.glCullFace(GLES20.GL_BACK)
        }
        val idx = indexBuffers[i]
        idx.position(0)
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, core.indices[i].size, GLES20.GL_UNSIGNED_SHORT, idx)
    }

    /** Composites group [g]'s [texture] onto the bound target within [drawableBounds]. */
    private fun compositeGroup(g: Int, texture: Int, masked: Boolean, opacity: Float) {
        val colorMode = CubismBlend.effectiveColorMode(core.offscreenBlendModes[g])
        val alphaMode = CubismBlend.effectiveAlphaMode(core.offscreenBlendModes[g])
        val advanced = CubismBlend.needsBackdrop(colorMode, alphaMode) && shader.backdropTexture != 0
        val x0 = drawableBounds[0].toInt()
        val y0 = drawableBounds[1].toInt()
        val w = kotlin.math.ceil(drawableBounds[2]).toInt() - x0
        val h = kotlin.math.ceil(drawableBounds[3]).toInt() - y0
        if (advanced) shader.copyBackdrop(x0, y0, w, h)
        val flags = core.offscreenConstantFlags.getOrElse(g) { 0 }.toInt()
        val maskMode = if (!masked) 0 else if (flags and CubismCoreModel.FLAG_INVERTED_MASK != 0) 2 else 1
        GLES20.glDisable(GLES20.GL_CULL_FACE)
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        GLES20.glScissor(x0, y0, w, h)
        shader.use(
            CubismBlendShader.IDENTITY, texture, CubismBlendShader.SOURCE_TARGET,
            if (advanced) colorMode else CubismBlendShader.DIRECT, alphaMode, opacity,
            core.offscreenMultiplyColors, core.offscreenScreenColors, g * 4, maskTexture, maskMode,
            directBlend = if (advanced) CubismBlend.COLOR_NORMAL else colorMode
        )
        shader.drawFullTarget()
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
    }

    private fun createMaskTarget() {
        if (core.masks.none { it.isNotEmpty() } && core.offscreenMasks.none { it.isNotEmpty() }) return
        if (maskTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(maskTexture), 0)
        if (maskFramebuffer != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(maskFramebuffer), 0)
        maskFramebuffer = 0
        maskTexture = CubismBlendShader.createTargetTexture(width, height)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        maskFramebuffer = try {
            CubismBlendShader.createFramebuffer(maskTexture)
        } catch (e: IllegalStateException) {
            throw IllegalStateException("The clipping-mask framebuffer is incomplete: ${e.message}")
        }
    }

    /** (Re)creates the root and group targets and the backdrop copy for the current size. */
    private fun createCompositingTargets() {
        if (rootTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(rootTexture), 0)
        if (rootFramebuffer != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(rootFramebuffer), 0)
        if (groupTextures.isNotEmpty()) GLES20.glDeleteTextures(groupTextures.size, groupTextures, 0)
        if (groupFramebuffers.isNotEmpty()) GLES20.glDeleteFramebuffers(groupFramebuffers.size, groupFramebuffers, 0)
        rootTexture = 0
        rootFramebuffer = 0
        groupTextures = IntArray(0)
        groupFramebuffers = IntArray(0)
        shader.resize(width, height, usesBackdrop)
        if (!composited) return
        rootTexture = CubismBlendShader.createTargetTexture(width, height)
        rootFramebuffer = CubismBlendShader.createFramebuffer(rootTexture)
        val textures = IntArray(plan.maxDepth) { CubismBlendShader.createTargetTexture(width, height) }
        groupTextures = textures
        groupFramebuffers = IntArray(plan.maxDepth) { CubismBlendShader.createFramebuffer(textures[it]) }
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
        /** Source over (fixed-function). */
        NORMAL,
        /** Added to the background, keeping its alpha (pre-5.3 additive, fixed-function). */
        ADDITIVE,
        /** Multiplied with the background, keeping its alpha (pre-5.3 multiplicative, fixed-function). */
        MULTIPLICATIVE,
        /** Composited in the shader against a copy of the backdrop (every other 5.3 color or alpha mode). */
        ADVANCED
    }

    companion object {
        private const val TAG = "CubismRenderer"
        private val WHITE = floatArrayOf(1f, 1f, 1f, 1f)
        private val BLACK = floatArrayOf(0f, 0f, 0f, 0f)

        /**
         * How this renderer draws a drawable with blend mode [blendMode] (color blend in bits 0-7,
         * alpha blend in bits 8-15) and constant [flags]: normal-over and the compatible (or pre-5.3
         * flag) additive and multiplicative modes with fixed-function blending, everything else in
         * the shader.
         */
        fun blendKind(blendMode: Int, flags: Int): BlendKind {
            val color = CubismBlend.effectiveColorMode(blendMode, flags)
            val alpha = CubismBlend.effectiveAlphaMode(blendMode)
            return when {
                CubismBlend.needsBackdrop(color, alpha) -> BlendKind.ADVANCED
                color == CubismBlend.COLOR_ADD_COMPATIBLE -> BlendKind.ADDITIVE
                color == CubismBlend.COLOR_MULTIPLY_COMPATIBLE -> BlendKind.MULTIPLICATIVE
                else -> BlendKind.NORMAL
            }
        }

        private fun floatBuffer(size: Int): FloatBuffer =
            ByteBuffer.allocateDirect(maxOf(size, 1) * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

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
