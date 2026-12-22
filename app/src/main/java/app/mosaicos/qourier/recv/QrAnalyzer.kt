package app.mosaicos.qourier.recv

import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import zxingcpp.BarcodeReader

/**
 * What one analyzed frame showed, for exposure and timing control: its sensor timestamp, mean
 * luminance (0-255), and the centres of the codes read, as (x, y) pairs normalized to the
 * upright frame.
 */
class FrameReport(val timestampNanos: Long, val meanLuma: Float, val centers: FloatArray)

/**
 * Decodes every QR code visible in each camera frame, on a pool of decoder threads.
 *
 * Speed notes:
 *  - The decoder is ZXing-C++ (native), reading the Y plane of the YUV buffer in place -- no
 *    copy, no colour conversion. QR finder patterns are rotation invariant, so no rotation
 *    sweep either. It finds several codes per frame in one pass, so there is no single/multi
 *    mode to switch between.
 *  - Frames are decoded in parallel: the camera runs at up to 60 fps, and one decode of a
 *    dense frame can take longer than one frame interval. ImageAnalysis runs in BLOCK_PRODUCER
 *    mode with a queue deep enough to hold one image per worker plus slack; [analyze] hands
 *    each image to an idle worker, or drops it at once if every worker is busy. Dropping is
 *    the right call: a stale frame is worth less than the next one, and the fountain code
 *    makes any individual frame expendable.
 *  - Each worker owns its own reader, so nothing is shared on the hot path.
 */
class QrAnalyzer(
    private val workers: Int,
    private val onCodes: (List<ByteArray>) -> Unit,
    private val onStats: (ReceiveSession.CaptureStats) -> Unit,
    /** Every decoded frame, for exposure and timing control. */
    private val onFrame: ((FrameReport) -> Unit)? = null
) : ImageAnalysis.Analyzer {

    /** False when the native decoder could not be loaded on this device. */
    val available: Boolean = runCatching { BarcodeReader(OPTIONS.copy()) }.isSuccess

    private val pool: ExecutorService = Executors.newFixedThreadPool(workers) { task ->
        Thread(task, "qr-decode").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY + 1
        }
    }

    private val readers = object : ThreadLocal<BarcodeReader>() {
        override fun initialValue() = BarcodeReader(OPTIONS.copy())
    }

    private val idle = AtomicInteger(workers)

    @Volatile
    private var closed = false

    // Counted on the analyzer thread.
    private var windowStart = 0L
    private var framesSeen = 0
    private var framesSkipped = 0

    // Counted on the worker threads.
    private val decodes = AtomicInteger(0)
    private val decodeNanos = AtomicLong(0)
    private val codesFound = AtomicInteger(0)

    override fun analyze(image: ImageProxy) {
        if (closed) {
            image.close()
            return
        }
        framesSeen++
        reportStats(image.width, image.height)

        if (!claimWorker()) {
            framesSkipped++
            image.close()
            return
        }
        try {
            pool.execute { decode(image) }
        } catch (_: RejectedExecutionException) {
            idle.incrementAndGet()
            image.close()
        }
    }

    /**
     * Stops accepting frames, and waits until the decodes already running -- a frame's worth of
     * time -- have let go of their images. Call it before unbinding the camera the images belong
     * to. What those decodes find is not reported any more.
     */
    fun shutdown() {
        closed = true
        pool.shutdown()
        try {
            pool.awaitTermination(SHUTDOWN_MILLIS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun claimWorker(): Boolean {
        while (true) {
            val free = idle.get()
            if (free <= 0) return false
            if (idle.compareAndSet(free, free - 1)) return true
        }
    }

    private fun decode(image: ImageProxy) {
        try {
            val luma = if (onFrame != null) meanLuma(image) else 0f
            val started = System.nanoTime()
            val results = readers.get()!!.read(image)
            decodeNanos.addAndGet(System.nanoTime() - started)
            decodes.incrementAndGet()
            if (closed) return

            // ZXing-C++ reports positions in the rotated (upright) frame.
            val sideways = image.imageInfo.rotationDegrees % 180 != 0
            val uprightWidth = if (sideways) image.height else image.width
            val uprightHeight = if (sideways) image.width else image.height

            val valid = results.filter { it.error == null && it.bytes?.isNotEmpty() == true }
            val codes = valid.map { it.bytes!! }
            codesFound.addAndGet(codes.size)
            onFrame?.let { report ->
                val centers = FloatArray(valid.size * 2)
                valid.forEachIndexed { i, r ->
                    val p = r.position
                    centers[2 * i] = (p.topLeft.x + p.topRight.x + p.bottomRight.x + p.bottomLeft.x) / 4f / uprightWidth
                    centers[2 * i + 1] = (p.topLeft.y + p.topRight.y + p.bottomRight.y + p.bottomLeft.y) / 4f / uprightHeight
                }
                report(FrameReport(image.imageInfo.timestamp, luma, centers))
            }
            if (codes.isNotEmpty()) onCodes(codes)
        } catch (_: Throwable) {
            // Any decode failure is just a dropped frame.
        } finally {
            image.close()
            idle.incrementAndGet()
        }
    }

    /** Mean of a 32 x 32 grid of Y samples: a thousand reads, enough to track brightness. */
    private fun meanLuma(image: ImageProxy): Float {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val stride = plane.rowStride
        val w = image.width
        val h = image.height
        if (w < 32 || h < 32) return 0f
        var sum = 0L
        var n = 0
        var y = h / 64
        while (y < h) {
            var x = w / 64
            val row = y * stride
            while (x < w) {
                sum += buffer.get(row + x).toInt() and 0xFF
                n++
                x += w / 32
            }
            y += h / 32
        }
        return if (n == 0) 0f else sum.toFloat() / n
    }

    private fun reportStats(width: Int, height: Int) {
        val now = System.nanoTime()
        if (windowStart == 0L) {
            windowStart = now
            framesSeen = 0
            return
        }
        val elapsed = now - windowStart
        if (elapsed < STATS_WINDOW_NANOS) return

        val seconds = elapsed / 1e9f
        val n = decodes.getAndSet(0)
        val nanos = decodeNanos.getAndSet(0)
        val found = codesFound.getAndSet(0)
        onStats(
            ReceiveSession.CaptureStats(
                width = width,
                height = height,
                cameraFps = framesSeen / seconds,
                decodesPerSecond = n / seconds,
                decodeMillis = if (n > 0) nanos / n / 1e6f else 0f,
                codesPerCapture = if (n > 0) found.toFloat() / n else 0f,
                workers = workers,
                skipped = if (framesSeen > 0) framesSkipped.toFloat() / framesSeen else 0f
            )
        )
        windowStart = now
        framesSeen = 0
        framesSkipped = 0
    }

    private companion object {
        const val STATS_WINDOW_NANOS = 500_000_000L
        const val SHUTDOWN_MILLIS = 500L

        val OPTIONS = BarcodeReader.Options(
            formats = setOf(BarcodeReader.Format.QR_CODE),
            // Marginal captures -- a little blur, a little glare -- are exactly where the
            // extra detection effort pays for itself, and the worker pool absorbs the cost.
            tryHarder = true,
            tryRotate = false,
            tryInvert = false,
            tryDownscale = false,
            maxNumberOfSymbols = 4
        )
    }
}
