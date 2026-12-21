package org.ninelym.nativehost

import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.ninelym.animation.CubismCoreModel
import org.ninelym.animation.CubismJni
import kotlin.math.abs
import kotlin.math.max

/**
 * Loads the CC0 test model (PurismCore's testdata, app/src/test/resources/live2d) through the host
 * build of libcubism-jni.so and compares the model's parameters, drawables and deformed vertices
 * with the reference dumps that ship with PurismCore (scenarios `default`, `head_left`,
 * `eyes_closed`). Skipped when the host library was not built (`gradle :app:buildHostNative`).
 */
class CubismCoreHostTest {

    /** One reference dump: P (parameter), D (drawable) and X (vertex) lines. */
    private class Reference(name: String) {
        val parameters = ArrayList<List<String>>()
        val drawables = ArrayList<List<String>>()
        val vertices = HashMap<Int, MutableList<Pair<Float, Float>>>()
        var canvas: List<Float> = emptyList()

        init {
            val text = CubismCoreHostTest::class.java.getResource("/live2d/3d8e869a678a1dac_$name.txt")!!.readText()
            text.lineSequence().filter { it.isNotBlank() }.forEach { line ->
                val f = line.split('\t')
                when (f[0]) {
                    "C" -> canvas = f.drop(1).map { it.toFloat() }
                    "P" -> parameters += f
                    "D" -> drawables += f
                    "X" -> vertices.getOrPut(f[1].toInt()) { ArrayList() }.add(f[3].toFloat() to f[4].toFloat())
                }
            }
        }
    }

    companion object {
        private lateinit var model: CubismCoreModel

        @JvmStatic
        @BeforeClass
        fun load() {
            System.load(HostNative.requireLibrary(CubismJni.LIBRARY).absolutePath)
            CubismJni.markLoaded()
            val moc = CubismCoreHostTest::class.java.getResource("/live2d/3d8e869a678a1dac.moc3")!!.readBytes()
            model = CubismCoreModel.load(moc)
        }

        @JvmStatic
        @AfterClass
        fun release() {
            if (::model.isInitialized) model.close()
        }

        /** The dumps print 6 significant digits. */
        private fun close(expected: Float, actual: Float) = abs(expected - actual) <= 2e-5f + 1e-5f * max(abs(expected), abs(actual))
    }

    private fun scenario(vararg params: Pair<String, Float>) {
        model.state.reset()
        params.forEach { (id, v) -> assertTrue("model has $id", model.state.set(id, v)) }
        model.update()
    }

    private fun assertVerticesMatch(ref: Reference) {
        var compared = 0
        for (d in 0 until model.drawableCount) {
            val expected = ref.vertices[d] ?: continue
            assertEquals("vertex count of drawable $d", expected.size, model.vertexCounts[d])
            val offset = model.vertexOffsets[d]
            expected.forEachIndexed { v, (x, y) ->
                val ax = model.vertexPositions[(offset + v) * 2]
                val ay = model.vertexPositions[(offset + v) * 2 + 1]
                assertTrue("drawable $d vertex $v: expected ($x, $y), got ($ax, $ay)", close(x, ax) && close(y, ay))
                compared++
            }
        }
        assertEquals(ref.vertices.values.sumOf { it.size }, compared)
        assertTrue(compared > 3000)
    }

    @Test
    fun parametersMatchTheReference() {
        val ref = Reference("default")
        assertEquals(32, model.state.parameterCount)
        assertEquals(ref.parameters.map { it[2] }, model.state.parameterIds)
        ref.parameters.forEachIndexed { i, p ->
            assertEquals("min of ${p[2]}", p[4].toFloat(), model.state.minimums[i], 1e-6f)
            assertEquals("max of ${p[2]}", p[5].toFloat(), model.state.maximums[i], 1e-6f)
            assertEquals("default of ${p[2]}", p[6].toFloat(), model.state.defaults[i], 1e-6f)
        }
        assertEquals(0, model.state.parameterIndex("ParamAngleY"))
        assertEquals(-1, model.state.parameterIndex("NoSuchParameter"))
        assertEquals(10, model.state.partIds.size)
        assertEquals(listOf("Part2", "Part", "R", "L", "Mouth", "Head", "Eyes", "Eyes2", "Down", "Up"), model.state.partIds)
        assertEquals(2, model.partParents[6])
    }

