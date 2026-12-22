package org.ninelym.animation

import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * The OpenGL ES 2.0 program [CubismRenderer] draws drawables and composites offscreen groups with.
 * Its fragment shader computes the source color (texel × multiply color, screened, × opacity ×
 * clipping mask) and then either outputs it for fixed-function blending ([DIRECT], used for normal
 * and the pre-5.3 compatible modes) or composites it itself with any [CubismBlend] color and alpha
 * mode, reading the backdrop from [backdropTexture] — a copy of the current target taken with
 * [copyBackdrop] just before the draw — and writing the result with GL blending disabled. The GLSL
 * is the same math as [CubismBlend.composite], which the tests compare it with.
 *
 * The source is either a texture sampled at the vertex UVs (drawables) or a target-sized texture
 * sampled at the fragment's position (offscreen groups, [SOURCE_TARGET]). All methods must be
 * called on the GL thread with a current context.
 */
class CubismBlendShader {
    /** GL program name (0 before [create]). */
    var program = 0
        private set

    /** Attribute location of the vertex position (`a_pos`). */
    var aPos = 0
        private set

    /** Attribute location of the vertex UV (`a_uv`, v pointing up). */
    var aUv = 0
        private set

    /** Texture holding the backdrop copy, sized as the target (0 before [resize]). */
    var backdropTexture = 0
        private set

    private var uMvp = 0
    private var uTex = 0
    private var uMask = 0
    private var uDst = 0
    private var uSource = 0
    private var uColorMode = 0
    private var uAlphaMode = 0
    private var uOpacity = 0
    private var uMultiply = 0
    private var uScreen = 0
    private var uMaskMode = 0
    private var uViewport = 0
    private var width = 1
    private var height = 1
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(QUAD.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(QUAD); position(0) }

    /**
     * Compiles and links the program.
     * @throws IllegalStateException with the compiler's log when that fails
     */
    fun create() {
        program = link(VERTEX_SHADER, FRAGMENT_SHADER)
        aPos = GLES20.glGetAttribLocation(program, "a_pos")
        aUv = GLES20.glGetAttribLocation(program, "a_uv")
        uMvp = GLES20.glGetUniformLocation(program, "u_mvp")
        uTex = GLES20.glGetUniformLocation(program, "u_tex")
        uMask = GLES20.glGetUniformLocation(program, "u_mask")
        uDst = GLES20.glGetUniformLocation(program, "u_dst")
        uSource = GLES20.glGetUniformLocation(program, "u_source")
        uColorMode = GLES20.glGetUniformLocation(program, "u_color_mode")
        uAlphaMode = GLES20.glGetUniformLocation(program, "u_alpha_mode")
        uOpacity = GLES20.glGetUniformLocation(program, "u_opacity")
        uMultiply = GLES20.glGetUniformLocation(program, "u_multiply")
        uScreen = GLES20.glGetUniformLocation(program, "u_screen")
        uMaskMode = GLES20.glGetUniformLocation(program, "u_mask_mode")
        uViewport = GLES20.glGetUniformLocation(program, "u_viewport")
        backdropTexture = 0
    }

    /**
     * Sets the target size ([w] × [h] pixels) and, when [backdrop], (re)allocates the backdrop
     * texture (otherwise frees it: only fixed-function modes can then be drawn).
     */
    fun resize(w: Int, h: Int, backdrop: Boolean = true) {
        width = maxOf(1, w)
        height = maxOf(1, h)
        release()
        if (backdrop) backdropTexture = createTargetTexture(width, height)
    }

