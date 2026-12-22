package app.mosaicos.qourier.recv

import java.util.TreeMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Locks the camera's frame timing to the sender's code changes.
 *
 * Why: with two codes on screen, each replaced every 16.7 ms, and a camera capturing every
 * 16.7 ms, every code gets exactly one capture -- and whether that capture is clean depends only
 * on *when* it happens relative to the code changes. The phones' clocks differ slightly, so that
 * timing drifts through a full cycle every ten seconds or so. Logged on a Pixel 6 Pro -> Pixel 10
 * transfer (with the codes then changing on alternate refreshes), each cycle ran, in order of
 * increasing capture delay: nothing reads (~1 ms) -> one code fails (~5 ms) -> both codes read
 * (~6 ms) -> the other code fails (~5 ms) -> repeat. Averaged over the cycle that is 1.2 codes
 * per frame; held in the both-codes window it is 2. Which code fails first, and how wide each
 * part is, is learned on every acquisition, not assumed.
 *
 * What real hardware imposes, measured over ADB:
 *  - The camera cannot run faster than its maximum frame rate, so it can move the capture timing
 *    *later* quickly (longer frames) but *earlier* only slowly, and at times not at all: the
 *    sender's period wanders by ~20 us within seconds and sometimes sits at or below the
 *    camera's shortest frame. A first version that corrected in both directions lost its lock
 *    whenever that happened.
 *  - A requested frame duration takes effect several frames later, the camera rounds it, and
 *    about half the time a jump comes out a frame shorter (now and then longer) than asked.
 *  - A code sometimes fails to read for dozens of frames, at times for seconds, for reasons that
 *    have nothing to do with timing, which looks exactly like the timing reaching an edge of the
 *    window.
 * So every correction here moves the timing *later* -- the cycle wraps around, and "a little
 * earlier" is the same place as "most of a cycle later" -- and a correction that changed nothing
 * is not repeated blindly.
 *
 *  - ACQUIRE: run deliberately slow so the timing sweeps the whole cycle in about two seconds.
 *    Which single-code failure comes just before the both-codes window tells which side of the
 *    window it lies on -- so it works for any phone orientation -- and the time between two
 *    passes through the window gives the sender's period.
 *  - LOCKED: glide slowly later through the window (frames ~8 us longer than the sender's
 *    period). When the late-side failure shows up, wrap forward by most of a cycle in about
 *    thirteen long frames, landing early in the window, and glide again. If the early-side
 *    failure or nothing at all shows up -- the glide ran backwards, or the sender's timing
 *    jumped -- step forward. How long each glide takes refines the period estimate; landing
 *    short of the window makes the wraps shorter. The same failure right after a wrap, or after
 *    stepping past the failure, is not timing: hold instead, and do not count it against the
 *    lock.
 *  - If the lock is lost, acquire again. If a sweep does not resolve while two codes are in
 *    view, sweep again; only if the pattern never appears (codes held long enough that both
 *    always read, or a single code) stay at the nominal rate.
 *
 * In a simulation of the measured link -- fuzzy edges, random misses, dropped and reordered
 * frames, jumps that land a frame short as on the phones, a sender wandering 20 us within
 * seconds -- this holds both codes in 90-93 % of frames, against ~36 % unlocked; with the
 * sender's timing jumping and codes failing for seconds, 53-79 %.
 *
 * Pure logic, fed one observation per analyzed frame; unit tested against a simulated link
 * (LinkSimulator, in the unit tests).
 */
class PhaseLock(private val nominalNanos: Long) {
    enum class Mode { IDLE, ACQUIRE, LOCKED }

    var mode: Mode = Mode.IDLE
        private set

    /** The frame duration to request now. */
    var frameDurationNanos: Long = nominalNanos
        private set

    /** Best estimate of the sender's per-code period. */
    var periodNanos: Long = nominalNanos
        private set

    private enum class Seen { BOTH, FIRST_ONLY, SECOND_ONLY, NONE, UNKNOWN }

    /** What started the current glide: decides what its length can teach. */
    private enum class Start { LOCK, WRAP, STEP }

    // Decoder threads finish out of order; frames are processed in timestamp order.
    private val pending = TreeMap<Long, FloatArray>()
    private var lastTimestamp = 0L

    /** Camera frames since the previous processed frame (more than one when frames were dropped). */
    private var elapsed = 1

