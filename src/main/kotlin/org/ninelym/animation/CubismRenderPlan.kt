package org.ninelym.animation

/**
 * Which drawables and offscreen groups (Cubism 5.3) go into which offscreen group, and the order
 * to draw them in each frame. Plain Kotlin, no GL.
 *
 * A part with an offscreen index owns that offscreen group: the drawables of the part and of its
 * descendant parts are drawn into the group's texture, unless a nearer descendant part owns a group
 * of its own (groups nest). Purism Core gives each group a render order just before its contents
 * (same numbering as the drawables), and leaves the owner part's opacity out of the contents'
 * opacities (it is in the group's opacity instead).
 *
 * [sequence] turns the current render orders into a flat list of steps: [isDraw] steps draw a
 * drawable into the current target, [isBegin] steps start drawing into a new group texture,
 * [isEnd] steps composite the group back onto the target below. Without offscreen groups the
 * sequence is just the drawables by render order.
 */
class CubismRenderPlan(
    partParents: IntArray,
    partOffscreenIndices: IntArray,
    offscreenOwnerParts: IntArray,
    drawableParentParts: IntArray
) {
    /** Number of drawables. */
    val drawableCount: Int = drawableParentParts.size

    /** Number of offscreen groups. */
    val offscreenCount: Int = offscreenOwnerParts.size

    /** Innermost offscreen group each drawable is drawn into (-1: drawn straight onto the view). */
    val drawableGroups: IntArray

    /** Offscreen group each offscreen group is drawn into (-1: composited onto the view). */
    val offscreenParents: IntArray

    /** Nesting depth of each offscreen group (1 for top-level groups). */
    val offscreenDepths: IntArray

    /** Deepest nesting: how many group textures are needed at once. */
    val maxDepth: Int

    // Members of each group (index 0 = the view, g + 1 = group g), encoded as in [sequence]
    private val members: Array<IntArray>
    private val stepCount = drawableCount + 2 * offscreenCount

    init {
        fun groupOfPart(start: Int): Int {
            var part = start
            var steps = 0
            while (part in partParents.indices && steps++ <= partParents.size) {
                val o = partOffscreenIndices.getOrElse(part) { -1 }
                if (o in 0 until offscreenCount) return o
                part = partParents[part]
            }
            return -1
        }
        drawableGroups = IntArray(drawableCount) { groupOfPart(drawableParentParts[it]) }
        offscreenParents = IntArray(offscreenCount) { o ->
            val owner = offscreenOwnerParts[o]
            val parent = if (owner in partParents.indices) groupOfPart(partParents[owner]) else -1
            if (parent == o) -1 else parent
        }
        fun depthOf(o: Int): Int {
            var depth = 1
            var g = offscreenParents[o]
            while (g >= 0 && depth <= offscreenCount) { depth++; g = offscreenParents[g] }
            return depth
        }
        // A cycle (malformed model) would never close a group: draw such groups at the top level
        for (o in 0 until offscreenCount) if (depthOf(o) > offscreenCount) offscreenParents[o] = -1
        offscreenDepths = IntArray(offscreenCount) { depthOf(it) }
        maxDepth = offscreenDepths.maxOrNull() ?: 0
        val lists = Array(offscreenCount + 1) { ArrayList<Int>() }
        for (d in 0 until drawableCount) lists[drawableGroups[d] + 1] += d
        for (o in 0 until offscreenCount) lists[offscreenParents[o] + 1] += drawableCount + o
        members = Array(lists.size) { lists[it].toIntArray() }
    }

    /** True when step [step] draws drawable [step]. */
    fun isDraw(step: Int): Boolean = step < drawableCount

    /** True when [step] starts drawing into the texture of offscreen group [group] (step). */
    fun isBegin(step: Int): Boolean = step >= drawableCount && step < drawableCount + offscreenCount

    /** True when [step] composites offscreen group [group] (step) onto the target below it. */
    fun isEnd(step: Int): Boolean = step >= drawableCount + offscreenCount

    /** Offscreen group of a begin or end [step]. */
    fun group(step: Int): Int = if (isBegin(step)) step - drawableCount else step - drawableCount - offscreenCount

    /**
     * Writes the drawing steps for the current render orders into [out] (sized at least
     * drawables + 2 × offscreen groups) and returns how many there are: each target's members in
     * ascending render order, a group's members between its begin and end steps.
     */
    fun sequence(drawableRenderOrders: IntArray, offscreenRenderOrders: IntArray, out: IntArray): Int {
        require(out.size >= stepCount) { "The step array must hold at least $stepCount steps" }
        fun order(item: Int): Int =
            if (item < drawableCount) drawableRenderOrders[item] else offscreenRenderOrders.getOrElse(item - drawableCount) { Int.MAX_VALUE }
        for (list in members) sortByOrder(list) { order(it) }
        var n = 0
        fun emit(target: Int) {
            for (item in members[target]) {
                if (item < drawableCount) {
                    out[n++] = item
                } else {
                    val g = item - drawableCount
                    out[n++] = drawableCount + g
                    emit(g + 1)
                    out[n++] = drawableCount + offscreenCount + g
                }
            }
        }
        emit(0)
        return n
    }

    private fun sortByOrder(list: IntArray, order: (Int) -> Int) {
        // Insertion sort: the order rarely changes between frames, so the list is nearly sorted
        for (i in 1 until list.size) {
            val item = list[i]
            val key = order(item)
            var j = i - 1
            while (j >= 0 && order(list[j]) > key) { list[j + 1] = list[j]; j-- }
            list[j + 1] = item
        }
    }
}
