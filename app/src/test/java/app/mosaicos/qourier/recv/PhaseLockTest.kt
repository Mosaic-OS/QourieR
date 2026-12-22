package app.mosaicos.qourier.recv

import app.mosaicos.qourier.recv.LinkSimulator.Companion.NOMINAL
import app.mosaicos.qourier.recv.LinkSimulator.Pattern
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The phase lock against [LinkSimulator], a model of the real Pixel 6 Pro -> Pixel 10 link. */
class PhaseLockTest {

    private fun locked(sim: LinkSimulator, seconds: Int = 120, warmupSeconds: Int = 12) =
        sim.run(PhaseLock(NOMINAL), seconds, warmupSeconds)

    private fun share(r: LinkSimulator.Result) = "%.2f".format(r.bothShare)

    @Test
    fun `without the lock the link sits in the both-codes window about a third of the time`() {
        val r = LinkSimulator(senderPeriod = 16_693_000L).run(lock = null)
        assertEquals(0.36, r.bothShare, 0.06)
    }

    @Test
    fun `locks onto the both-codes window`() {
        for (period in listOf(16_686_000L, 16_693_000L, 16_705_000L, 16_720_000L)) {
            for (lowFirst in listOf(true, false)) {
                for (seed in 1..3) {
                    val r = locked(LinkSimulator(senderPeriod = period, lowSideIsFirstOnly = lowFirst, seed = seed))
                    assertTrue("period=$period lowFirst=$lowFirst seed=$seed: both ${share(r)}", r.bothShare >= 0.90)
                    assertEquals(PhaseLock.Mode.LOCKED, r.lock!!.mode)
                }
            }
        }
    }

    @Test
    fun `holds the window when the sender is as fast as the camera or faster`() {
        // The camera cannot shorten its frames below 16.670 ms, so it can never drift earlier
        // against these senders -- the case that broke the first, two-directional version.
        for (period in listOf(16_660_000L, 16_670_000L, 16_676_000L)) {
            for (seed in 1..3) {
                val r = locked(LinkSimulator(senderPeriod = period, seed = seed))
                assertTrue("period=$period seed=$seed: both ${share(r)}", r.bothShare >= 0.88)
            }
        }
        // 30 us a frame faster than the camera: the glide cannot be slowed, so wraps come every
        // two seconds instead of every ten.
        for (seed in 1..3) {
            val r = locked(LinkSimulator(senderPeriod = 16_640_000L, seed = seed))
            assertTrue("period=16640000 seed=$seed: both ${share(r)}", r.bothShare >= 0.82)
        }
    }

    @Test
    fun `follows a sender whose period wanders as fast as the real one`() {
        // Logged: about 20 us within a few seconds, at times past the camera's shortest frame.
        for (seed in 1..4) {
            val sim = LinkSimulator(senderPeriod = 16_685_000L, wanderNanos = 20_000.0, wanderSeconds = 12.0, seed = seed)
            val r = locked(sim)
            assertTrue("seed=$seed: both ${share(r)}", r.bothShare >= 0.87)
        }
    }

    @Test
    fun `copes with a narrower window`() {
        for (seed in 1..3) {
            val r = locked(LinkSimulator(senderPeriod = 16_693_000L, bothShareOfCycle = 0.26, seed = seed))
            assertTrue("seed=$seed: both ${share(r)}", r.bothShare >= 0.88)
        }
    }

    @Test
    fun `recovers when the sender's timing jumps`() {
        // A refresh shown late shifts every following code by half a cycle.
        for (seed in 1..3) {
            val r = locked(LinkSimulator(senderPeriod = 16_693_000L, shiftEverySeconds = 8.0, seed = seed))
            assertTrue("seed=$seed: both ${share(r)}", r.bothShare >= 0.87)
        }
    }

    @Test
    fun `is not thrown off by a code that fails for other reasons`() {
        // Logged: one code unreadable for dozens of frames while the timing moved a whole cycle.
        for (seed in 1..3) {
            val r = locked(LinkSimulator(senderPeriod = 16_693_000L, glitchEverySeconds = 8.0, seed = seed))
            assertTrue("seed=$seed: both ${share(r)}", r.bothShare >= 0.82)
        }
    }

    @Test
    fun `keeps its timing through a code that fails for seconds`() {
        // Logged during sweeps through every timing: one code unreadable for 1-5 s at a time.
        // Giving the lock up for lost each time (6-8 times in two minutes) meant a new sweep,
        // seconds long, after every one.
        for (lowFirst in listOf(true, false)) {
            for (seed in 1..3) {
                val sim = LinkSimulator(
                    senderPeriod = 16_693_000L, lowSideIsFirstOnly = lowFirst, longGlitchEverySeconds = 15.0, seed = seed
                )
                val r = locked(sim)
                assertTrue("lowFirst=$lowFirst seed=$seed: lost the lock ${r.lost} times", r.lost <= 3)
                assertTrue("lowFirst=$lowFirst seed=$seed: both ${share(r)}", r.bothShare >= 0.68)
            }
        }
    }

    @Test
    fun `never idles at the nominal rate while the pattern is in view`() {
        // Timing jumps and codes failing for seconds can keep a sweep from resolving. Giving up
        // for ten seconds at the nominal rate after that cost 30 s of a two-minute transfer.
        for (seed in 1..3) {
            val sim = LinkSimulator(
                senderPeriod = 16_700_000L, wanderNanos = 25_000.0, wanderSeconds = 15.0,
                shiftEverySeconds = 5.0, glitchEverySeconds = 6.0, longGlitchEverySeconds = 12.0, seed = seed
            )
            assertEquals("seed=$seed", 0, locked(sim).gaveUp)
        }
    }

    @Test
    fun `tolerates a slower camera pipeline and more dropped frames`() {
        for (seed in 1..3) {
            val sim = LinkSimulator(senderPeriod = 16_700_000L, latencyFrames = 7, dropRate = 0.10, seed = seed)
            val r = locked(sim)
            assertTrue("seed=$seed: both ${share(r)}", r.bothShare >= 0.88)
        }
    }

    @Test
    fun `acquires quickly even when the clocks almost match`() {
        // Natural drift of a few us a frame: a full cycle takes over a minute without the sweep.
        val r = locked(LinkSimulator(senderPeriod = 16_676_000L), seconds = 40, warmupSeconds = 8)
        assertTrue("both ${share(r)}", r.bothShare >= 0.85)
    }

    @Test
    fun `a single code never engages the lock`() {
        val r = locked(LinkSimulator(senderPeriod = 16_693_000L, pattern = Pattern.ONE_CODE))
        assertEquals(PhaseLock.Mode.IDLE, r.lock!!.mode)
        assertEquals(NOMINAL, r.finalRequest)
    }

    @Test
    fun `a stream where both codes always read is not disturbed`() {
        // E.g. a 60 Hz sender holding each code for two camera frames: nothing to lock onto.
        val r = locked(LinkSimulator(senderPeriod = 33_386_000L, pattern = Pattern.ALWAYS_BOTH), seconds = 60)
        assertTrue(r.lock!!.mode != PhaseLock.Mode.LOCKED)
        assertTrue(r.bothShare > 0.9)
        assertEquals(NOMINAL, r.finalRequest)
    }
}
