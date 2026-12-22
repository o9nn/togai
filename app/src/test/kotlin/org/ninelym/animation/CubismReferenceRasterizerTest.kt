package org.ninelym.animation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ninelym.animation.CubismReferenceRasterizer.Frame
import org.ninelym.animation.CubismReferenceRasterizer.Mesh
import org.ninelym.animation.CubismReferenceRasterizer.Texture
import org.ninelym.nativehost.HostNative
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream

/**
 * [CubismReferenceRasterizer] on tiny hand-checked meshes (a textured quad, clipping masks,
 * back-face culling, render order and opacity), and on the CC0 test model through the host build
 * of libcubism-jni.so (skipped when it was not built): the orientation texture must make a
 * vertical flip and the clipping masks visible.
 */
class CubismReferenceRasterizerTest {

    /** A 1 × 1 model-unit canvas centred on the origin, drawn at 4 × 4 pixels: one pixel = 0.25 unit. */
    private val canvas = CanvasInfo(4f, 4f, 2f, 2f, 4f)

    /** The canvas-filling quad, counter-clockwise, UVs (0, 0) bottom-left to (1, 1) top-right. */
    private fun quad(
        texture: Int = 0,
        order: Int = 0,
        opacity: Float = 1f,
        masks: IntArray = IntArray(0),
        flags: Int = 0,
        visible: Boolean = true,
        right: Float = 0.5f
    ) = Mesh(
        positions = floatArrayOf(-0.5f, -0.5f, right, -0.5f, right, 0.5f, -0.5f, 0.5f),
        uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
        indices = intArrayOf(0, 1, 2, 0, 2, 3),
        texture = texture, opacity = opacity, renderOrder = order, masks = masks, flags = flags, visible = visible
    )

    private fun solid(argb: Int) = Texture(1, 1, intArrayOf(argb))

    /** 2 × 2: red, green (top row), blue, yellow. */
    private val quadrants = Texture(2, 2, intArrayOf(RED, GREEN, BLUE, YELLOW))

    private fun render(vararg meshes: Mesh, textures: List<Texture> = listOf(quadrants)) =
        CubismReferenceRasterizer().render(Frame(canvas, meshes.toList()), textures, 4, 4)

    private fun hex(c: Int) = "%08x".format(c)

    @Test
    fun aTexturedQuadKeepsTheTextureUpright() {
        val image = render(quad())
        assertEquals(hex(RED), hex(image[0]))
        assertEquals(hex(GREEN), hex(image[3]))
        assertEquals(hex(BLUE), hex(image[12]))
        assertEquals(hex(YELLOW), hex(image[15]))
        // Second pixel of the top row: s = 0.375 → 3/4 of texel 0 and 1/4 of texel 1 (bilinear)
        assertEquals(hex(0xffbf4000.toInt()), hex(image[1]))
        // The flipped texture puts blue at the top left
        val flipped = CubismReferenceRasterizer().render(Frame(canvas, listOf(quad())), listOf(quadrants.flippedVertically()), 4, 4)
        assertEquals(hex(BLUE), hex(flipped[0]))
        assertEquals(hex(GREEN), hex(CubismReferenceRasterizer().render(Frame(canvas, listOf(quad())), listOf(quadrants.flippedHorizontally()), 4, 4)[0]))
    }

    @Test
    fun clippingMasksLimitTheDrawable() {
        val textures = listOf(solid(RED), solid(0xffffffff.toInt()), solid(0x80ffffff.toInt()))
        // Drawable 0 (invisible itself) covers the left half; drawable 1 is clipped by it
        val mask = quad(texture = 1, visible = false, right = 0f)
        val clipped = render(mask, quad(masks = intArrayOf(0)), textures = textures)
        for (row in 0..3) for (col in 0..3) {
            assertEquals("pixel $col,$row", hex(if (col < 2) RED else BLACK), hex(clipped[row * 4 + col]))
        }
        val inverted = render(mask, quad(masks = intArrayOf(0), flags = CubismCoreModel.FLAG_INVERTED_MASK), textures = textures)
        assertEquals(hex(BLACK), hex(inverted[0]))
        assertEquals(hex(RED), hex(inverted[3]))
        // The mask's coverage is its texels' alpha: half
        val half = render(quad(texture = 2, visible = false, right = 0f), quad(masks = intArrayOf(0)), textures = textures)
        assertEquals(hex(0xff800000.toInt()), hex(half[0]))
        assertEquals(hex(BLACK), hex(half[3]))
        // Without masks the whole quad shows
        val unmasked = CubismReferenceRasterizer().render(Frame(canvas, listOf(mask, quad(masks = intArrayOf(0)))).withoutMasks(), textures, 4, 4)
        assertEquals(hex(RED), hex(unmasked[3]))
    }