    /** The latest frame interval, per camera frame. */
    private var interval = 0L

    // Geometry: which axis separates the two codes, and where the middle is.
    private var sepX = 0f
    private var sepY = 0f
    private var midX = 0.5f
    private var midY = 0.5f
    private var pairsSeen = 0
    private var framesWithCodes = 0

    // The last three classified frames, and their majority.
    private val last = arrayOfNulls<Seen>(3)
    private var lastIndex = 0
    private var smoothed = Seen.UNKNOWN

    // ACQUIRE
    private var acquireStart = 0L
    private var retryAt = 0L
    private var pairsAtScanStart = 0
    private var needPairsAbove = -1
    private var scanFrames = 0
    private var scanBoth = 0
    private var scanIntervalSum = 0L
    private var scanIntervalCount = 0
    private var lastSingle: Seen? = null
    private var singleRun = 0
    private var sinceSingle = 0
    private var bothRun = 0
    private var bothRunStart = 0L
    private var bothRunFrom: Seen? = null
    private var entries = 0
    private var firstEntryAt = 0L
    private var firstLowSide: Seen? = null
    private var lowSide: Seen? = null
    private var highSide: Seen? = null

    // LOCKED: a jump is requested for jumpLeft more frames, then settles once its long frames
    // have passed through the pipeline.
    private var jumping = false
    private var jumpLeft = 0
    private var settling = false
    private var settleLeft = 0
    private var sawLong = false
    private var jumpAdvance = 0L
    private var plannedAdvance = 0L

    // LOCKED: the glide since the last landing.
    private var glideStart = Start.LOCK
    private var glideStartAdvance = 0L
    private var glideFromEdge = false
    private var glideFrames = 0
    private var glideBoth = 0
    private var glideIntervalSum = 0L
    private var glideIntervalCount = 0
    private var landDepth = LAND_DEPTH_NANOS
    private var stepsWithoutBoth = 0
    private var noneRun = 0
    private var bothSinceJump = false
    private var holding = false

    // LOCKED: health.
    private val recentBoth = BooleanArray(LOSS_WINDOW_FRAMES)
    private var recentIndex = 0
    private var recentCount = 0

    /**
     * One analyzed frame: its sensor timestamp and the normalized centres, as (x, y) pairs, of
     * the codes read in it. Returns the frame duration to request.
     */
    fun onFrame(timestampNanos: Long, centers: FloatArray): Long {
        pending[timestampNanos] = centers
        while (pending.size > REORDER_FRAMES) {
            val entry = pending.pollFirstEntry() ?: break
            process(entry.key, entry.value)
        }
        return frameDurationNanos
    }

    fun reset() {
        mode = Mode.IDLE
        frameDurationNanos = nominalNanos
        pending.clear()
        jumping = false
        settling = false
    }

    private fun process(t: Long, centers: FloatArray) {
        if (t <= lastTimestamp) return // older than frames already processed
        val gap = if (lastTimestamp == 0L) 0L else t - lastTimestamp
        lastTimestamp = t
        elapsed = if (gap == 0L) 1 else max(1L, (gap.toDouble() / nominalNanos).roundToLong()).toInt()
        interval = gap / elapsed
        val seen = classify(centers)
        push(seen)
        if (centers.isNotEmpty()) framesWithCodes++
        when (mode) {
            // Start sweeping as soon as a stream is being read: with nearly matched clocks the
            // natural drift can take a minute to reach the both-codes window; the sweep takes two
            // seconds, and it is what teaches the geometry too.
            Mode.IDLE -> if (
                framesWithCodes >= MIN_FRAMES_TO_START && t >= retryAt && pairsSeen > needPairsAbove
            ) {
                startAcquire(t)
            }
            Mode.ACQUIRE -> acquire(t)
            Mode.LOCKED -> lock(t, seen)
        }
    }

    private fun classify(c: FloatArray): Seen {
        val n = c.size / 2
        if (n >= 2) {
            sepX += (abs(c[0] - c[2]) - sepX) * 0.1f
            sepY += (abs(c[1] - c[3]) - sepY) * 0.1f
            midX += ((c[0] + c[2]) / 2 - midX) * 0.1f
            midY += ((c[1] + c[3]) / 2 - midY) * 0.1f
            pairsSeen++
            return Seen.BOTH
        }
        if (n == 0) return Seen.NONE
        if (pairsSeen < MIN_PAIRS) return Seen.UNKNOWN
        val first = if (sepY >= sepX) c[1] < midY else c[0] < midX
        return if (first) Seen.FIRST_ONLY else Seen.SECOND_ONLY
    }

