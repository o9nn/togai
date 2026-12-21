package org.ninelym.animation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.abs

/** `.physics3.json` parsing and the pendulum-chain simulation (synthetic models only). */
class Live2DPhysicsTest {

    private fun state(vararg params: Triple<String, Float, Float>) = ModelState(
        params.map { it.first },
        FloatArray(params.size) { params[it].second },
        FloatArray(params.size) { params[it].third },
        FloatArray(params.size),
        emptyList()
    )

    private fun vertex(y: Float, radius: Float, mobility: Float = 0.9f, delay: Float = 1f, acceleration: Float = 1f) =
        """{"Position":{"X":0,"Y":$y},"Mobility":$mobility,"Delay":$delay,"Acceleration":$acceleration,"Radius":$radius}"""

    /** One chain: [inputs] / [outputs] JSON, particles root + [vertices]. */
    private fun physics(
        inputs: String,
        outputs: String,
        vertices: List<String> = listOf(vertex(10f, 10f)),
        gravity: String = """{"X":0,"Y":-1}""",
        wind: String = """{"X":0,"Y":0}""",
        fps: String = ""
    ) = Physics3.parse(
        """{"Version":3,"Meta":{"PhysicsSettingCount":1,"EffectiveForces":{"Gravity":$gravity,"Wind":$wind}$fps,
             "PhysicsDictionary":[{"Id":"PhysicsSetting1","Name":"Hair"}]},
           "PhysicsSettings":[{"Id":"PhysicsSetting1","Input":[$inputs],"Output":[$outputs],
             "Vertices":[${(listOf(vertex(0f, 0f, 1f)) + vertices).joinToString(",")}],
             "Normalization":{"Position":{"Minimum":-10,"Default":0,"Maximum":10},"Angle":{"Minimum":-10,"Default":0,"Maximum":10}}}]}""",
        "test.physics3.json"
    )

    private fun input(id: String, type: String, weight: Float = 100f, reflect: Boolean = false) =
        """{"Source":{"Target":"Parameter","Id":"$id"},"Weight":$weight,"Type":"$type","Reflect":$reflect}"""

    private fun output(id: String, type: String, vertex: Int = 1, scale: Float = 1f, weight: Float = 100f, reflect: Boolean = false) =
        """{"Destination":{"Target":"Parameter","Id":"$id"},"VertexIndex":$vertex,"Scale":$scale,"Weight":$weight,"Type":"$type","Reflect":$reflect}"""

    private fun run(sim: PhysicsSimulator, st: ModelState, seconds: Float, fps: Int) {
        repeat((seconds * fps).toInt()) { sim.update(1f / fps, st) }
    }

    private val tenDegrees = (10.0 * PI / 180.0).toFloat()

    // ---- parsing ----------------------------------------------------------------------------

    @Test
    fun physics3JsonIsParsed() {
        val p = physics(
            input("ParamAngleX", "X", 60f) + "," + input("ParamAngleZ", "Angle", reflect = true),
            output("ParamHair", "Angle", scale = 1.5f, weight = 80f),
            vertices = listOf(vertex(3f, 3f, 0.95f, 0.9f, 1.5f)),
            gravity = """{"X":0.5,"Y":-1}""", wind = """{"X":0.2,"Y":0}""", fps = ""","Fps":30"""
        )
        assertEquals(30f, p.fps)
        assertEquals(0.5f, p.gravityX, 0f)
        assertEquals(-1f, p.gravityY, 0f)
        assertEquals(0.2f, p.windX, 0f)
        val s = p.settings.single()
        assertEquals("PhysicsSetting1", s.id)
        assertEquals(PhysicsInput("ParamAngleX", 60f, PhysicsValueType.X, false), s.inputs[0])
        assertEquals(PhysicsInput("ParamAngleZ", 100f, PhysicsValueType.ANGLE, true), s.inputs[1])
        assertEquals(PhysicsOutput("ParamHair", 1, 1.5f, 80f, PhysicsValueType.ANGLE, false), s.outputs.single())
        assertEquals(PhysicsParticle(0f, 3f, 0.95f, 0.9f, 1.5f, 3f), s.particles[1])
        assertEquals(PhysicsRange(-10f, 0f, 10f), s.angleRange)
        assertEquals(60f, PhysicsSimulator(physics(input("A", "X"), output("B", "X"))).stepsPerSecond)
        assertEquals(30f, PhysicsSimulator(p).stepsPerSecond)
        // Optional Meta: default gravity, no wind
        val bare = Physics3.parse(
            """{"PhysicsSettings":[{"Vertices":[${vertex(0f, 0f)},${vertex(1f, 1f)}],
                "Normalization":{"Position":{"Minimum":-1,"Default":0,"Maximum":1},"Angle":{"Minimum":-1,"Default":0,"Maximum":1}}}]}"""
        )
        assertEquals(-1f, bare.gravityY, 0f)
        assertNull(bare.fps)
    }

