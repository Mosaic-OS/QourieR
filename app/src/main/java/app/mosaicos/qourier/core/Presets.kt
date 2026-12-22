package app.mosaicos.qourier.core

import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.decoder.Mode
import com.google.zxing.qrcode.decoder.Version
import kotlin.math.ceil
import kotlin.math.max

/**
 * Throughput/robustness trade-off points.
 *
 * A preset is a QR density (version + error correction), how many codes are tiled on screen,
 * and a cap on how often each code is replaced. The rate a phone actually reaches depends on its
 * screen: every code must stay up for at least two display refreshes, because a camera exposure
 * that straddles a refresh catches a half-drawn code. So a 60 Hz screen tops out at 30
 * replacements per code per second and a 120 Hz screen at 60 -- see [codeFpsOn].
 *
 * Codes sharing the screen are replaced together, on the same refresh (see the renderer,
 * QrCanvasView).
 *
 * Raw rate = codesPerFrame x codeFps x blockSize.
 *
 * The name and description the user sees are string resources (ui/PresetText.kt).
 */
data class Preset(
    val id: String,
    val qrVersion: Int,
    val ecc: ErrorCorrectionLevel,
    val codesPerFrame: Int,
    val maxCodeFps: Int
) {
    /** Bytes per QR code: exactly what [qrVersion] at [ecc] holds in one byte-mode segment. */
    val frameLength: Int = QrCapacity.bytes(qrVersion, ecc)

    /** Payload bytes per code, after the frame header and CRC. */
    val blockSize: Int = frameLength - Protocol.DATA_OVERHEAD

    /** Side length of every code in this preset, in modules. */
    val modules: Int = QrCapacity.modules(qrVersion)

    /** Display refreshes each code is held for, on a screen running at [refreshHz]. */
    fun holdRefreshes(refreshHz: Float): Int = holdFor(refreshHz, maxCodeFps)

    /** Replacements per code per second on a screen running at [refreshHz]. */
    fun codeFpsOn(refreshHz: Float): Float =
        if (refreshHz <= 0f) 0f else refreshHz / holdRefreshes(refreshHz)

    /** Upper bound on a screen at [refreshHz], assuming every code is captured exactly once. */
    fun rawBytesPerSecond(refreshHz: Float): Double =
        codesPerFrame * codeFpsOn(refreshHz).toDouble() * blockSize

    companion object {
        /** A code shown for a single refresh is torn in most captures that see it at all. */
        const val MIN_HOLD_REFRESHES = 2

        fun holdFor(refreshHz: Float, maxCodeFps: Int): Int {
            if (refreshHz <= 0f || maxCodeFps <= 0) return MIN_HOLD_REFRESHES
            // The slack absorbs measured rates such as 60.02 Hz, which must not round up to 3.
            val needed = ceil(refreshHz / maxCodeFps - 0.05f).toInt()
            return max(MIN_HOLD_REFRESHES, needed)
        }
    }
}

/** QR code geometry and byte-mode capacity, straight from ZXing's version tables. */
object QrCapacity {

    /** Bytes one byte-mode segment carries at [version]/[ecc], with no ECI header. */
    fun bytes(version: Int, ecc: ErrorCorrectionLevel): Int {
        val v = Version.getVersionForNumber(version)
        val dataBits = (v.totalCodewords - v.getECBlocksForLevel(ecc).totalECCodewords) * 8
        val segmentHeaderBits = 4 + Mode.BYTE.getCharacterCountBits(v)
        return (dataBits - segmentHeaderBits) / 8
    }

    fun modules(version: Int): Int = 17 + 4 * version
}

object Presets {

    val SAFE = Preset(
        id = "safe",
        qrVersion = 20,
        ecc = ErrorCorrectionLevel.M,
        codesPerFrame = 1,
        maxCodeFps = 15
    )

    val BALANCED = Preset(
        id = "balanced",
        qrVersion = 27,
        ecc = ErrorCorrectionLevel.L,
        codesPerFrame = 2,
        maxCodeFps = 30
    )

    val TURBO = Preset(
        id = "turbo",
        qrVersion = 40,
        ecc = ErrorCorrectionLevel.L,
        codesPerFrame = 2,
        maxCodeFps = 60
    )

    val ALL = listOf(SAFE, BALANCED, TURBO)

    val DEFAULT = BALANCED

    fun byId(id: String): Preset = ALL.firstOrNull { it.id == id } ?: DEFAULT
}