    private fun push(s: Seen) {
        last[lastIndex] = s
        lastIndex = (lastIndex + 1) % last.size
        for (candidate in Seen.entries) {
            if (last.count { it == candidate } >= 2) {
                smoothed = candidate
                return
            }
        }
    }

    // ---- ACQUIRE ---------------------------------------------------------------------------

    private fun startAcquire(t: Long) {
        mode = Mode.ACQUIRE
        acquireStart = t
        pairsAtScanStart = pairsSeen
        scanFrames = 0
        scanBoth = 0
        scanIntervalSum = 0
        scanIntervalCount = 0
        entries = 0
        lastSingle = null
        singleRun = 0
        sinceSingle = MAX_SINCE_SINGLE + 1
        bothRun = 0
        jumping = false
        settling = false
        frameDurationNanos = nominalNanos + SCAN_NANOS
    }

    private fun acquire(t: Long) {
        val s = smoothed
        scanFrames++
        if (s == Seen.BOTH) scanBoth++
        // The sweep's real frame interval (the camera rounds requests), skipping the frames still
        // running at the previous rate.
        if (scanFrames > LOOP_DELAY_FRAMES && interval in (nominalNanos + SCAN_NANOS / 2)..(nominalNanos + SCAN_NANOS * 2)) {
            scanIntervalSum += interval
            scanIntervalCount++
        }
        if (s == Seen.FIRST_ONLY || s == Seen.SECOND_ONLY) {
            if (s == lastSingle) singleRun++ else {
                lastSingle = s
                singleRun = 1
            }
            sinceSingle = 0
        } else {
            sinceSingle++
        }
        if (s == Seen.BOTH) {
            if (bothRun == 0) {
                bothRunStart = t
                // Direction information only from a sustained single-code failure right before
                // -- not from one long gone, which a brief dip inside the window would pick up.
                bothRunFrom = lastSingle?.takeIf { singleRun >= MIN_SIDE_FRAMES && sinceSingle <= MAX_SINCE_SINGLE }
            }
            bothRun++
            if (bothRun == MIN_BOTH_FRAMES) {
                singleRun = 0
                onEnterBoth()
            }
        } else {
            bothRun = 0
        }

        if (mode == Mode.ACQUIRE && t - acquireStart > ACQUIRE_TIMEOUT_NANOS) {
            // Both codes read nearly throughout the sweep: codes are held long enough that timing
            // does not matter. Nothing to gain; check back much later.
            val alwaysBoth = scanFrames > 0 && scanBoth * 10 >= scanFrames * 9
            if (!alwaysBoth && pairsSeen > pairsAtScanStart) {
                // The pattern is there but would not resolve: a code failing for seconds for
                // other reasons (logged during sweeps through every timing), or the sender's
                // timing jumping. Idling at the nominal rate after this cost 30 s of a two-minute
                // transfer; sweep again instead.
                startAcquire(t)
                return
            }
            mode = Mode.IDLE
            frameDurationNanos = nominalNanos
            retryAt = t + if (alwaysBoth) RETRY_ALWAYS_BOTH_NANOS else RETRY_AFTER_NANOS
            // Not one both-codes frame in a whole sweep: a single-code stream. Do not sweep again
            // until two codes are actually seen together.
            if (pairsSeen == pairsAtScanStart) needPairsAbove = pairsSeen
        }
    }

