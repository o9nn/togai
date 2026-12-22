package org.ninelym.animation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

/** The Live2D file formats and animation (pure Kotlin: no native library needed). */
class Live2DAnimationTest {

    private fun state(
        vararg params: Triple<String, Float, Float>,
        defaults: Map<String, Float> = emptyMap(),
        parts: List<String> = emptyList()
    ) = ModelState(
        params.map { it.first },
        FloatArray(params.size) { params[it].second },
        FloatArray(params.size) { params[it].third },
        FloatArray(params.size) { defaults[params[it].first] ?: 0f },
        parts
    )

    private fun motion(curves: String, duration: Float = 2f, loop: Boolean = false, restricted: Boolean = true, fadeIn: Float = 0f, fadeOut: Float = 0f) =
        Motion3.parse(
            """{"Version":3,"Meta":{"Duration":$duration,"Fps":30,"Loop":$loop,"AreBeziersRestricted":$restricted,
               "FadeInTime":$fadeIn,"FadeOutTime":$fadeOut},"Curves":[$curves]}"""
        )

    // ---- model3.json ------------------------------------------------------------------------

    private val model3 = """
        {
          "Version": 3,
          "FileReferences": {
            "Moc": "hiyori.moc3",
            "Textures": ["hiyori.2048/texture_00.png", "hiyori.2048/texture_01.png"],
            "Physics": "hiyori.physics3.json",
            "Pose": "hiyori.pose3.json",
            "DisplayInfo": "hiyori.cdi3.json",
            "Expressions": [{"Name": "happy", "File": "exp/happy.exp3.json"}, {"Name": "sad", "File": "exp/sad.exp3.json"}],
            "Motions": {
              "Idle": [{"File": "motion/idle_01.motion3.json", "FadeInTime": 0.5, "FadeOutTime": 0.7}],
              "TapBody": [{"File": "motion/tap.motion3.json", "Sound": "sounds/tap.wav"}]
            }
          },
          "Groups": [
            {"Target": "Parameter", "Name": "EyeBlink", "Ids": ["ParamEyeLOpen", "ParamEyeROpen"]},
            {"Target": "Parameter", "Name": "LipSync", "Ids": ["ParamMouthOpenY"]}
          ],
          "HitAreas": [{"Id": "HitArea", "Name": "Body"}, {"Id": "HitAreaHead", "Name": "Head"}],
          "Layout": {"CenterX": 0, "Width": 2.0}
        }
    """.trimIndent()

    @Test
    fun model3JsonIsParsed() {
        val s = Model3Settings.parse(model3)
        assertEquals(3, s.version)
        assertEquals("hiyori.moc3", s.moc)
        assertEquals(listOf("hiyori.2048/texture_00.png", "hiyori.2048/texture_01.png"), s.textures)
        assertEquals("hiyori.physics3.json", s.physics)
        assertEquals("hiyori.pose3.json", s.pose)
        assertEquals("hiyori.cdi3.json", s.displayInfo)
        assertEquals(listOf(ExpressionReference("happy", "exp/happy.exp3.json"), ExpressionReference("sad", "exp/sad.exp3.json")), s.expressions)
        assertEquals(listOf("Idle", "TapBody"), s.motionGroups.keys.toList())
        assertEquals(MotionReference("motion/idle_01.motion3.json", 0.5f, 0.7f), s.motionGroups["Idle"]!![0])
        assertEquals("sounds/tap.wav", s.motionGroups["TapBody"]!![0].sound)
        assertEquals(listOf("ParamEyeLOpen", "ParamEyeROpen"), s.eyeBlinkParameterIds)
        assertEquals(listOf("ParamMouthOpenY"), s.lipSyncParameterIds)
        assertEquals(listOf(HitArea("HitArea", "Body"), HitArea("HitAreaHead", "Head")), s.hitAreas)
        assertEquals(2f, s.layout["Width"])
        assertTrue("sounds/tap.wav" in s.referencedFiles())
        assertEquals(11, s.referencedFiles().size)   // moc, 2 textures, physics, pose, cdi, 2 expressions, 2 motions, 1 sound
    }

