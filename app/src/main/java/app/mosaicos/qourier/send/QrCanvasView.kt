package app.mosaicos.qourier.send

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.AttributeSet
import android.view.Choreographer
import android.view.SurfaceHolder
import android.view.SurfaceView
import app.mosaicos.qourier.core.Preset
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * Draws the QR stream, locked to the display's refresh.
 *
 * Timing is everything on this channel. A camera exposure that overlaps the moment a code is
 * replaced captures a half-drawn code, so:
 *
 *  - Codes change only on vsync, driven by [Choreographer] on a dedicated thread -- not by
 *    sleep(), which drifts against the refresh and lands some codes on screen for one refresh
 *    and others for three.
 *  - Each code is held for a whole number of refreshes, at least two (see [Preset.holdFor]).
 *    On a 120 Hz screen that is 60 replacements per code per second, on 60 Hz it is 30.
 *  - With several codes on screen they are all replaced on the same refresh, so a new frame goes
 *    to the screen only every second refresh. They used to change on staggered phases (one on
 *    even refreshes, the other on odd), a new frame on every refresh. Measured on a Pixel 6 Pro
 *    -> Pixel 10 with the same receiver code: staggered, one transfer, 254 KB/s, the lock lost 5
 *    times, both codes suddenly lost 5 times; together, two transfers (another day), 307 and
 *    322 KB/s, neither happening once. The suspected reason is that the display pipeline
 *    sometimes runs a refresh late when it gets a frame on every one; the app cannot see that,
 *    so it is not proven.
 *
 * The refresh rate is measured from the vsync timestamps rather than trusted from Display,
 * because adaptive-refresh screens change it underneath us.
 *
 * Drawing uses a hardware canvas (API 26+) and ALPHA_8 bitmaps at one pixel per module,
 * upscaled nearest-neighbour at an integer factor so every module is the same width.
 */
class QrCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : SurfaceView(context, attrs), SurfaceHolder.Callback {

    /** The next code to show; null means "dry for now", and the slot keeps its current code. */
    @Volatile
    var source: (() -> QrMatrix?)? = null

    /** Receives each code back once its pixels have been copied to the screen. */
    @Volatile
    var recycler: ((QrMatrix) -> Unit)? = null

    @Volatile
    var codesPerFrame: Int = 1

    @Volatile
    var maxCodeFps: Int = 30

    /** Measured display refresh rate. */
    @Volatile
    var refreshHz: Float = 0f
        private set

    /** Refreshes each code currently stays on screen. */
    @Volatile
    var holdRefreshes: Int = 0
        private set

    /** New codes put on screen per second, across all slots. */
    @Volatile
    var codesPerSecond: Float = 0f
        private set

    @Volatile
    var codesShown: Long = 0L
        private set

    /** False while the view is too small to give every module a pixel. No code is drawn then: one
     *  that is cut off cannot be read. */
    @Volatile
    var codesFit: Boolean = true
        private set

    private var renderer: Renderer? = null

    init {
        holder.addCallback(this)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        renderer = Renderer(display?.refreshRate ?: 60f).also { it.start() }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        renderer?.redraw()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        renderer?.stop()
        renderer = null
    }

    /** One code position on screen. Two bitmaps so we never write pixels that are on screen. */
    private class Slot {
        var offset = 0
        var nextFlip = 0L
        var shownSince = NEVER
        var front: Bitmap? = null
        private var back: Bitmap? = null
        private var padded: ByteArray? = null

        fun load(code: QrMatrix) {
            val dim = code.dim
            var target = back
            if (target == null || target.width != dim) {
                target?.recycle()
                target = Bitmap.createBitmap(dim, dim, Bitmap.Config.ALPHA_8)
            }
            val rowBytes = target.rowBytes
            val pixels = if (rowBytes == dim) {
                code.modules
            } else {
                val buffer = padded?.takeIf { it.size == rowBytes * dim }
                    ?: ByteArray(rowBytes * dim).also { padded = it }
                for (y in 0 until dim) {
                    System.arraycopy(code.modules, y * dim, buffer, y * rowBytes, dim)
                }
                buffer
            }
            target.copyPixelsFromBuffer(ByteBuffer.wrap(pixels, 0, rowBytes * dim))
            back = front
            front = target
        }

        fun release() {
            front?.recycle()
            back?.recycle()
            front = null
            back = null
        }
    }