    private fun onEnterBoth() {
        val from = bothRunFrom ?: return
        val t = bothRunStart
        entries++
        if (entries == 1 || from != firstLowSide) {
            entries = 1
            firstEntryAt = t
            firstLowSide = from
            return
        }
        // One full cycle at the sweep rate: N frames with N x (D - P) = P, so P = N D / (N + 1).
        val sweepInterval = if (scanIntervalCount > 0) scanIntervalSum.toDouble() / scanIntervalCount
        else (nominalNanos + SCAN_NANOS).toDouble()
        val frames = (t - firstEntryAt) / sweepInterval
        val period = (frames * sweepInterval / (frames + 1)).roundToLong()
        if (frames < MIN_CYCLE_FRAMES) {
            // Too soon to be the next cycle: a misreading. Keep timing from the first entry.
            entries = 1
            return
        }
        if (period >= sweepInterval || period !in periodRange()) {
            entries = 1
            firstEntryAt = t
            return
        }
        // A misread entry can make the period well off (logged: 16.765 ms for a sender at 16.69).
        // Lock anyway: the glides correct it within seconds. Waiting for a second cycle to
        // confirm it instead left the lock idle for 20 s of a messy transfer.
        periodNanos = period
        lowSide = firstLowSide
        highSide = if (firstLowSide == Seen.FIRST_ONLY) Seen.SECOND_ONLY else Seen.FIRST_ONLY
        enterLock()
    }

    private fun periodRange() = (nominalNanos - MAX_BELOW_NOMINAL_NANOS)..(nominalNanos + SCAN_NANOS / 2)

    private fun enterLock() {
        mode = Mode.LOCKED
        jumping = false
        settling = false
        glideStart = Start.LOCK
        glideFromEdge = false
        landDepth = LAND_DEPTH_NANOS
        stepsWithoutBoth = 0
        startGlide()
        recentBoth.fill(true)
        recentCount = 0
    }

    // ---- LOCKED ----------------------------------------------------------------------------

    private fun startGlide() {
        frameDurationNanos = max(nominalNanos, periodNanos + GLIDE_NANOS)
        resetGlide()
    }

    private fun resetGlide() {
        glideFrames = 0
        glideBoth = 0
        glideIntervalSum = 0
        glideIntervalCount = 0
        noneRun = 0
    }

    /** The glide crossed the window to get here: it ended at an edge, not in a landing spot. */
    private fun glidedThroughWindow() = glideBoth >= MIN_GLIDE_BOTH

    private fun lock(t: Long, seen: Seen) {
        val long = interval > periodNanos + LONG_INTERVAL_NANOS
        if (seen == Seen.BOTH) bothSinceJump = true
        if (jumping) {
            // Counted in processed frames: with a steady pipeline, as many frames as the camera
            // captured at the jump's duration.
            jumpLeft -= elapsed
            if (jumpLeft <= 0) {
                jumping = false
                settleLeft = SETTLE_TIMEOUT_FRAMES
                startGlide()
            }
        } else if (settling) {
            settleLeft -= elapsed
        }
        if (settling) {
            if (long) {
                sawLong = true
                jumpAdvance += (interval - periodNanos) * elapsed
            }
            if (!jumping && ((!long && sawLong) || settleLeft <= 0)) {
                // Captured after the jump's last long frame: this is where it landed.
                settling = false
                // A pipeline that wobbles by a frame makes the jump a millisecond longer or
                // shorter. Topping short jumps up cost more than it saved: it adds a second trip
                // through the pipeline. The glide that follows is just longer or shorter.
                glideStartAdvance = if (sawLong) jumpAdvance else plannedAdvance
                resetGlide()
            }
        }

        if (!jumping && !settling) {
            glideFrames += elapsed
            if (elapsed == 1) {
                glideIntervalSum += interval
                glideIntervalCount++
            }
            if (seen == Seen.BOTH) {
                glideBoth++
                stepsWithoutBoth = 0
            }
            noneRun = if (seen == Seen.NONE) noneRun + elapsed else 0
            val edge = confirmedSingle()
            when {
                edge != null && edge == highSide -> if (!suspectLateEdge()) onLateEdge()
                edge != null && edge == lowSide -> if (!suspectEarlyEdge()) onEarlyEdge()
                // Nothing reads in only ~1 ms of the cycle, right after the late side: most
                // likely the sender's timing jumped a refresh. Half a cycle lands mid-window.
                noneRun >= NONE_FRAMES -> step(periodNanos / 2)
            }
        }

        // Loss of lock: the both-codes share collapsed. Frames spent holding through a failure
        // that is not timing count as good: the timing is still right, and a new sweep would
        // throw it away for seconds after the code reads again (logged: one code unreadable for
        // 1-5 s at a time).
        recentBoth[recentIndex] = holding || seen == Seen.BOTH
        recentIndex = (recentIndex + 1) % recentBoth.size
        recentCount++
        if (recentCount >= recentBoth.size && recentBoth.count { it } < recentBoth.size / 4) {
            startAcquire(t)
        }
    }