    @Test
    fun optionalModel3EntriesMayBeAbsent() {
        val s = Model3Settings.parse("""{"Version":3,"FileReferences":{"Moc":"a.moc3","Textures":["t.png"]}}""")
        assertNull(s.physics)
        assertNull(s.pose)
        assertTrue(s.expressions.isEmpty() && s.motionGroups.isEmpty() && s.hitAreas.isEmpty())
        assertTrue(s.eyeBlinkParameterIds.isEmpty() && s.lipSyncParameterIds.isEmpty())
    }

    @Test
    fun malformedModel3JsonFailsWithTheReason() {
        fun error(text: String) = try {
            Model3Settings.parse(text, "x.model3.json"); fail("parsed: $text"); ""
        } catch (e: Live2DFormatException) {
            e.message!!
        }
        assertTrue(error("{nope").contains("x.model3.json is not valid JSON"))
        assertTrue(error("""{"Version":3}""").contains("no FileReferences"))
        assertTrue(error("""{"FileReferences":{"Textures":[]}}""").contains("FileReferences.Moc"))
        assertTrue(error("""{"FileReferences":{"Moc":"a.moc3","Motions":{"Idle":{}}}}""").contains("motion group Idle"))
    }

    // ---- motion curves ----------------------------------------------------------------------

    @Test
    fun linearSegmentsInterpolateAndHoldTheirEnds() {
        val m = motion("""{"Target":"Parameter","Id":"P","Segments":[0,0, 0,1,10, 0,2,-10]}""")
        val c = m.curves.single()
        assertEquals(2, c.segments.size)
        assertEquals(SegmentType.LINEAR, c.segments[0].type)
        assertEquals(0f, m.valueAt(c, -1f), 1e-6f)
        assertEquals(5f, m.valueAt(c, 0.5f), 1e-5f)
        assertEquals(10f, m.valueAt(c, 1f), 1e-5f)
        assertEquals(0f, m.valueAt(c, 1.5f), 1e-5f)
        assertEquals(-10f, m.valueAt(c, 2f), 1e-5f)
        assertEquals(-10f, m.valueAt(c, 5f), 1e-5f)
    }

    @Test
    fun steppedAndInverseSteppedSegments() {
        val m = motion("""{"Target":"Parameter","Id":"P","Segments":[0,1, 2,1,5, 3,2,9]}""")
        val c = m.curves.single()
        assertEquals(listOf(SegmentType.STEPPED, SegmentType.INVERSE_STEPPED), c.segments.map { it.type })
        assertEquals(1f, m.valueAt(c, 0.99f), 0f)   // stepped holds the start value
        assertEquals(5f, m.valueAt(c, 1f), 0f)
        assertEquals(9f, m.valueAt(c, 1.01f), 0f)   // inverse stepped jumps right after the start
        assertEquals(9f, m.valueAt(c, 1.9f), 0f)
    }

    @Test
    fun restrictedBezierUsesTheTimeFraction() {
        // Control points at the thirds: the time polynomial is linear, so both evaluations agree
        val m = motion("""{"Target":"Parameter","Id":"P","Segments":[0,0, 1,0.333333,1, 0.666667,1, 1,0]}""")
        val c = m.curves.single()
        assertEquals(SegmentType.BEZIER, c.segments.single().type)
        // B(0.5) for values 0,1,1,0 = 3*0.25*0.5 + 3*0.5*0.25 = 0.75
        assertEquals(0.75f, m.valueAt(c, 0.5f), 1e-5f)
        assertEquals(0f, m.valueAt(c, 0f), 1e-6f)
        assertEquals(0f, m.valueAt(c, 1f), 1e-6f)
        val unrestricted = Motion3.evaluate(c, 0.5f, beziersRestricted = false)
        assertEquals(0.75f, unrestricted, 1e-4f)
    }

