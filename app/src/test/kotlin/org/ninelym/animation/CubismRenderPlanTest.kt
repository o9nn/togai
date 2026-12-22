package org.ninelym.animation

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Offscreen group membership and the drawing sequence of [CubismRenderPlan], on synthetic models. */
class CubismRenderPlanTest {

    // Parts: 0 root, 1 (child of 0, owns group 0), 2 (child of 1, owns group 1), 3 (child of 0)
    private val partParents = intArrayOf(-1, 0, 1, 0)
    private val partOffscreens = intArrayOf(-1, 0, 1, -1)
    private val owners = intArrayOf(1, 2)
    // Drawables 0..4 in parts 0, 1, 2, 3, 2
    private val drawableParts = intArrayOf(0, 1, 2, 3, 2)

    @Test
    fun drawablesAndGroupsGoIntoTheirInnermostGroup() {
        val plan = CubismRenderPlan(partParents, partOffscreens, owners, drawableParts)
        assertArrayEquals(intArrayOf(-1, 0, 1, -1, 1), plan.drawableGroups)
        assertArrayEquals(intArrayOf(-1, 0), plan.offscreenParents)
        assertArrayEquals(intArrayOf(1, 2), plan.offscreenDepths)
        assertEquals(2, plan.maxDepth)
    }

    @Test
    fun theSequenceNestsGroupsInRenderOrder() {
        val plan = CubismRenderPlan(partParents, partOffscreens, owners, drawableParts)
        val out = IntArray(5 + 2 * 2)
        // Purism Core gives a group the render order just before its contents
        val drawableOrders = intArrayOf(0, 2, 4, 6, 5)
        val groupOrders = intArrayOf(1, 3)
        val n = plan.sequence(drawableOrders, groupOrders, out)
        assertEquals(9, n)
        // d0, begin g0, d1, begin g1, d2, d4, end g1, end g0, d3 (begin g = 5 + g, end g = 7 + g)
        assertArrayEquals(intArrayOf(0, 5, 1, 6, 2, 4, 8, 7, 3), out)
        assertTrue(plan.isDraw(4) && plan.isBegin(5) && plan.isBegin(6) && plan.isEnd(7) && plan.isEnd(8))
        assertEquals(1, plan.group(6))
        assertEquals(1, plan.group(8))
        // A changed order (d4 before d2) is picked up the next frame
        drawableOrders[4] = 3
        drawableOrders[2] = 5
        plan.sequence(drawableOrders, groupOrders, out)
        assertArrayEquals(intArrayOf(0, 5, 1, 6, 4, 2, 8, 7, 3), out)
    }

    @Test
    fun withoutGroupsTheSequenceIsTheRenderOrder() {
        val plan = CubismRenderPlan(intArrayOf(-1, 0), intArrayOf(-1, -1), IntArray(0), intArrayOf(1, 0, 1, 0))
        assertEquals(0, plan.maxDepth)
        assertTrue(plan.drawableGroups.all { it == -1 })
        val out = IntArray(4)
        assertEquals(4, plan.sequence(intArrayOf(3, 1, 0, 2), IntArray(0), out))
        assertArrayEquals(intArrayOf(2, 1, 3, 0), out)
    }

    @Test
    fun malformedHierarchiesDoNotLoop() {
        // Parts 0 and 1 are each other's parent, and each owns a group
        val plan = CubismRenderPlan(intArrayOf(1, 0), intArrayOf(0, 1), intArrayOf(0, 1), intArrayOf(0, 1))
        val out = IntArray(2 + 4)
        val n = plan.sequence(intArrayOf(1, 3), intArrayOf(0, 2), out)
        assertEquals(6, n)
        assertTrue(plan.maxDepth <= 2)
    }
}
