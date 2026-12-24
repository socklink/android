package sols.sync.agent.desktop

import kotlin.math.abs

/** A rectangle in screenshot pixels; [right] and [bottom] are exclusive. */
data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
    fun contains(x: Int, y: Int) = x in left until right && y in top until bottom
    fun contains(o: Box) = o.left >= left && o.top >= top && o.right <= right && o.bottom <= bottom
}

/**
 * Works out which window the user is working in from what an action changed on the screen: a
 * dialog or app that just opened shows up as one large changed area.
 */
object ActiveWindow {
    /** Size the screenshots are reduced to before comparing. */
    const val COLUMNS = 240
    const val ROWS = 135
    private const val TOLERANCE = 36

    data class Change(val any: Boolean, val window: Box?)

    /** Compares two [COLUMNS]×[ROWS] ARGB images of a [width]×[height] screen. */
    fun compare(before: IntArray, after: IntArray, width: Int, height: Int): Change {
        val changed = BooleanArray(COLUMNS * ROWS) { differs(before[it], after[it]) }
        val count = changed.count { it }
        val largest = largestArea(changed)
        val window = largest?.takeIf {
            it.width >= COLUMNS * 0.12 && it.height >= ROWS * 0.12 && it.width * it.height <= COLUMNS * ROWS * 0.9
        }?.let {
            Box(it.left * width / COLUMNS, it.top * height / ROWS, it.right * width / COLUMNS, it.bottom * height / ROWS)
        }
        return Change(count > 0, window)
    }

    /**
     * The window to work in after a change. Something changing inside the current window is
     * that window reacting, not a new one.
     */
    fun next(current: Box?, change: Box?): Box? = when {
        change == null -> current
        current != null && current.contains(change) -> current
        else -> change
    }

    private fun differs(a: Int, b: Int) =
        abs((a shr 16 and 255) - (b shr 16 and 255)) + abs((a shr 8 and 255) - (b shr 8 and 255)) + abs((a and 255) - (b and 255)) > TOLERANCE

    /** Bounds of the biggest connected changed area, bridging gaps of up to two cells. */
    private fun largestArea(changed: BooleanArray): Box? {
        val seen = BooleanArray(changed.size)
        val queue = IntArray(changed.size)
        var best: Box? = null
        var bestCount = 0
        for (start in changed.indices) {
            if (!changed[start] || seen[start]) continue
            var head = 0
            var tail = 0
            queue[tail++] = start
            seen[start] = true
            var l = COLUMNS; var t = ROWS; var r = 0; var b = 0
            while (head < tail) {
                val i = queue[head++]
                val x = i % COLUMNS
                val y = i / COLUMNS
                l = minOf(l, x); r = maxOf(r, x + 1); t = minOf(t, y); b = maxOf(b, y + 1)
                for (ny in maxOf(0, y - 3)..minOf(ROWS - 1, y + 3)) for (nx in maxOf(0, x - 3)..minOf(COLUMNS - 1, x + 3)) {
                    val n = ny * COLUMNS + nx
                    if (changed[n] && !seen[n]) { seen[n] = true; queue[tail++] = n }
                }
            }
            if (tail > bestCount) { bestCount = tail; best = Box(l, t, r, b) }
        }
        return best
    }
}