    @Test
    fun malformedPhysics3JsonFailsWithTheReason() {
        fun error(text: String) = runCatching { Physics3.parse(text, "x.physics3.json") }.exceptionOrNull()
        val norm = """"Normalization":{"Position":{"Minimum":-1,"Default":0,"Maximum":1},"Angle":{"Minimum":-1,"Default":0,"Maximum":1}}"""
        val two = """"Vertices":[${vertex(0f, 0f)},${vertex(1f, 1f)}]"""
        val cases = mapOf(
            "{oops" to "not valid JSON",
            """{"Version":3}""" to "has no PhysicsSettings",
            """{"PhysicsSettings":[{$norm,"Vertices":[${vertex(0f, 0f)}]}]}""" to "needs at least two Vertices",
            """{"PhysicsSettings":[{$two}]}""" to "has no Normalization",
            """{"PhysicsSettings":[{$two,"Normalization":{"Position":{"Minimum":-1,"Default":0,"Maximum":1}}}]}""" to "has no Normalization.Angle",
            """{"PhysicsSettings":[{$two,$norm,"Input":[{"Weight":100,"Type":"X"}]}]}""" to "Input[0] has no Source",
            """{"PhysicsSettings":[{$two,$norm,"Input":[${input("P", "Spin")}]}]}""" to "unknown Type Spin",
            """{"PhysicsSettings":[{$two,$norm,"Output":[${output("P", "X", vertex = 5)}]}]}""" to "VertexIndex 5 is outside",
            """{"PhysicsSettings":[{$two,$norm,"Output":[{"Destination":{"Id":"P"},"Type":"X"}]}]}""" to "has no VertexIndex",
            """{"PhysicsSettings":[{$two,$norm,"Input":[${input("P", "X").replace("100.0", "\"a lot\"")}]}]}""" to "Weight is not a number"
        )
        for ((text, reason) in cases) {
            val e = error(text)
            assertTrue("$text -> $e", e is Live2DFormatException && e.message!!.contains("x.physics3.json") && e.message!!.contains(reason))
        }
    }