    /**
     * Copies the pixels ([x], [y], [w], [h], clipped to the target) of the bound framebuffer into
     * the same place of [backdropTexture].
     */
    fun copyBackdrop(x: Int = 0, y: Int = 0, w: Int = width, h: Int = height) {
        val x0 = x.coerceIn(0, width)
        val y0 = y.coerceIn(0, height)
        val x1 = (x + w).coerceIn(0, width)
        val y1 = (y + h).coerceIn(0, height)
        if (x1 <= x0 || y1 <= y0) return
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, backdropTexture)
        GLES20.glCopyTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, x0, y0, x0, y0, x1 - x0, y1 - y0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    /**
     * Makes the program current and sets everything but the geometry: [texture] is the source
     * ([source] [SOURCE_UV] or [SOURCE_TARGET]), [colorMode]/[alphaMode] the blend (or [DIRECT]
     * color mode to output the source for fixed-function blending), [multiply]/[screen] RGB colors
     * (read from offset [colorOffset]), [maskTexture] with [maskMode] 0 (none), 1 (mask) or 2
     * (inverted mask). Also sets GL blending: off for shader compositing, premultiplied
     * normal/additive/multiplicative blending for [DIRECT] according to [directBlend].
     */
    fun use(
        mvp: FloatArray,
        texture: Int,
        source: Int,
        colorMode: Int,
        alphaMode: Int,
        opacity: Float,
        multiply: FloatArray,
        screen: FloatArray,
        colorOffset: Int = 0,
        maskTexture: Int = 0,
        maskMode: Int = 0,
        directBlend: Int = CubismBlend.COLOR_NORMAL
    ) {
        GLES20.glUseProgram(program)
        GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        GLES20.glUniform1i(uTex, 0)
        GLES20.glUniform1i(uSource, source)
        GLES20.glUniform1i(uColorMode, colorMode)
        GLES20.glUniform1i(uAlphaMode, alphaMode)
        GLES20.glUniform1f(uOpacity, opacity)
        GLES20.glUniform4f(uMultiply, multiply[colorOffset], multiply[colorOffset + 1], multiply[colorOffset + 2], 1f)
        GLES20.glUniform4f(uScreen, screen[colorOffset], screen[colorOffset + 1], screen[colorOffset + 2], 1f)
        GLES20.glUniform2f(uViewport, width.toFloat(), height.toFloat())
        if (maskMode > 0 && maskTexture != 0) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexture)
            GLES20.glUniform1i(uMask, 1)
            GLES20.glUniform1i(uMaskMode, maskMode)
        } else {
            GLES20.glUniform1i(uMask, 1)
            GLES20.glUniform1i(uMaskMode, 0)
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, backdropTexture)
        GLES20.glUniform1i(uDst, 2)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        if (colorMode == DIRECT) {
            GLES20.glEnable(GLES20.GL_BLEND)
            when (directBlend) {
                CubismBlend.COLOR_ADD_COMPATIBLE ->
                    GLES20.glBlendFuncSeparate(GLES20.GL_ONE, GLES20.GL_ONE, GLES20.GL_ZERO, GLES20.GL_ONE)
                CubismBlend.COLOR_MULTIPLY_COMPATIBLE ->
                    GLES20.glBlendFuncSeparate(GLES20.GL_DST_COLOR, GLES20.GL_ONE_MINUS_SRC_ALPHA, GLES20.GL_ZERO, GLES20.GL_ONE)
                else ->
                    GLES20.glBlendFuncSeparate(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA, GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            }
        } else {
            GLES20.glDisable(GLES20.GL_BLEND)
        }
    }

    /** Draws a quad covering the whole target (after [use] with an identity mvp). */
    fun drawFullTarget() {
        quad.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aPos)
        quad.position(2)
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aUv)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** Frees the backdrop texture (the program goes with the context). */
    fun release() {
        if (backdropTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(backdropTexture), 0)
        backdropTexture = 0
    }

    companion object {
        /** Source sampled at the vertex UVs (drawables). */
        const val SOURCE_UV = 0
        /** Source sampled at the fragment position from a target-sized texture (offscreen groups). */
        const val SOURCE_TARGET = 1
        /** Color mode value telling the shader to output the source for fixed-function blending. */
        const val DIRECT = -1

        /** Column-major identity matrix, for target-covering quads. */
        val IDENTITY: FloatArray = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)

        // x, y, u, v of a triangle strip covering clip space
        private val QUAD = floatArrayOf(-1f, -1f, 0f, 1f, 1f, -1f, 1f, 1f, -1f, 1f, 0f, 0f, 1f, 1f, 1f, 0f)

        /** Creates an RGBA texture of [w] × [h] pixels, linear filtering, clamped (contents undefined). */
        fun createTargetTexture(w: Int, h: Int): Int {
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            return ids[0]
        }

        /**
         * Creates a framebuffer rendering into [texture]; returns its name.
         * @throws IllegalStateException when the framebuffer is incomplete
         */
        fun createFramebuffer(texture: Int): Int {
            val ids = IntArray(1)
            GLES20.glGenFramebuffers(1, ids, 0)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ids[0])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, texture, 0)
            val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                GLES20.glDeleteFramebuffers(1, ids, 0)
                throw IllegalStateException("An offscreen framebuffer is incomplete (status 0x${Integer.toHexString(status)})")
            }
            return ids[0]
        }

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

        /**
         * Compiles and links [vertex] and [fragment] shader sources into a program.
         * @throws IllegalStateException with the compiler's or linker's log
         */
        fun link(vertex: String, fragment: String): Int {
            val program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, compile(GLES20.GL_VERTEX_SHADER, vertex))
            GLES20.glAttachShader(program, compile(GLES20.GL_FRAGMENT_SHADER, fragment))
            GLES20.glLinkProgram(program)
            val ok = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) throw IllegalStateException("Shader link failed: ${GLES20.glGetProgramInfoLog(program)}")
            return program
        }

        /** Vertex shader: model space → clip space; model UVs have v up, Android bitmaps are uploaded top row first. */
        const val VERTEX_SHADER = """
            attribute vec2 a_pos;
            attribute vec2 a_uv;
            uniform mat4 u_mvp;
            varying vec2 v_uv;
            void main() {
                gl_Position = u_mvp * vec4(a_pos, 0.0, 1.0);
                v_uv = vec2(a_uv.x, 1.0 - a_uv.y);
            }
        """

        /**
         * Fragment shader: source color, then [CubismBlend.composite] (W3C blend functions,
         * Porter-Duff alpha modes) against the backdrop copy, or the source alone for [DIRECT].
         */
        const val FRAGMENT_SHADER = """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 v_uv;
            uniform sampler2D u_tex;
            uniform sampler2D u_mask;
            uniform sampler2D u_dst;
            uniform int u_source;
            uniform int u_color_mode;
            uniform int u_alpha_mode;
            uniform float u_opacity;
            uniform vec4 u_multiply;
            uniform vec4 u_screen;
            uniform int u_mask_mode;
            uniform vec2 u_viewport;

            float lum(vec3 c) { return dot(c, vec3(0.3, 0.59, 0.11)); }
            vec3 clipColor(vec3 c) {
                float l = lum(c);
                float n = min(c.r, min(c.g, c.b));
                float x = max(c.r, max(c.g, c.b));
                if (n < 0.0 && l > n) c = l + (c - l) * l / (l - n);
                if (x > 1.0 && x > l) c = l + (c - l) * (1.0 - l) / (x - l);
                return c;
            }
            vec3 setLum(vec3 c, float l) { return clipColor(c + (l - lum(c))); }
            float sat(vec3 c) { return max(c.r, max(c.g, c.b)) - min(c.r, min(c.g, c.b)); }
            vec3 setSat(vec3 c, float s) {
                float n = min(c.r, min(c.g, c.b));
                float x = max(c.r, max(c.g, c.b));
                if (x > n) return (c - n) * s / (x - n);
                return vec3(0.0);
            }
            float screenCh(float b, float s) { return b + s - b * s; }
            float hardLight(float b, float s) { return s <= 0.5 ? b * (2.0 * s) : screenCh(b, 2.0 * s - 1.0); }
            float softLight(float b, float s) {
                if (s <= 0.5) return b - (1.0 - 2.0 * s) * b * (1.0 - b);
                float d = b <= 0.25 ? ((16.0 * b - 12.0) * b + 4.0) * b : sqrt(b);
                return b + (2.0 * s - 1.0) * (d - b);
            }
            float blendCh(int m, float b, float s) {
                if (m == 3 || m == 4) return min(1.0, b + s);
                if (m == 5) return min(b, s);
                if (m == 6) return b * s;
                if (m == 7) { if (b >= 1.0) return 1.0; if (s <= 0.0) return 0.0; return 1.0 - min(1.0, (1.0 - b) / s); }
                if (m == 8) return max(0.0, b + s - 1.0);
                if (m == 9) return max(b, s);
                if (m == 10) return screenCh(b, s);
                if (m == 11) { if (b <= 0.0) return 0.0; if (s >= 1.0) return 1.0; return min(1.0, b / (1.0 - s)); }
                if (m == 12) return hardLight(s, b);
                if (m == 13) return softLight(b, s);
                if (m == 14) return hardLight(b, s);
                if (m == 15) return clamp(b + 2.0 * s - 1.0, 0.0, 1.0);
                return s;
            }
            vec3 blendFn(int m, vec3 cb, vec3 cs) {
                if (m == 16) return setLum(setSat(cs, sat(cb)), lum(cb));
                if (m == 17) return setLum(cs, lum(cb));
                return vec3(blendCh(m, cb.r, cs.r), blendCh(m, cb.g, cs.g), blendCh(m, cb.b, cs.b));
            }
            vec4 composite(int m, int am, vec4 src, vec4 dst) {
                if (m == 1) return vec4(min(vec3(1.0), dst.rgb + src.rgb), dst.a);
                if (m == 2) return vec4(src.rgb * dst.rgb + dst.rgb * (1.0 - src.a), dst.a);
                if (m == 4) return min(vec4(1.0), src + dst);
                float sa = src.a;
                float da = dst.a;
                vec3 cs = sa > 0.0 ? clamp(src.rgb / sa, 0.0, 1.0) : vec3(0.0);
                vec3 cb = da > 0.0 ? clamp(dst.rgb / da, 0.0, 1.0) : vec3(0.0);
                float p0;
                float p1;
                float p2;
                if (am == 3) { p0 = min(sa, da); p1 = max(sa - da, 0.0); p2 = max(da - sa, 0.0); }
                else if (am == 4) { p0 = max(sa + da - 1.0, 0.0); p1 = min(sa, 1.0 - da); p2 = min(da, 1.0 - sa); }
                else { p0 = sa * da; p1 = sa * (1.0 - da); p2 = da * (1.0 - sa); }
                float x = am == 2 ? 0.0 : 1.0;
                float y = am == 1 ? 0.0 : 1.0;
                float z = am == 2 ? 0.0 : 1.0;
                vec3 b = blendFn(m, cb, cs);
                return vec4(x * p0 * b + y * p1 * cs + z * p2 * cb, x * p0 + y * p1 + z * p2);
            }
            void main() {
                vec2 fc = gl_FragCoord.xy / u_viewport;
                vec4 c = u_source == 1 ? texture2D(u_tex, fc) : texture2D(u_tex, v_uv);
                vec3 rgb = c.rgb * u_multiply.rgb;
                rgb = rgb + u_screen.rgb * c.a - rgb * u_screen.rgb;
                vec4 src = vec4(rgb, c.a) * u_opacity;
                if (u_mask_mode > 0) {
                    float mk = texture2D(u_mask, fc).a;
                    if (u_mask_mode == 2) mk = 1.0 - mk;
                    src *= mk;
                }
                if (u_color_mode < 0) {
                    gl_FragColor = src;
                } else {
                    gl_FragColor = composite(u_color_mode, u_alpha_mode, src, texture2D(u_dst, fc));
                }
            }
        """
    }
}
