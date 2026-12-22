package app.mosaicos.qourier.recv

import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * A simulated screen-to-camera link for [PhaseLock], built from what real Pixel 6 Pro -> Pixel 10
 * transfers logged over ADB.
 *
 * The sender shows two codes, each replaced once per [senderPeriod]. Where a
 * capture lands within that cycle decides what it reads, in order of increasing delay: nothing
 * (~1 ms of 16.7), one code ("early side", ~5 ms), both (~6 ms), the other code ("late side",
 * ~5 ms). The boundaries are fuzzy, and a few percent of codes fail at random anyway.
 *
 * The camera behaves like the Pixel 10's: a frame runs at the duration requested about
 * [latencyFrames] nominal frames before it starts -- a fixed time, not a fixed number of frames,
 * so while frames run long a request takes effect fewer frames later -- requests are rounded up
 * by 4-6 us, and no frame is shorter than 16.670 ms. Each frame reaches the lock when it has been
 * read out and decoded, 25-45 ms after it started (now and then a frame later), so frames arrive
 * mostly in order; the analyzer sometimes drops one. The lock answers each frame with a request,
 * issued at that moment. On the phones this timing made jumps land a frame short about half the
 * time (logged: "asked 12.20 ms, got 10.49 ms"); the simulator reproduces that.
 *
 * The sender is less steady than its clock suggests. Its period wanders (logged: by about 20 us
 * over a few seconds, [wanderNanos] over [wanderSeconds] plus half that over a slower cycle), its
 * timing can jump by a refresh -- half a cycle -- now and then ([shiftEverySeconds]), and a code
 * sometimes fails to read for a few dozen frames for reasons unrelated to timing
 * ([glitchEverySeconds]: glare, a hand, focus) -- or, logged during sweeps through every timing,
 * for one to five seconds ([longGlitchEverySeconds]).
 */