    @Test
    fun unrestrictedBezierSolvesForTime() {
        // Control-point times bunched at the start: x(s) reaches 0.5 well before s = 0.5
        val seg = MotionSegment(SegmentType.BEZIER, 0f, 0f, 1f, 1f, c1Time = 0f, c1Value = 0f, c2Time = 0f, c2Value = 1f)
        val s = Motion3.bezierParameterForTime(seg, 0.5f)
        assertEquals(0.5f, s * s * s, 1e-4f)                   // x(s) = s³ here
        val expected = 3 * (1 - s) * s * s + s * s * s           // value polynomial at s
        assertEquals(expected, Motion3.evaluateSegment(seg, 0.5f, beziersRestricted = false), 1e-4f)
        // Restricted evaluation would use s = 0.5 instead
        assertEquals(0.5f, Motion3.evaluateSegment(seg, 0.5f, beziersRestricted = true), 1e-4f)
    }

    @Test
    fun malformedSegmentsAreRejected() {
        for (segments in listOf("[0]", "[0,0, 7,1,1]", "[0,0, 1,0.3,1, 0.6]")) {
            try {
                motion("""{"Target":"Parameter","Id":"P","Segments":$segments}""")
                fail("accepted $segments")
            } catch (e: Live2DFormatException) {
                assertTrue(e.message!!.contains("curve P"))
            }
        }
    }

    // ---- motion playback --------------------------------------------------------------------

    @Test
    fun loopingMotionRepeats() {
        val st = state(Triple("P", -100f, 100f))
        val m = motion("""{"Target":"Parameter","Id":"P","Segments":[0,0, 0,2,20]}""", duration = 2f, loop = true)
        val player = MotionPlayer()
        assertTrue(player.start(m, MotionPriority.NORMAL, 0f))
        player.update(0.5f, st); assertEquals(5f, st.values[0], 1e-4f)
        player.update(2.5f, st); assertEquals(5f, st.values[0], 1e-4f)
        player.update(41.5f, st); assertEquals(15f, st.values[0], 1e-4f)
        assertFalse(player.isFinished)
    }

    @Test
    fun nonLoopingMotionEndsAfterItsDuration() {
        val st = state(Triple("P", -100f, 100f))
        val player = MotionPlayer()
        player.start(motion("""{"Target":"Parameter","Id":"P","Segments":[0,0, 0,2,20]}"""), MotionPriority.NORMAL, 0f)
        player.update(1f, st)
        assertEquals(10f, st.values[0], 1e-4f)
        player.update(2f, st)
        assertTrue(player.isFinished)
        assertEquals(MotionPriority.NONE, player.currentPriority)
    }

    @Test
    fun fadeInAndFadeOutWeightTheMotion() {
        val st = state(Triple("P", -100f, 100f))
        val player = MotionPlayer()
        // constant curve at 10, 1 s fade in, 1 s fade out, 4 s long
        player.start(motion("""{"Target":"Parameter","Id":"P","Segments":[0,10, 0,4,10]}""", duration = 4f, fadeIn = 1f, fadeOut = 1f), MotionPriority.NORMAL, 0f)
        player.update(0f, st); assertEquals(0f, st.values[0], 1e-5f)
        player.update(0.5f, st); assertEquals(5f, st.values[0], 1e-4f)          // ease(0.5) = 0.5
        st.values[0] = 0f
        player.update(2f, st); assertEquals(10f, st.values[0], 1e-4f)           // fully in
        st.values[0] = 0f
        player.update(3.5f, st); assertEquals(5f, st.values[0], 1e-4f)          // half way out
    }

    @Test
    fun modelSettingsFadesOverrideTheMotionsAndCurveFadesOverrideBoth() {
        val st = state(Triple("A", -100f, 100f), Triple("B", -100f, 100f))
        val m = motion(
            """{"Target":"Parameter","Id":"A","Segments":[0,10, 0,4,10]},
               {"Target":"Parameter","Id":"B","FadeInTime":0,"Segments":[0,10, 0,4,10]}""",
            duration = 4f, fadeIn = 1f
        )
        val player = MotionPlayer()
        player.start(m, MotionPriority.NORMAL, 0f, fadeInSeconds = 2f)
        player.update(1f, st)
        assertEquals(5f, st.values[0], 1e-4f)   // settings fade: 2 s, half way
        assertEquals(10f, st.values[1], 1e-4f)  // curve fade: 0 s
    }