    @Test
    fun canvasAndDrawablesMatchTheReference() {
        val ref = Reference("default")
        assertArrayEquals(ref.canvas.toFloatArray(), floatArrayOf(
            model.canvas.widthPixels, model.canvas.heightPixels, model.canvas.originXPixels, model.canvas.originYPixels, model.canvas.pixelsPerUnit
        ), 1e-3f)
        assertEquals(1f, model.canvas.width, 1e-6f)
        scenario()
        assertEquals(29, model.drawableCount)
        assertEquals(ref.drawables.map { it[2] }, model.drawableIds)
        ref.drawables.forEachIndexed { i, d ->
            assertEquals("opacity of ${d[2]}", d[3].toFloat(), model.opacities[i], 1e-5f)
            assertEquals("render order of ${d[2]}", d[4].toInt(), model.renderOrders[i])
            assertEquals("draw order of ${d[2]}", d[5].toInt(), model.drawOrders[i])
            assertEquals("vertex count of ${d[2]}", d[6].toInt(), model.vertexCounts[i])
            assertEquals("blend mode of ${d[2]}", d[7].toInt(), model.blendModes[i])
            assertEquals("triangles of ${d[2]}", 0, model.indices[i].size % 3)
            model.indices[i].forEach { idx -> assertTrue(idx.toInt() and 0xffff < model.vertexCounts[i]) }
        }
        // Every render order appears once; UVs are around the texture (meshes may overhang it a little)
        assertEquals((0 until 29).toList(), model.renderOrders.sorted())
        assertEquals(model.totalVertices * 2, model.uvs.size)
        assertTrue(model.uvs.all { it.isFinite() && it in -0.5f..1.5f })
        assertTrue(model.textureIndices.all { it >= 0 })
        assertTrue(model.mocVersion in 1..CubismJni.latestMocVersion())
        assertTrue(CubismJni.coreVersion().startsWith("1.1.0"))
    }

    @Test
    fun defaultPoseMatchesTheReference() {
        scenario()
        assertVerticesMatch(Reference("default"))
    }

    @Test
    fun headTurnedLeftMatchesTheReference() {
        scenario("ParamAngleX" to -30f)
        assertVerticesMatch(Reference("head_left"))
    }

    @Test
    fun eyesClosedMatchesTheReference() {
        scenario("ParamEyeLOpen" to 0f, "ParamEyeROpen" to 0f)
        assertVerticesMatch(Reference("eyes_closed"))
    }

    @Test
    fun hitTestUsesTheDeformedVertexBounds() {
        scenario()
        val face = model.drawableIndex("ArtMesh0")
        assertTrue(face >= 0)
        val first = model.vertexOffsets[face]
        val x = model.vertexPositions[first * 2]
        val y = model.vertexPositions[first * 2 + 1]
        assertTrue(model.hitTest(face, x, y))
        assertTrue(!model.hitTest(face, 10f, 10f))
    }

    @Test(expected = IllegalArgumentException::class)
    fun aFileThatIsNotAMocIsRejected() {
        CubismCoreModel.load("not a moc3 file at all".toByteArray())
    }

    @Test
    fun aTruncatedMocIsRejectedWithAReason() {
        val moc = CubismCoreHostTest::class.java.getResource("/live2d/3d8e869a678a1dac.moc3")!!.readBytes()
        val error = runCatching { CubismCoreModel.load(moc.copyOf(moc.size / 2)) }.exceptionOrNull()
        assertTrue("$error", error is IllegalArgumentException && error.message!!.contains("moc3", ignoreCase = true))
    }
}