    private inner class Renderer(initialRefreshHz: Float) : Choreographer.FrameCallback {

        private val thread = HandlerThread("qr-render", Process.THREAD_PRIORITY_DISPLAY)
        private lateinit var handler: Handler
        private var choreographer: Choreographer? = null

        @Volatile
        private var alive = true

        private val paint = Paint().apply {
            isAntiAlias = false
            isFilterBitmap = false // nearest-neighbour keeps module edges hard
            isDither = false
            color = Color.BLACK // ALPHA_8 bitmaps are drawn in the paint colour
        }
        private val dst = Rect()

        private var slots: Array<Slot> = emptyArray()
        private var hold = 0
        private var needsRedraw = true

        // Refresh clock, in refreshes since start.
        private var vsync = 0L
        private var lastFrameNanos = 0L
        private var periodNanos = (1e9f / initialRefreshHz.coerceIn(30f, 240f)).toLong()
        private val deltas = LongArray(31)
        private var deltaCount = 0
        private var deltaIndex = 0

        private var statsWindowStart = 0L
        private var statsWindowCodes = 0

        fun start() {
            refreshHz = 1e9f / periodNanos
            thread.start()
            handler = Handler(thread.looper)
            handler.post {
                choreographer = Choreographer.getInstance().also { it.postFrameCallback(this) }
            }
        }

        fun redraw() {
            handler.post { needsRedraw = true }
        }

        /** Blocks until the render thread has stopped touching the surface. */
        fun stop() {
            val stopped = CountDownLatch(1)
            val posted = handler.post {
                alive = false
                choreographer?.removeFrameCallback(this)
                for (slot in slots) slot.release()
                slots = emptyArray()
                stopped.countDown()
            }
            if (posted) {
                try {
                    stopped.await(500, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            thread.quitSafely()
        }

        override fun doFrame(frameTimeNanos: Long) {
            if (!alive) return
            choreographer?.postFrameCallback(this)
            advanceClock(frameTimeNanos)

            val count = codesPerFrame.coerceIn(1, MAX_CODES)
            val wantedHold = Preset.holdFor(refreshHz, maxCodeFps)
            if (slots.size != count || wantedHold != hold) rephase(count, wantedHold)

            var flipped = false
            for (slot in slots) {
                if (vsync < slot.nextFlip) continue
                slot.nextFlip = nextFlip(vsync, slot.offset, hold)
                // Dry: keep the current code and wait for this slot's next flip, so the
                // slots stay in step through a hiccup in the encoder.
                val fresh = source?.invoke() ?: continue
                slot.load(fresh)
                slot.shownSince = vsync
                recycler?.invoke(fresh)
                flipped = true
                statsWindowCodes++
                codesShown++
            }
            tickStats(frameTimeNanos)

            if (flipped || needsRedraw) {
                needsRedraw = false
                drawFrame()
            }
        }

        /** Counts refreshes, including any we missed (jank), and tracks the refresh period. */
        private fun advanceClock(frameTimeNanos: Long) {
            val last = lastFrameNanos
            lastFrameNanos = frameTimeNanos
            if (last == 0L) return
            val delta = frameTimeNanos - last
            if (delta <= 0L) return
            vsync += ((delta + periodNanos / 2) / periodNanos).coerceAtLeast(1L)
            recordDelta(delta)
        }

        /** Median of recent frame intervals: robust to the odd dropped frame, and it follows
         *  real rate switches (60 <-> 120 Hz) within a few dozen frames. */
        private fun recordDelta(delta: Long) {
            deltas[deltaIndex] = delta.coerceAtMost(MAX_PERIOD_NANOS)
            deltaIndex = (deltaIndex + 1) % deltas.size
            if (deltaCount < deltas.size) deltaCount++
            if (deltaIndex % 8 == 0 && deltaCount >= 9) {
                val sorted = deltas.copyOf(deltaCount)
                sorted.sort()
                periodNanos = sorted[deltaCount / 2].coerceAtLeast(MIN_PERIOD_NANOS)
                refreshHz = 1e9f / periodNanos
            }
        }

        private fun rephase(count: Int, newHold: Int) {
            if (slots.size != count) {
                for (slot in slots) slot.release()
                slots = Array(count) { Slot() }
                needsRedraw = true
            }
            hold = newHold
            holdRefreshes = newHold
            // All slots change together (see the class comment): a new frame only every [newHold]
            // refreshes. The staggered offset was i * newHold / count. For the same reason they
            // all wait for the code that went up last.
            val shownSince = slots.maxOf { it.shownSince }
            for (slot in slots) {
                slot.offset = 0
                slot.nextFlip = firstFlip(vsync, shownSince, 0, newHold)
            }
        }

        private fun tickStats(now: Long) {
            if (statsWindowStart == 0L) {
                statsWindowStart = now
                statsWindowCodes = 0
                return
            }
            val elapsed = now - statsWindowStart
            if (elapsed >= 500_000_000L) {
                codesPerSecond = statsWindowCodes * 1e9f / elapsed
                statsWindowStart = now
                statsWindowCodes = 0
            }
        }

        private fun drawFrame() {
            val surfaceHolder = holder
            if (!surfaceHolder.surface.isValid) return
            val canvas: Canvas = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    surfaceHolder.lockHardwareCanvas()
                } else {
                    surfaceHolder.lockCanvas()
                }
            } catch (_: Exception) {
                null
            } ?: return
            try {
                canvas.drawColor(Color.WHITE)
                layout(canvas)
            } catch (_: Throwable) {
                // Surface torn down mid-frame; nothing to salvage.
            } finally {
                try {
                    surfaceHolder.unlockCanvasAndPost(canvas)
                } catch (_: Exception) {
                    // Surface went away mid-frame.
                }
            }
        }

        private fun layout(canvas: Canvas) {
            val n = slots.size
            if (n == 0) return
            val viewW = canvas.width
            val viewH = canvas.height
            if (viewW <= 0 || viewH <= 0) return

            val cols: Int
            val rows: Int
            when {
                n == 1 -> { cols = 1; rows = 1 }
                n == 2 && viewW >= viewH -> { cols = 2; rows = 1 }
                n == 2 -> { cols = 1; rows = 2 }
                else -> { cols = 2; rows = (n + 1) / 2 }
            }

            val cellW = viewW / cols
            val cellH = viewH / rows

            var fit = true
            for (i in 0 until n) {
                val bitmap = slots[i].front ?: continue
                val modules = bitmap.width
                // Quiet zone is 4 modules per side; an integer scale keeps every module the
                // same number of pixels wide, which is what keeps it readable at speed.
                val withQuiet = modules + QUIET_MODULES * 2
                val scale = min(cellW, cellH) / withQuiet
                if (scale < 1) {
                    fit = false
                    continue
                }
                val drawn = modules * scale
                val originX = (i % cols) * cellW + (cellW - drawn) / 2
                val originY = (i / cols) * cellH + (cellH - drawn) / 2
                dst.set(originX, originY, originX + drawn, originY + drawn)
                canvas.drawBitmap(bitmap, null, dst, paint)
            }
            codesFit = fit
        }
    }

    private companion object {
        const val QUIET_MODULES = 4
        const val MAX_CODES = 4
        const val MIN_PERIOD_NANOS = 4_000_000L // 250 Hz
        const val MAX_PERIOD_NANOS = 100_000_000L

        /** Long before refresh 0, with room to add to it. */
        const val NEVER = Long.MIN_VALUE / 2
    }
}

/** The first refresh after [after] that falls on phase [offset] of a [period]-refresh cycle. */
internal fun nextPhase(after: Long, offset: Int, period: Int): Long {
    val k = (after - offset).floorDiv(period.toLong()) + 1
    return k * period + offset
}

/**
 * The refresh at which a code put up at refresh [vsync] is replaced: the next one on its phase,
 * unless the code went up late (a missed refresh) and that would cut it short of
 * [Preset.MIN_HOLD_REFRESHES] -- then the one after. Counting [hold] from the late flip instead
 * would move every later code off the phase the receiver's camera timing is locked to.
 */
internal fun nextFlip(vsync: Long, offset: Int, hold: Int): Long =
    nextPhase(vsync + Preset.MIN_HOLD_REFRESHES - 1, offset, hold)

/**
 * The first flip after the hold changed to [hold] at refresh [vsync]: right away if the phase
 * allows it, but not before the code that went up at refresh [shownSince] has had its
 * [Preset.MIN_HOLD_REFRESHES].
 */
internal fun firstFlip(vsync: Long, shownSince: Long, offset: Int, hold: Int): Long =
    nextPhase(max(vsync, shownSince + Preset.MIN_HOLD_REFRESHES) - 1, offset, hold)