    /**
     * The late-side failure straight after a wrap, with no frame reading both codes since: the
     * wrap moved the timing by three quarters of a cycle and the same code still fails. That is
     * not timing -- glare, a hand, focus -- and wrapping again would only throw the timing away.
     * Hold, and wrap only if it persists.
     */
    private fun suspectLateEdge(): Boolean {
        val suspect = glideStart == Start.WRAP && !bothSinceJump && glideFrames < SUSPECT_HOLD_FRAMES
        holding = suspect
        return suspect
    }

    /** Glided out of the window's late edge: wrap forward to land early in the window. */
    private fun onLateEdge() {
        val healthy = glideFromEdge && glideStart == Start.WRAP && glidedThroughWindow()
        learn(late = true)
        if (healthy) landDepth = min(LAND_DEPTH_NANOS, landDepth + LAND_RECOVER_NANOS)
        jump(periodNanos - landDepth, Start.WRAP)
    }

    /** In the early-side failure: the glide ran backwards, a wrap fell short, or the sender jumped. */
    private fun onEarlyEdge() {
        if (glideStart == Start.WRAP && !glidedThroughWindow()) {
            // Landed short of the window: it is narrower than the wraps assume.
            landDepth = max(MIN_LAND_DEPTH_NANOS, landDepth - LAND_SHORTEN_NANOS)
        } else {
            learn(late = false)
        }
        // Repeated steps without reaching the window: deep in the failure, not at its edge.
        step(if (stepsWithoutBoth == 0) STEP_NANOS else BIG_STEP_NANOS)
    }

    /**
     * Still the early-side failure after stepping further than the failure is wide, with no
     * frame reading both codes: not timing. Hold until it clears.
     */
    private fun suspectEarlyEdge(): Boolean {
        val suspect = stepsWithoutBoth >= MAX_STEPS && !bothSinceJump && glideFrames < SUSPECT_HOLD_FRAMES
        holding = suspect
        return suspect
    }

    private fun step(advance: Long) {
        stepsWithoutBoth++
        jump(advance, Start.STEP)
    }

    /**
     * Learns the sender's period from the glide that just ended. A glide that started a known
     * distance from the edge it ended at -- a wrap that left the late edge, ending at the late
     * edge; a step that left the early edge, ending at the early edge -- measures the drift rate:
     * distance over frames. Anything else only tells the direction.
     */
    private fun learn(late: Boolean) {
        if (!glidedThroughWindow() || glideIntervalCount < MIN_LEARN_FRAMES) return
        val meanInterval = glideIntervalSum.toDouble() / glideIntervalCount
        // Frames from leaving one edge to confirming the next: the glide, plus the frames between
        // confirming an edge and the jump taking effect.
        val frames = (glideFrames + EDGE_LAG_FRAMES).toDouble()
        val measured = when {
            !glideFromEdge -> null
            late && glideStart == Start.WRAP -> meanInterval - (periodNanos - glideStartAdvance) / frames
            !late && glideStart == Start.STEP -> meanInterval + glideStartAdvance / frames
            else -> null
        }
        val target = when {
            measured != null -> measured
            late || glideIntervalCount < MIN_GLIDE_FRAMES -> return
            else -> periodNanos + LEARN_NANOS.toDouble() // ran backwards: frames were too short
        }
        val change = ((target - periodNanos) * LEARN_GAIN).roundToLong().coerceIn(-MAX_LEARN_NANOS, MAX_LEARN_NANOS)
        val range = periodRange()
        periodNanos = (periodNanos + change).coerceIn(range.first, range.last)
    }

    /**
     * Moves the capture timing [advance] later over as few long frames as practical, then waits
     * for them to land; the glide that follows started from [start].
     */
    private fun jump(advance: Long, start: Start) {
        glideFromEdge = glidedThroughWindow()
        glideStart = start
        bothSinceJump = false
        holding = false
        // At least a few frames: a request withdrawn before the camera picks it up does nothing.
        val frames = ((advance + JUMP_RATE_NANOS - 1) / JUMP_RATE_NANOS).toInt().coerceAtLeast(MIN_JUMP_FRAMES)
        frameDurationNanos = periodNanos + advance / frames
        plannedAdvance = advance
        jumping = true
        jumpLeft = frames
        settling = true
        sawLong = false
        jumpAdvance = 0
    }