    @Test
    fun prioritiesDecideWhetherAMotionStarts() {
        val m = motion("""{"Target":"Parameter","Id":"P","Segments":[0,0, 0,2,1]}""")
        val player = MotionPlayer()
        assertFalse(player.start(m, MotionPriority.NONE, 0f))
        assertTrue(player.start(m, MotionPriority.IDLE, 0f, "idle"))
        assertFalse(player.start(m, MotionPriority.IDLE, 0.1f))
        assertTrue(player.start(m, MotionPriority.NORMAL, 0.2f, "tap"))
        assertEquals("tap", player.currentMotionName)
        assertFalse(player.start(m, MotionPriority.NORMAL, 0.3f))
        assertFalse(player.start(m, MotionPriority.IDLE, 0.3f))
        assertTrue(player.start(m, MotionPriority.FORCE, 0.4f, "forced"))
        assertTrue(player.start(m, MotionPriority.FORCE, 0.5f, "forced again"))
        assertEquals(MotionPriority.FORCE, player.currentPriority)
    }

    @Test
    fun replacedMotionFadesOut() {
        val st = state(Triple("P", -100f, 100f), Triple("Q", -100f, 100f))
        val player = MotionPlayer()
        val a = motion("""{"Target":"Parameter","Id":"P","Segments":[0,10, 0,10,10]}""", duration = 10f, fadeOut = 1f)
        val b = motion("""{"Target":"Parameter","Id":"Q","Segments":[0,10, 0,10,10]}""", duration = 10f)
        player.start(a, MotionPriority.IDLE, 0f)
        player.start(b, MotionPriority.NORMAL, 1f)
        st.values[0] = 0f
        player.update(1.5f, st)
        assertEquals(5f, st.values[0], 1e-4f)   // a: half faded out
        player.update(2.01f, st)
        st.values[0] = 0f
        player.update(2.5f, st)
        assertEquals(0f, st.values[0], 0f)      // a: gone
        assertEquals(10f, st.values[1], 1e-4f)
    }

    @Test
    fun partOpacityModelCurvesAndEvents() {
        val st = state(Triple("ParamEyeLOpen", 0f, 1f), Triple("ParamMouthOpenY", 0f, 1f), parts = listOf("Arm"))
        val m = Motion3.parse(
            """{"Version":3,"Meta":{"Duration":2,"Loop":false,"FadeInTime":0,"FadeOutTime":0},
               "Curves":[{"Target":"PartOpacity","Id":"Arm","Segments":[0,0, 0,2,1]},
                         {"Target":"Model","Id":"EyeBlink","Segments":[0,0.25, 0,2,0.25]},
                         {"Target":"Model","Id":"LipSync","Segments":[0,0.5, 0,2,0.5]},
                         {"Target":"Model","Id":"Opacity","Segments":[0,0.5, 0,2,0.5]}],
               "UserData":[{"Time":0.5,"Value":"wave"},{"Time":1.5,"Value":"done"}]}"""
        )
        val player = MotionPlayer()
        player.start(m, MotionPriority.NORMAL, 0f)
        val first = player.update(1f, st, listOf("ParamEyeLOpen"), listOf("ParamMouthOpenY"))
        assertEquals(0.5f, st.partOpacities[0], 1e-5f)
        assertEquals(0.25f, st.values[0], 1e-5f)
        assertEquals(0.5f, st.values[1], 1e-5f)
        assertEquals(0.5f, st.opacity, 1e-5f)
        assertEquals(listOf("wave"), first.map { it.value })
        assertEquals(listOf("done"), player.update(1.6f, st).map { it.value })
    }

    // ---- expressions ------------------------------------------------------------------------

    private val expression = Exp3.parse(
        """{"Type":"Live2D Expression","FadeInTime":1.0,"FadeOutTime":0.5,"Parameters":[
             {"Id":"A","Value":2,"Blend":"Add"},{"Id":"M","Value":0.5,"Blend":"Multiply"},{"Id":"O","Value":-4,"Blend":"Overwrite"},
             {"Id":"D","Value":1}]}"""
    )