internal class LinkSimulator(
    private val senderPeriod: Long,
    private val lowSideIsFirstOnly: Boolean = true,
    private val wanderNanos: Double = 0.0,
    private val wanderSeconds: Double = 60.0,
    private val bothShareOfCycle: Double = 0.36,
    private val noneShareOfCycle: Double = 0.07,
    private val edgeFuzzNanos: Double = 250_000.0,
    private val missRate: Double = 0.02,
    private val dropRate: Double = 0.02,
    private val latencyFrames: Int = 4,
    private val shiftEverySeconds: Double = 0.0,
    private val glitchEverySeconds: Double = 0.0,
    private val longGlitchEverySeconds: Double = 0.0,
    private val pattern: Pattern = Pattern.TWO_CODES,
    private val seed: Int = 1
) {
    enum class Pattern { TWO_CODES, ONE_CODE, ALWAYS_BOTH }

    /**
     * What came of a run. [lost] counts how often the lock gave itself up and swept again, [gaveUp]
     * how often a sweep ended in idling at the nominal rate.
     */
    class Result(
        val bothShare: Double,
        val finalRequest: Long,
        val lock: PhaseLock?,
        val lost: Int,
        val gaveUp: Int
    )

    private class Decoded(val deliverAt: Long, val timestamp: Long, val centers: FloatArray)

    private class Request(val issuedAt: Long, val duration: Long)

    fun run(lock: PhaseLock?, seconds: Int = 120, warmupSeconds: Int = 12): Result {
        val rnd = Random(seed)
        val requestLatency = latencyFrames * NOMINAL
        val requests = ArrayDeque<Request>().apply { add(Request(0L, NOMINAL)) }
        val start = 1_000_000_000L
        var t = start
        var phase = rnd.nextDouble() // fraction of the sender's code period
        var nextShift = nextEvent(rnd, shiftEverySeconds, 0.0)
        var nextGlitch = nextEvent(rnd, glitchEverySeconds, 0.0)
        var nextLongGlitch = nextEvent(rnd, longGlitchEverySeconds, 0.0)
        var glitchLeft = 0
        var glitchFirst = false
        val decoding = ArrayList<Decoded>()
        var frames = 0
        var both = 0
        var lost = 0
        var gaveUp = 0
        var requested = NOMINAL
        var current = NOMINAL
        val earlyEnd = noneShareOfCycle + (1 - noneShareOfCycle - bothShareOfCycle) / 2
        val bothEnd = earlyEnd + bothShareOfCycle
        val wanderPhase = rnd.nextDouble() * 2 * PI
        val total = seconds * 60
        for (k in 0 until total) {
            // Results decoded by now reach the lock, in the order they finish; each answer is a
            // request issued at that moment.
            if (decoding.isNotEmpty()) {
                val done = decoding.filter { it.deliverAt <= t }.sortedBy { it.deliverAt }
                decoding.removeAll(done)
                for (d in done) {
                    val before = lock?.mode
                    current = lock?.onFrame(d.timestamp, d.centers) ?: NOMINAL
                    val after = lock?.mode
                    if (before == PhaseLock.Mode.LOCKED && after == PhaseLock.Mode.ACQUIRE) lost++
                    if (before == PhaseLock.Mode.ACQUIRE && after == PhaseLock.Mode.IDLE) gaveUp++
                    requests.addLast(Request(d.deliverAt, current))
                }
            }
            // The frame starting now runs at the latest request issued a pipeline's time ago.
            val cutoff = t - requestLatency + rnd.nextLong(-1_000_000, 1_000_001)
            while (requests.size > 1 && requests[1].issuedAt <= cutoff) requests.removeFirst()
            requested = requests.first().duration
            val step = maxOf(CAMERA_FLOOR, requested + 4_000 + rnd.nextLong(2_001)) / 1_000 * 1_000
            t += step
            val s = (t - start) / 1e9
            val period = senderPeriod +
                wanderNanos * sin(2 * PI * s / wanderSeconds + wanderPhase) +
                wanderNanos / 2 * sin(2 * PI * s / (wanderSeconds * 3.7) + wanderPhase * 2)
            phase = (phase + step / period) % 1.0
            if (s >= nextShift) {
                phase = (phase + 0.5) % 1.0
                nextShift = nextEvent(rnd, shiftEverySeconds, s)
            }
            if (s >= nextGlitch) {
                glitchLeft = 10 + rnd.nextInt(31)
                glitchFirst = rnd.nextBoolean()
                nextGlitch = nextEvent(rnd, glitchEverySeconds, s)
            }
            if (s >= nextLongGlitch) {
                glitchLeft = 60 + rnd.nextInt(241)
                glitchFirst = rnd.nextBoolean()
                nextLongGlitch = nextEvent(rnd, longGlitchEverySeconds, s)
            }

            // Where this capture fell, give or take the fuzz at the boundaries.
            val at = ((phase + (rnd.nextDouble() - 0.5) * edgeFuzzNanos / period) % 1.0 + 1.0) % 1.0
            var first: Boolean
            var second: Boolean
            when {
                pattern == Pattern.ALWAYS_BOTH -> { first = true; second = true }
                at < noneShareOfCycle -> { first = false; second = false }
                at < earlyEnd -> { first = lowSideIsFirstOnly; second = !lowSideIsFirstOnly }
                at < bothEnd -> { first = true; second = true }
                else -> { first = !lowSideIsFirstOnly; second = lowSideIsFirstOnly }
            }
            if (rnd.nextDouble() < missRate) first = false
            if (rnd.nextDouble() < missRate) second = false
            if (glitchLeft > 0) {
                glitchLeft--
                if (glitchFirst) first = false else second = false
            }
            if (pattern == Pattern.ONE_CODE) second = false
            if (k >= warmupSeconds * 60) {
                frames++
                if (first && second) both++
            }

            val centers = ArrayList<Float>()
            if (first) { centers += 0.5f + rnd.nextFloat() * 0.02f; centers += 0.25f + rnd.nextFloat() * 0.02f }
            if (second) { centers += 0.5f + rnd.nextFloat() * 0.02f; centers += 0.75f + rnd.nextFloat() * 0.02f }
            // Readout and decoding: 25-45 ms, now and then a frame longer, so results come back
            // mostly in order.
            if (rnd.nextDouble() >= dropRate) {
                val delay = 25_000_000L + rnd.nextLong(20_000_001) + if (rnd.nextDouble() < 0.1) NOMINAL else 0L
                decoding += Decoded(t + delay, t, centers.toFloatArray())
            }
        }
        return Result(both.toDouble() / frames, requested, lock, lost, gaveUp)
    }

    private fun nextEvent(rnd: Random, every: Double, now: Double) =
        if (every > 0) now + every * (0.5 + rnd.nextDouble()) else Double.MAX_VALUE

    companion object {
        const val NOMINAL = 16_666_667L
        const val CAMERA_FLOOR = 16_670_000L
    }
}