    /**
     * The same single-code failure in each of the last two frames, else null. Random misses hit
     * a few percent of codes, so a matched pair by chance is rare.
     */
    private fun confirmedSingle(): Seen? {
        val newest = last[(lastIndex + last.size - 1) % last.size]
        val previous = last[(lastIndex + last.size - 2) % last.size]
        if (newest != Seen.FIRST_ONLY && newest != Seen.SECOND_ONLY) return null
        return if (previous == newest) newest else null
    }

    private companion object {
        /** Logged: 94 % of frames arrive in order, 5 % one behind, a handful two behind. */
        const val REORDER_FRAMES = 2
        const val MIN_PAIRS = 20
        const val MIN_FRAMES_TO_START = 10
        const val MIN_SIDE_FRAMES = 3
        const val MAX_SINCE_SINGLE = 3
        const val MIN_BOTH_FRAMES = 4

        /**
         * How much slower than nominal the camera runs while acquiring. It must exceed the gap
         * between the camera's frame period and the sender's code period, or the sweep runs
         * backwards and learns the sides mirrored: 250 us covers senders down to ~118 Hz.
         */
        const val SCAN_NANOS = 250_000L

        /** A full cycle at the sweep rate takes ~60-140 frames for 118-120 Hz senders. */
        const val MIN_CYCLE_FRAMES = 40

        /** Senders a little faster than the camera are still lockable: every move is later. */
        const val MAX_BELOW_NOMINAL_NANOS = 60_000L
        const val ACQUIRE_TIMEOUT_NANOS = 8_000_000_000L
        const val RETRY_AFTER_NANOS = 10_000_000_000L
        const val RETRY_ALWAYS_BOTH_NANOS = 60_000_000_000L

        /** Frames between a request and seeing its effect: camera pipeline plus reordering. */
        const val LOOP_DELAY_FRAMES = 10

        /** Frames between confirming an edge and a jump taking effect. */
        const val EDGE_LAG_FRAMES = 7

        /**
         * Glide: this much longer than the sender's period, plus the camera's rounding (4-6 us).
         * Slower glides mean fewer wraps; the learned period is good to about a microsecond.
         */
        const val GLIDE_NANOS = 3_000L
        const val MIN_GLIDE_BOTH = 5
        const val MIN_LEARN_FRAMES = 15
        const val MIN_GLIDE_FRAMES = 60
        const val LEARN_GAIN = 0.5
        const val LEARN_NANOS = 3_000L
        const val MAX_LEARN_NANOS = 25_000L

        /**
         * Wraps aim this far before the window's late edge. The window measured ~5.3 ms; landing
         * short of it shortens the aim by [LAND_SHORTEN_NANOS], healthy glides restore it.
         */
        const val LAND_DEPTH_NANOS = 4_500_000L
        const val MIN_LAND_DEPTH_NANOS = 2_000_000L
        const val LAND_SHORTEN_NANOS = 500_000L
        const val LAND_RECOVER_NANOS = 50_000L

        /** Steps out of the early-side failure (~5 ms wide): a small one, then bigger ones. */
        const val STEP_NANOS = 1_500_000L
        const val BIG_STEP_NANOS = 2_500_000L
        const val MAX_STEPS = 3
        const val NONE_FRAMES = 6

        /**
         * Jumps advance at up to 1 ms a frame: a wrap takes about thirteen frames. About half the
         * jumps come out a frame short (the frames counting the jump down were captured before it,
         * at the shorter period) and a few a frame long, so the rate is also the landing error.
         * Logged at 2 ms a frame: wraps landing 1.7-3.5 ms short, out of the window, and a chain
         * of steps after each; the transfer was slower than at 1 ms.
         */
        const val JUMP_RATE_NANOS = 1_000_000L
        const val MIN_JUMP_FRAMES = 3

        /** A frame this much longer than the period belongs to a jump. */
        const val LONG_INTERVAL_NANOS = 200_000L
        const val SETTLE_TIMEOUT_FRAMES = 30
        const val SUSPECT_HOLD_FRAMES = 60
        const val LOSS_WINDOW_FRAMES = 120
    }
}
