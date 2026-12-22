package app.mosaicos.qourier.recv

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.util.Range
import androidx.camera.camera2.interop.applyCamera2InteropAsync
import androidx.camera.camera2.interop.cameraCharacteristics
import androidx.camera.core.Camera
import androidx.camera.core.CameraControl
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Takes manual control of the receiver's camera while it is reading codes: a short exposure,
 * and -- through [PhaseLock] -- frame timing locked to the sender's code changes.
 *
 * Exposure: each code is on the sender's screen for two refreshes (16.7 ms at 120 Hz). Pointed
 * at a bright screen, auto-exposure settles on its lowest ISO and a long exposure -- around
 * 10 ms on a Pixel 10 -- so almost every capture straddles a code change and blends two codes.
 * Measured over whole transfers: auto-exposure read 0.83 codes per frame, 2.5 ms read 1.19
 * (141.8 -> 202.4 KB/s). Cameras with exposure-time priority could do this themselves; many,
 * including recent Pixels, do not.
 *
 * How: auto-exposure meters normally while the user aims. Once codes are being read, and once
 * auto-exposure has converged, the controller switches to manual exposure at
 * [TARGET_EXPOSURE_NANOS] with the ISO raised to keep the brightness auto-exposure had chosen,
 * then holds the image's mean luminance at that level with a gentle ISO feedback loop. Manual
 * mode is also what lets the phase lock set the frame duration. If codes stop arriving for a
 * few seconds -- the user moved away -- everything goes back to automatic.
 */
class ExposureController private constructor(
    private val control: CameraControl,
    private val isoRange: Range<Int>,
    private val exposureRange: Range<Long>,
    private val nominalFrameNanos: Long
) {

    private val phaseLock = PhaseLock(nominalFrameNanos)

    private var manual = false
    private var released = false

    // Latest auto-exposure decision, from capture results while auto-exposure is on. Only a
    // converged decision is a trustworthy brightness reference: switching mid-adjustment once
    // started at 5.6x the right ISO and took seconds to settle.
    private var aeExposure = 0L
    private var aeIso = 0
    private var aeConverged = false

    // Manual settings in force.
    private var exposure = 0L
    private var iso = 0
    private var frameDuration = nominalFrameNanos
    private var targetLuma = 0f

    // Current measurement window.
    private var windowStart = 0L
    private var lumaSum = 0.0
    private var lumaFrames = 0
    private var framesWithCodes = 0
    private var lastCodesAt = 0L

    /** From the camera's capture callback. */
    @Synchronized
    fun onCaptureResult(result: CaptureResult) {
        if (result.get(CaptureResult.CONTROL_AE_MODE) == CaptureResult.CONTROL_AE_MODE_OFF) return
        aeExposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
        aeIso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
        aeConverged = when (result.get(CaptureResult.CONTROL_AE_STATE)) {
            CaptureResult.CONTROL_AE_STATE_CONVERGED,
            CaptureResult.CONTROL_AE_STATE_LOCKED,
            CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED -> true
            null -> true // devices that do not report a state: trust the values
            else -> false
        }
    }

    /** From the decoder threads: every analyzed frame. */
    @Synchronized
    fun onFrame(frame: FrameReport) {
        if (released) return
        val now = System.nanoTime()
        val codes = frame.centers.size / 2

        if (manual) {
            val wanted = phaseLock.onFrame(frame.timestampNanos, frame.centers)
            if (wanted != frameDuration) {
                frameDuration = wanted
                applyManual()
            }
        }

        if (windowStart == 0L) windowStart = now
        lumaSum += frame.meanLuma
        lumaFrames++
        if (codes > 0) {
            framesWithCodes++
            lastCodesAt = now
        }
        if (now - windowStart < WINDOW_NANOS) return

        val luma = (lumaSum / lumaFrames).toFloat()
        if (!manual) {
            val aimed = framesWithCodes >= MIN_FRAMES_WITH_CODES
            if (aimed && aeConverged && aeIso > 0 && aeExposure > TARGET_EXPOSURE_NANOS * 6 / 5) {
                enterManual(luma)
            }
        } else if (now - lastCodesAt > RELEASE_AFTER_NANOS) {
            leaveManual()
        } else {
            adjust(luma)
        }
        windowStart = now
        lumaSum = 0.0
        lumaFrames = 0
        framesWithCodes = 0
    }

    /** Back to automatic; call before the camera is unbound or rebound. */
    @Synchronized
    fun release() {
        released = true
        if (manual) {
            manual = false
            phaseLock.reset()
            restoreAuto()
        }
    }

    private fun enterManual(luma: Float) {
        // Exposure x ISO is the brightness auto-exposure settled on; keep it, shorten the time.
        val brightness = aeExposure.toDouble() * aeIso
        exposure = TARGET_EXPOSURE_NANOS.coerceIn(exposureRange.lower, exposureRange.upper)
        iso = (brightness / exposure).roundToInt().coerceIn(isoRange.lower, isoRange.upper)
        // A dim room can need more ISO than the sensor has: lengthen the exposure instead.
        if (iso.toDouble() * exposure < brightness * 0.9) {
            exposure = (brightness / iso).toLong()
                .coerceIn(exposureRange.lower, minOf(exposureRange.upper, nominalFrameNanos))
        }
        targetLuma = luma
        frameDuration = nominalFrameNanos
        phaseLock.reset()
        manual = true
        applyManual()
    }

    private fun adjust(luma: Float) {
        if (luma < 1f || targetLuma < 1f) return
        val ratio = (targetLuma / luma).toDouble().coerceIn(0.5, 2.0)
        if (ratio in 0.93..1.07) return
        val next = (iso * ratio.pow(0.7)).roundToInt().coerceIn(isoRange.lower, isoRange.upper)
        if (next == iso) return
        iso = next
        applyManual()
    }

    private fun leaveManual() {
        manual = false
        phaseLock.reset()
        frameDuration = nominalFrameNanos
        restoreAuto()
    }

    private fun applyManual() {
        val exposureTime = exposure
        val sensitivity = iso
        val duration = frameDuration
        runCatching {
            control.applyCamera2InteropAsync {
                setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureTime)
                setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, sensitivity)
                // With auto-exposure off the frame duration is ours: nominal, or the phase lock's.
                setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, duration)
            }
        }
    }

    private fun restoreAuto() {
        runCatching {
            control.applyCamera2InteropAsync {
                clearCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE)
                clearCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME)
                clearCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY)
                clearCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION)
            }
        }
    }

    companion object {
        const val TARGET_EXPOSURE_NANOS = 2_500_000L

        private const val WINDOW_NANOS = 500_000_000L
        private const val MIN_FRAMES_WITH_CODES = 5
        private const val RELEASE_AFTER_NANOS = 3_000_000_000L

        /** Null when the camera cannot be driven manually (no MANUAL_SENSOR capability). */
        fun create(camera: Camera, frameRate: Range<Int>?): ExposureController? {
            val characteristics = camera.cameraInfo.cameraCharacteristics
            val capabilities = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?: return null
            if (CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR !in capabilities) return null
            val isoRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                ?: return null
            val exposureRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                ?: return null
            val fps = frameRate?.upper?.coerceAtLeast(1) ?: 30
            return ExposureController(camera.cameraControl, isoRange, exposureRange, 1_000_000_000L / fps)
        }
    }
}