    @Test
    fun animatorLoadsThePhysicsAndRejectsABadFile() {
        val dir = Files.createTempDirectory("live2d").toFile()
        try {
            File(dir, "m.physics3.json").writeText(
                """{"PhysicsSettings":[{"Input":[${input("ParamAngleZ", "Angle")}],"Output":[${output("ParamHair", "Angle")}],
                   "Vertices":[${vertex(0f, 0f)},${vertex(10f, 10f)}],
                   "Normalization":{"Position":{"Minimum":-10,"Default":0,"Maximum":10},"Angle":{"Minimum":-10,"Default":0,"Maximum":10}}}]}"""
            )
            val settings = Model3Settings.parse("""{"FileReferences":{"Moc":"m.moc3","Physics":"m.physics3.json"}}""")
            val st = state(Triple("ParamAngleZ", -30f, 30f), Triple("ParamHair", -1f, 1f))
            val animator = CubismAnimator.load(settings, dir, st)
            animator.eyeBlink = null
            animator.breath = null
            st.set("ParamAngleZ", 30f)
            st.saveParameters()
            animator.update(1f / 60)
            // Hangs at rest for the current input when the model appears; output not saved
            assertEquals(tenDegrees, st.value("ParamHair")!!, 1e-4f)
            st.loadParameters()
            assertEquals(0f, st.value("ParamHair")!!, 0f)

            File(dir, "m.physics3.json").writeText("""{"PhysicsSettings":[{}]}""")
            val e = runCatching { CubismAnimator.load(settings, dir, st) }.exceptionOrNull()
            assertTrue("$e", e is Live2DFormatException && e.message!!.contains("m.physics3.json"))
            File(dir, "m.physics3.json").delete()
            val missing = runCatching { CubismAnimator.load(settings, dir, st) }.exceptionOrNull()
            assertTrue("$missing", missing is Live2DFormatException && missing.message!!.contains("missing"))
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---- simulation -------------------------------------------------------------------------

    @Test
    fun outputFollowsAnInputStepWithDelayThenSettles() {
        val st = state(Triple("ParamAngleZ", -30f, 30f), Triple("ParamHair", -1f, 1f))
        val sim = PhysicsSimulator(physics(input("ParamAngleZ", "Angle"), output("ParamHair", "Angle"), listOf(vertex(10f, 10f, mobility = 0.8f))))
        run(sim, st, 0.5f, 60)
        assertEquals(0f, st.value("ParamHair")!!, 1e-6f)
        st.set("ParamAngleZ", 30f)   // full tilt = 10 degrees
        repeat(3) { sim.update(1f / 60, st) }
        val early = st.value("ParamHair")!!
        assertTrue("lags: $early", early > 0f && early < 0.3f * tenDegrees)
        var peak = early
        repeat(60) {
            sim.update(1f / 60, st)
            peak = maxOf(peak, st.value("ParamHair")!!)
        }
        assertTrue("reaches the rest angle: $peak", peak > 0.9f * tenDegrees)
        run(sim, st, 10f, 60)
        assertEquals(tenDegrees, st.value("ParamHair")!!, 1e-3f)
    }

    @Test
    fun gravityAndWindSetTheRestAngle() {
        val quarter = (-PI / 4).toFloat()   // pulled toward +x: clockwise from straight down the chain
        for ((gravity, wind) in listOf("""{"X":1,"Y":-1}""" to """{"X":0,"Y":0}""", """{"X":0,"Y":-1}""" to """{"X":1,"Y":0}""")) {
            val st = state(Triple("ParamHair", -10f, 10f), Triple("ParamHairX", -100f, 100f))
            val sim = PhysicsSimulator(
                physics("", output("ParamHair", "Angle") + "," + output("ParamHairX", "X"), gravity = gravity, wind = wind)
            )
            sim.update(1f / 60, st)
            assertEquals(quarter, st.value("ParamHair")!!, 1e-4f)
            run(sim, st, 2f, 60)
            assertEquals(quarter, st.value("ParamHair")!!, 1e-3f)
            assertEquals(10f / kotlin.math.sqrt(2f), st.value("ParamHairX")!!, 1e-2f)
        }
    }

    @Test
    fun outputsAreClampedToTheParameterRange() {
        val st = state(Triple("ParamAngleZ", -30f, 30f), Triple("ParamHair", -1f, 1f))
        val sim = PhysicsSimulator(physics(input("ParamAngleZ", "Angle"), output("ParamHair", "Angle", scale = 100f)))
        st.set("ParamAngleZ", 30f)
        sim.update(1f / 60, st)
        assertEquals(1f, st.value("ParamHair")!!, 0f)
        st.set("ParamAngleZ", -30f)
        run(sim, st, 5f, 60)
        assertEquals(-1f, st.value("ParamHair")!!, 0f)
    }

    @Test
    fun theMotionDoesNotDependOnTheFrameRate() {
        // A single pendulum after the head turns, and a two-segment chain following a swaying head
        fun simulate(fps: Int, chain: Boolean): List<Float> {
            val st = state(Triple("ParamAngleX", -30f, 30f), Triple("ParamHair", -10f, 10f))
            val sim = PhysicsSimulator(
                if (chain) physics(
                    input("ParamAngleX", "X", weight = 50f), output("ParamHair", "Angle", vertex = 2),
                    listOf(vertex(5f, 5f, 0.95f, 0.9f, 1.5f), vertex(10f, 5f, 0.9f, 0.8f, 1f))
                ) else physics(input("ParamAngleX", "X"), output("ParamHair", "Angle"), listOf(vertex(10f, 10f, 0.95f, 0.9f, 1.5f)))
            )
            sim.update(1f / fps, st)
            val samples = ArrayList<Float>()
            repeat(2 * fps) { frame ->
                val t = (frame + 1).toFloat() / fps
                // The head turns over 0.2 s, or sways at 1 Hz
                val head = if (chain) kotlin.math.sin(2f * PI.toFloat() * t) else (t / 0.2f).coerceAtMost(1f)
                st.set("ParamAngleX", 30f * head)
                sim.update(1f / fps, st)
                if ((frame + 1) % (fps / 10) == 0) samples += st.value("ParamHair")!!
            }
            return samples
        }
        for (chain in listOf(false, true)) {
            val slow = simulate(30, chain)
            val fast = simulate(120, chain)
            assertEquals(20, slow.size)
            assertTrue("it swings: $slow", slow.any { abs(it) > 0.2f })
            slow.zip(fast).forEachIndexed { i, (a, b) -> assertEquals("chain=$chain sample $i: $slow vs $fast", a, b, 0.05f) }
        }
    }

    @Test
    fun reflectFlagsNegate() {
        fun rest(inputReflect: Boolean, outputReflect: Boolean): Float {
            val st = state(Triple("ParamAngleZ", -30f, 30f), Triple("ParamHair", -1f, 1f))
            val sim = PhysicsSimulator(
                physics(input("ParamAngleZ", "Angle", reflect = inputReflect), output("ParamHair", "Angle", reflect = outputReflect))
            )
            st.set("ParamAngleZ", 30f)
            sim.update(1f / 60, st)
            return st.value("ParamHair")!!
        }
        assertEquals(tenDegrees, rest(false, false), 1e-4f)
        assertEquals(-tenDegrees, rest(true, false), 1e-4f)
        assertEquals(-tenDegrees, rest(false, true), 1e-4f)
        assertEquals(tenDegrees, rest(true, true), 1e-4f)
    }

    @Test
    fun weightsScaleInputsAndBlendOutputs() {
        val st = state(Triple("ParamAngleZ", -30f, 30f), Triple("ParamHair", -1f, 1f))
        val sim = PhysicsSimulator(physics(input("ParamAngleZ", "Angle", weight = 50f), output("ParamHair", "Angle", weight = 50f)))
        st.set("ParamAngleZ", 30f)
        st.set("ParamHair", 1f)
        sim.update(1f / 60, st)
        assertEquals(1f + (tenDegrees / 2 - 1f) * 0.5f, st.value("ParamHair")!!, 1e-4f)
    }

    @Test
    fun zeroInputStaysStill() {
        val st = state(Triple("ParamAngleX", -30f, 30f), Triple("ParamHair", -1f, 1f), Triple("ParamHairY", -1f, 1f))
        val sim = PhysicsSimulator(
            physics(
                input("ParamAngleX", "X") + "," + input("ParamAngleX", "Angle"),
                output("ParamHair", "Angle", vertex = 2) + "," + output("ParamHairY", "Y", vertex = 2),
                listOf(vertex(5f, 5f, 1f), vertex(10f, 5f, 1f))   // undamped
            )
        )
        val frames = floatArrayOf(1f / 60, 1f / 30, 1f / 144, 0.05f, 0.002f)
        repeat(3000) { sim.update(frames[it % frames.size], st) }
        assertEquals(0f, st.value("ParamHair")!!, 1e-5f)
        assertEquals(0f, st.value("ParamHairY")!!, 1e-4f)
    }

    @Test
    fun resetPutsTheChainBackAtRest() {
        val st = state(Triple("ParamAngleX", -30f, 30f), Triple("ParamHair", -1f, 1f))
        val sim = PhysicsSimulator(physics(input("ParamAngleX", "X"), output("ParamHair", "Angle")))
        sim.update(1f / 60, st)
        st.set("ParamAngleX", 30f)
        repeat(5) { sim.update(1f / 60, st) }
        assertTrue(abs(st.value("ParamHair")!!) > 0.01f)
        sim.reset()
        sim.update(1f / 60, st)
        assertEquals(0f, st.value("ParamHair")!!, 1e-6f)
    }
}