    @Test
    fun backFacesAreCulledUnlessDoubleSided() {
        fun triangle(clockwise: Boolean, flags: Int) = Mesh(
            positions = if (clockwise) floatArrayOf(-0.5f, -0.5f, -0.5f, 0.5f, 0.5f, -0.5f) else floatArrayOf(-0.5f, -0.5f, 0.5f, -0.5f, -0.5f, 0.5f),
            uvs = if (clockwise) floatArrayOf(0f, 0f, 0f, 1f, 1f, 0f) else floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f),
            indices = intArrayOf(0, 1, 2),
            flags = flags
        )
        val textures = listOf(solid(RED))
        // The bottom-left pixel lies inside the triangle
        assertEquals(hex(BLACK), hex(render(triangle(clockwise = true, flags = 0), textures = textures)[12]))
        assertEquals(hex(RED), hex(render(triangle(clockwise = true, flags = CubismCoreModel.FLAG_DOUBLE_SIDED), textures = textures)[12]))
        assertEquals(hex(RED), hex(render(triangle(clockwise = false, flags = 0), textures = textures)[12]))
        // The top-right pixel lies outside it
        assertEquals(hex(BLACK), hex(render(triangle(clockwise = false, flags = 0), textures = textures)[3]))
    }

    @Test
    fun renderOrderOpacityAndSharedEdges() {
        val textures = listOf(solid(RED), solid(GREEN))
        // Green drawn last covers red, whatever the drawable index order
        assertEquals(hex(GREEN), hex(render(quad(texture = 0, order = 1), quad(texture = 1, order = 2), textures = textures)[5]))
        assertEquals(hex(GREEN), hex(render(quad(texture = 1, order = 2), quad(texture = 0, order = 1), textures = textures)[5]))
        // Half-transparent red over green: premultiplied over
        assertEquals(hex(0xff808000.toInt()), hex(render(quad(texture = 1, order = 1), quad(texture = 0, order = 2, opacity = 0.5f), textures = textures)[5]))
        // The quad's diagonal passes through pixel centres: each is drawn exactly once
        val half = render(quad(texture = 0, opacity = 0.5f), textures = textures)
        for (i in half.indices) assertEquals("pixel $i", hex(0xff800000.toInt()), hex(half[i]))
        // Invisible and (nearly) transparent drawables are skipped
        assertEquals(hex(BLACK), hex(render(quad(texture = 0, visible = false), textures = textures)[5]))
        assertEquals(hex(BLACK), hex(render(quad(texture = 0, opacity = 0.0005f), textures = textures)[5]))
    }

    @Test
    fun theOrientationTextureHasDistinctQuadrants() {
        val t = CubismReferenceRasterizer.orientationTexture(64)
        fun channels(x: Int, y: Int) = t.argb[y * 64 + x].let { intArrayOf(it shr 16 and 0xff, it shr 8 and 0xff, it and 0xff) }
        // Hues by quadrant, as the image is seen; zero channels stay zero
        assertEquals(listOf(true, false, false), channels(4, 4).map { it > 0xe0 })
        assertEquals(listOf(false, true, false), channels(60, 4).map { it > 0xe0 })
        assertEquals(listOf(0, 0), channels(60, 4).let { listOf(it[0], it[2]) })
        assertEquals(listOf(false, false, true), channels(4, 60).map { it > 0x80 })
        assertEquals(listOf(true, true, false), channels(60, 60).map { it > 0x80 })
        assertEquals(0, channels(60, 60)[2])
        // Darker at the bottom, more opaque at the right
        assertTrue(channels(4, 30)[0] > channels(4, 33)[0])
        assertTrue((t.argb[0] ushr 24) < (t.argb[63] ushr 24))
        assertTrue((t.argb[63] ushr 24) > 0xf8)
    }

    @Test
    fun theTestModelIsDrawnWithItsMasksAndTheTextureUpright() {
        System.load(HostNative.requireLibrary(CubismJni.LIBRARY).absolutePath)
        CubismJni.markLoaded()
        val moc = javaClass.getResource("/live2d/3d8e869a678a1dac.moc3")!!.readBytes()
        CubismCoreModel.load(moc).use { core ->
            core.update()
            val size = 512
            val texture = CubismReferenceRasterizer.orientationTexture(256)
            val frame = Frame.of(core)
            val rasterizer = CubismReferenceRasterizer()
            val image = rasterizer.render(frame, listOf(texture), size, size)
            val flipped = rasterizer.render(frame, listOf(texture.flippedVertically()), size, size)
            val unmasked = rasterizer.render(frame.withoutMasks(), listOf(texture), size, size)
            val inverted = rasterizer.render(frame.withInvertedMasks(), listOf(texture), size, size)
            File("build/live2d-reference").apply { mkdirs() }.let { dir ->
                save(image, size, File(dir, "reference.png"))
                save(flipped, size, File(dir, "reference_flipped.png"))
                save(unmasked, size, File(dir, "reference_unmasked.png"))
                save(inverted, size, File(dir, "reference_inverted_masks.png"))
            }
            val lit = image.count { it and 0xffffff != 0 }
            val flipDiff = image.indices.count { differs(image[it], flipped[it], 24) }
            val maskDiff = image.indices.count { differs(image[it], unmasked[it], 24) }
            val maskDiff0 = image.indices.count { differs(image[it], unmasked[it], 0) }
            val invertDiff = image.indices.count { differs(image[it], inverted[it], 24) }
            println("CC0 reference: lit=$lit flipDiff=$flipDiff maskDiff=$maskDiff maskDiff0=$maskDiff0 invertDiff=$invertDiff")
            assertTrue("lit pixels: $lit", lit > size * size / 10 && lit < size * size)
            assertTrue("pixels changed by flipping the texture: $flipDiff of $lit", flipDiff > lit / 4)
            assertTrue("pixels changed by the masks: $maskDiff0", maskDiff0 > 100)
            assertTrue("pixels changed by inverting the masks: $invertDiff", invertDiff > 100)
        }
    }

    private fun differs(a: Int, b: Int, tolerance: Int) =
        (0..24 step 8).any { kotlin.math.abs(((a shr it) and 0xff) - ((b shr it) and 0xff)) > tolerance }

    /** Writes [argb] (opaque, [size]²) as an RGB PNG (a minimal encoder: no android.graphics on the JVM). */
    private fun save(argb: IntArray, size: Int, file: File) {
        val raw = ByteArrayOutputStream()
        DeflaterOutputStream(raw).use { z ->
            for (y in 0 until size) {
                z.write(0)
                for (x in 0 until size) {
                    val c = argb[y * size + x]
                    z.write(c shr 16 and 0xff); z.write(c shr 8 and 0xff); z.write(c and 0xff)
                }
            }
        }
        DataOutputStream(file.outputStream()).use { out ->
            fun chunk(type: String, data: ByteArray) {
                out.writeInt(data.size)
                val body = type.toByteArray() + data
                out.write(body)
                out.writeInt(CRC32().apply { update(body) }.value.toInt())
            }
            out.write(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))
            val header = ByteArrayOutputStream().also { DataOutputStream(it).apply { writeInt(size); writeInt(size); write(byteArrayOf(8, 2, 0, 0, 0)) } }
            chunk("IHDR", header.toByteArray())
            chunk("IDAT", raw.toByteArray())
            chunk("IEND", ByteArray(0))
        }
    }

    private companion object {
        const val RED = 0xffff0000.toInt()
        const val GREEN = 0xff00ff00.toInt()
        const val BLUE = 0xff0000ff.toInt()
        const val YELLOW = 0xffffff00.toInt()
        const val BLACK = 0xff000000.toInt()
    }
}