    @Test
    fun expressionBlendsAddMultiplyAndOverwrite() {
        assertEquals(ExpressionBlend.ADD, expression.parameters[3].blend)   // default blend
        val st = state(Triple("A", -10f, 10f), Triple("M", -10f, 10f), Triple("O", -10f, 10f), Triple("D", -10f, 10f),
            defaults = mapOf("A" to 1f, "M" to 4f, "O" to 4f))
        expression.apply(st, 1f)
        assertEquals(3f, st.values[0], 1e-6f)
        assertEquals(2f, st.values[1], 1e-6f)
        assertEquals(-4f, st.values[2], 1e-6f)
        assertEquals(1f, st.values[3], 1e-6f)
        st.reset()
        expression.apply(st, 0.5f)
        assertEquals(2f, st.values[0], 1e-6f)   // 1 + 2 × 0.5
        assertEquals(3f, st.values[1], 1e-6f)   // 4 × (1 + (0.5 − 1) × 0.5)
        assertEquals(0f, st.values[2], 1e-6f)   // 4 → −4, half way
    }

    @Test
    fun expressionsFadeInAndOut() {
        val st = state(Triple("A", -10f, 10f))
        val player = ExpressionPlayer()
        player.set("e", expression, 0f)
        st.reset(); player.update(0.5f, st)
        assertEquals(1f, st.values[0], 1e-4f)   // 2 × ease(0.5)
        st.reset(); player.update(1f, st)
        assertEquals(2f, st.values[0], 1e-4f)
        player.clear(2f)
        assertNull(player.currentName)
        st.reset(); player.update(2.25f, st)
        assertEquals(1f, st.values[0], 1e-4f)   // half way out (0.5 s fade)
        st.reset(); player.update(2.5f, st)
        assertEquals(0f, st.values[0], 1e-6f)
        assertEquals(0f, player.weightOf("e", 2.5f), 0f)
    }

    @Test
    fun switchingExpressionsCrossFades() {
        val other = Exp3(0.5f, 0.5f, listOf(ExpressionParameter("A", -2f, ExpressionBlend.ADD)))
        val st = state(Triple("A", -10f, 10f))
        val player = ExpressionPlayer()
        player.set("up", expression, 0f)
        player.set("down", other, 1f)
        assertEquals("down", player.currentName)
        st.reset(); player.update(1.25f, st)
        assertEquals(0f, st.values[0], 1e-4f)   // +2 × 0.5 − 2 × 0.5
        st.reset(); player.update(2f, st)
        assertEquals(-2f, st.values[0], 1e-4f)
    }

    // ---- blink, breath, lip sync, hit test, pose --------------------------------------------

    @Test
    fun eyeBlinkFollowsItsTiming() {
        val blink = EyeBlink(meanIntervalSeconds = 2f, closingSeconds = 0.1f, closedSeconds = 0.05f, openingSeconds = 0.2f, random = Random(7))
        assertEquals(1f, blink.update(0f), 0f)
        val start = blink.nextBlinkTime
        assertTrue("interval within [1, 3): $start", start >= 1f && start < 3f)
        assertEquals(1f, blink.update(start - 0.01f), 0f)
        assertEquals(0.5f, blink.update(start + 0.05f), 1e-4f)
        assertEquals(EyeBlink.Phase.CLOSING, blink.phase)
        assertEquals(0f, blink.update(start + 0.12f), 0f)
        assertEquals(0.5f, blink.update(start + 0.25f), 1e-4f)
        assertEquals(1f, blink.update(start + 0.36f), 0f)
        assertEquals(EyeBlink.Phase.OPEN, blink.phase)
        val next = blink.nextBlinkTime
        assertTrue(next >= start + 0.35f + 1f && next < start + 0.35f + 3f)
        // A long jump still runs the cycle and schedules the next blink after it
        val st = state(Triple("ParamEyeLOpen", 0f, 1f), defaults = mapOf("ParamEyeLOpen" to 0.8f))
        blink.apply(next + 0.12f, st, listOf("ParamEyeLOpen"))
        assertEquals(0f, st.values[0], 0f)
        st.reset()
        blink.apply(next + 0.25f, st, listOf("ParamEyeLOpen"))
        assertEquals(0.4f, st.values[0], 1e-4f)   // 0.8 × 0.5: the eye shape is kept
    }

