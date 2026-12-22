package app.mosaicos.qourier.send

import app.mosaicos.qourier.core.Preset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** When the renderer replaces a code, on a screen that now and then misses a refresh. */
class FlipScheduleTest {

    @Test
    fun `codes change every hold refreshes when none is missed`() {
        for (hold in 2..8) {
            assertEquals(List(50) { it * hold.toLong() }, flips(hold, refreshes = 0L until 50L * hold))
        }
    }

    @Test
    fun `a code that went up late still gets two refreshes, and the phase is kept`() {
        // Refresh 2 is missed: that flip happens at 3, and 4 would cut it short.
        assertEquals(listOf(0L, 3L, 6L, 8L), flips(hold = 2, refreshes = listOf(0L, 1L, 3L, 4L, 5L, 6L, 7L, 8L)))
        // With a longer hold there is room to spare, so nothing has to wait.
        assertEquals(listOf(0L, 5L, 8L), flips(hold = 4, refreshes = listOf(0L, 1L, 2L, 3L, 5L, 6L, 7L, 8L)))
    }

    @Test
    fun `no code is cut short however many refreshes are missed`() {
        val rnd = Random(1)
        for (hold in 2..8) {
            val flips = flips(hold, (0L until 20_000L).filter { rnd.nextDouble() > 0.2 })
            assertTrue(flips.zipWithNext().all { (a, b) -> b - a >= Preset.MIN_HOLD_REFRESHES })
        }
    }

    @Test
    fun `a code keeps its two refreshes when the hold changes`() {
        // Up at 92 with a hold of 4; at 93 the screen turns out slower and the hold becomes 3.
        assertEquals(96L, firstFlip(vsync = 93, shownSince = 92, offset = 0, hold = 3))
        // Up long enough: the change can happen at once.
        assertEquals(93L, firstFlip(vsync = 93, shownSince = 91, offset = 0, hold = 3))
        // Nothing on screen yet.
        assertEquals(0L, firstFlip(vsync = 0, shownSince = Long.MIN_VALUE / 2, offset = 0, hold = 2))
    }

    @Test
    fun `no code is cut short however often the hold changes`() {
        val rnd = Random(2)
        var hold = 2
        var next = firstFlip(0, Long.MIN_VALUE / 2, 0, hold)
        val flips = ArrayList<Long>()
        for (vsync in 0L until 50_000L) {
            if (rnd.nextDouble() < 0.1) continue // a missed refresh
            if (rnd.nextDouble() < 0.1) {
                hold = 2 + rnd.nextInt(7)
                next = firstFlip(vsync, flips.lastOrNull() ?: (Long.MIN_VALUE / 2), 0, hold)
            }
            if (vsync < next) continue
            flips.add(vsync)
            next = nextFlip(vsync, 0, hold)
        }
        assertTrue(flips.size > 5_000)
        assertTrue(flips.zipWithNext().all { (a, b) -> b - a >= Preset.MIN_HOLD_REFRESHES })
    }

    /** The refreshes a code goes up at, given the ones the renderer is called for. */
    private fun flips(hold: Int, refreshes: Iterable<Long>): List<Long> {
        val flips = ArrayList<Long>()
        var next = nextPhase(-1, 0, hold)
        for (vsync in refreshes) {
            if (vsync < next) continue
            flips.add(vsync)
            next = nextFlip(vsync, 0, hold)
        }
        return flips
    }
}