    @Test
    fun lipSyncAndBreathMoveTheirParameters() {
        val st = state(Triple("ParamMouthOpenY", 0f, 1f), Triple("ParamBreath", 0f, 1f))
        val lip = LipSync()
        lip.level = 1.5f
        assertEquals(1f, lip.level, 0f)
        lip.level = 0.6f
        lip.apply(st, listOf("ParamMouthOpenY", "Missing"))
        assertEquals(0.6f, st.values[0], 1e-6f)
        lip.gain = 2f
        lip.apply(st, listOf("ParamMouthOpenY"))
        assertEquals(1f, st.values[0], 0f)   // clamped to the range
        Breath(periodSeconds = 4f).apply(1f, st)
        assertEquals(1f, st.values[1], 1e-5f)
    }

    @Test
    fun hitTestingUsesVertexBounds() {
        val positions = floatArrayOf(9f, 9f, /* drawable 1: */ 0f, 0f, 2f, 1f, 1f, 3f)
        assertEquals(listOf(0f, 0f, 2f, 3f), HitTesting.bounds(positions, 1, 3)!!.toList())
        assertTrue(HitTesting.contains(positions, 1, 3, 1f, 2f))
        assertTrue(HitTesting.contains(positions, 1, 3, 2f, 3f))
        assertFalse(HitTesting.contains(positions, 1, 3, 2.1f, 1f))
        assertFalse(HitTesting.contains(positions, 1, 0, 1f, 1f))
    }

    @Test
    fun poseCrossFadesTheSelectedPart() {
        val st = state(Triple("ArmA", 0f, 1f), Triple("ArmB", 0f, 1f), parts = listOf("ArmA", "ArmB", "ArmA2"))
        val pose = Pose3.parse("""{"Type":"Live2D Pose","FadeInTime":0.5,"Groups":[[{"Id":"ArmA","Link":["ArmA2"]},{"Id":"ArmB","Link":[]}]]}""")
        pose.update(0.1f, st)
        assertEquals(listOf(1f, 0f, 1f), st.partOpacities.toList())
        st.set("ArmB", 1f)
        pose.update(0.25f, st)
        assertEquals(0.5f, st.partOpacities[1], 1e-5f)
        assertEquals(0.7f, st.partOpacities[0], 1e-4f)   // limited to 15 % see-through: 1 − 0.15 / 0.5
        assertEquals(st.partOpacities[0], st.partOpacities[2], 0f)
        pose.update(0.25f, st)
        assertEquals(listOf(0f, 1f, 0f), st.partOpacities.toList())
    }

    @Test
    fun rendererBlendKinds() {
        assertEquals(CubismRenderer.BlendKind.NORMAL, CubismRenderer.blendKind(CubismCoreModel.BLEND_NORMAL, 0))
        assertEquals(CubismRenderer.BlendKind.ADDITIVE, CubismRenderer.blendKind(CubismCoreModel.BLEND_ADD_COMPATIBLE, 0))
        assertEquals(CubismRenderer.BlendKind.ADVANCED, CubismRenderer.blendKind(CubismCoreModel.BLEND_ADD or (2 shl 8), 0))
        assertEquals(CubismRenderer.BlendKind.ADVANCED, CubismRenderer.blendKind(CubismCoreModel.BLEND_MULTIPLY, 0))
        assertEquals(CubismRenderer.BlendKind.MULTIPLICATIVE, CubismRenderer.blendKind(CubismCoreModel.BLEND_MULTIPLY_COMPATIBLE, 0))
        assertEquals(CubismRenderer.BlendKind.ADVANCED, CubismRenderer.blendKind(CubismCoreModel.BLEND_NORMAL or (1 shl 8), 0))
        assertEquals(CubismRenderer.BlendKind.MULTIPLICATIVE, CubismRenderer.blendKind(0, CubismCoreModel.FLAG_BLEND_MULTIPLICATIVE))
        assertEquals(CubismRenderer.BlendKind.ADDITIVE, CubismRenderer.blendKind(0, CubismCoreModel.FLAG_BLEND_ADDITIVE or CubismCoreModel.FLAG_DOUBLE_SIDED))
        assertEquals(CubismRenderer.BlendKind.ADVANCED, CubismRenderer.blendKind(10 /* screen */, 0))
        assertEquals(CubismRenderer.BlendKind.NORMAL, CubismRenderer.blendKind(99 /* unknown: drawn as normal */, 0))
        assertTrue(10 in Live2DAvatar.SUPPORTED_BLEND_MODES)
        assertEquals((0..17).toSet(), Live2DAvatar.SUPPORTED_BLEND_MODES)
        assertFalse(18 in Live2DAvatar.SUPPORTED_BLEND_MODES)
    }

    // ---- the animator -----------------------------------------------------------------------

    @Test
    fun animatorPlaysIdleShowsMoodsAndAppliesLipSync() {
        val dir = Files.createTempDirectory("live2d").toFile()
        try {
            File(dir, "motions").mkdirs()
            File(dir, "motions/idle.motion3.json").writeText(
                """{"Version":3,"Meta":{"Duration":1,"Loop":true,"FadeInTime":0,"FadeOutTime":0},
                   "Curves":[{"Target":"Parameter","Id":"ParamAngleX","Segments":[0,5, 0,1,5]}]}"""
            )
            File(dir, "motions/happy_wave.motion3.json").writeText(
                """{"Version":3,"Meta":{"Duration":1,"Loop":false,"FadeInTime":0,"FadeOutTime":0},
                   "Curves":[{"Target":"Parameter","Id":"ParamAngleX","Segments":[0,-5, 0,1,-5]}]}"""
            )
            File(dir, "smile.exp3.json").writeText("""{"FadeInTime":0,"Parameters":[{"Id":"ParamMouthForm","Value":1,"Blend":"Overwrite"}]}""")
            val settings = Model3Settings.parse(
                """{"Version":3,"FileReferences":{"Moc":"m.moc3","Textures":[],
                   "Expressions":[{"Name":"Smile_Happy","File":"smile.exp3.json"}],
                   "Motions":{"Idle":[{"File":"motions/idle.motion3.json"}],"Happy":[{"File":"motions/happy_wave.motion3.json"}]}}}"""
            )
            val st = state(
                Triple("ParamAngleX", -30f, 30f), Triple("ParamMouthForm", -1f, 1f), Triple("ParamMouthOpenY", 0f, 1f),
                Triple("ParamEyeLOpen", 0f, 1f), defaults = mapOf("ParamEyeLOpen" to 1f)
            )
            val animator = CubismAnimator.load(settings, dir, st, Random(1))
            animator.eyeBlink = null
            assertEquals("Idle", animator.idleGroup)
            assertEquals(listOf("ParamEyeLOpen"), animator.eyeBlinkParameterIds)   // standard ids as fallback
            assertEquals(listOf("ParamMouthOpenY"), animator.lipSyncParameterIds)
            animator.update(0.1f)
            assertEquals(5f, st.values[0], 1e-4f)
            assertEquals("Smile_Happy" to "Happy", animator.showMood(listOf("happy", "smile")))
            animator.lipSync.level = 0.7f
            animator.update(0.1f)
            assertEquals(-5f, st.values[0], 1e-4f)
            assertEquals(1f, st.values[1], 1e-5f)
            assertEquals(0.7f, st.values[2], 1e-5f)
            // Back to idle once the reaction is over (updates step at most 0.5 s)
            repeat(3) { animator.update(0.4f) }
            animator.update(0.1f)
            assertEquals(5f, st.values[0], 1e-4f)
            assertEquals(null to null, animator.showMood(listOf("angry")))
            assertTrue(animator.startMotionFile("x/happy_wave.motion3.json"))
            assertFalse(animator.startMotion("Nope", 0))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun animatorReportsMissingFiles() {
        val dir = Files.createTempDirectory("live2d").toFile()
        try {
            val settings = Model3Settings.parse("""{"FileReferences":{"Moc":"m.moc3","Motions":{"Idle":[{"File":"gone.motion3.json"}]}}}""")
            val error = runCatching { CubismAnimator.load(settings, dir, state(Triple("P", 0f, 1f))) }.exceptionOrNull()
            assertTrue("$error", error is Live2DFormatException && error.message!!.contains("gone.motion3.json"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
