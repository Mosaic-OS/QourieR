package app.mosaicos.qourier.core.raptorq

/**
 * GF(256) as RFC 6330 section 5.7 defines it: polynomial x^8 + x^4 + x^3 + x^2 + 1 (0x11D),
 * alpha = 2. The tables are computed, not transcribed; a unit test checks them against the RFC.
 */
internal object Octets {

    /** alpha^i for 0 <= i < 510, so a sum of two logs never needs a modulo. */
    val EXP = IntArray(510)

    /** log_alpha(v) for 1 <= v <= 255. */
    val LOG = IntArray(256)

    /** MUL[(a shl 8) or b] = a * b. 64 KB, one lookup per product on the hot paths. */
    val MUL = ByteArray(256 * 256)

    init {
        var x = 1
        for (i in 0 until 510) {
            EXP[i] = x
            if (i < 255) LOG[x] = i
            x = x shl 1
            if (x and 0x100 != 0) x = x xor 0x11D
        }
        for (a in 1 until 256) {
            for (b in 1 until 256) {
                MUL[(a shl 8) or b] = EXP[LOG[a] + LOG[b]].toByte()
            }
        }
    }

    fun mul(a: Int, b: Int): Int = if (a == 0 || b == 0) 0 else EXP[LOG[a] + LOG[b]]

    fun inv(a: Int): Int {
        require(a != 0) { "zero has no inverse" }
        return EXP[255 - LOG[a]]
    }

    fun alphaPow(i: Int): Int = EXP[i % 255]
}

/**
 * Symbols as LongArrays: eight octets per word, little-endian. Addition is XOR a word at a time;
 * multiplication by a constant works on all eight octets of a word at once.
 */
internal object Symbols {

    private const val HIGH_BITS = -0x7f7f7f7f7f7f7f80L // 0x8080808080808080
    private const val LOW_SEVEN = 0x7f7f7f7f7f7f7f7fL

    fun words(symbolSize: Int): Int = (symbolSize + 7) ushr 3

    fun xorInto(dst: LongArray, src: LongArray) {
        for (i in dst.indices) dst[i] = dst[i] xor src[i]
    }

    /** Multiplies each of the eight octets in [x] by alpha. */
    fun xtime(x: Long): Long {
        val carry = (x and HIGH_BITS) ushr 7 // 0x01 in every octet whose top bit was set
        return ((x and LOW_SEVEN) shl 1) xor (carry * 0x1D)
    }

    /** Multiplies each of the eight octets in [x] by [factor]. */
    fun mulWord(x: Long, factor: Int): Long {
        var result = 0L
        var t = x
        var f = factor
        while (f != 0) {
            if (f and 1 != 0) result = result xor t
            t = xtime(t)
            f = f ushr 1
        }
        return result
    }

    /** dst += factor * src */
    fun mulAddInto(dst: LongArray, src: LongArray, factor: Int) {
        when (factor) {
            0 -> return
            1 -> xorInto(dst, src)
            else -> for (i in dst.indices) dst[i] = dst[i] xor mulWord(src[i], factor)
        }
    }

    /** dst = factor * dst */
    fun scale(dst: LongArray, factor: Int) {
        if (factor == 1) return
        for (i in dst.indices) dst[i] = mulWord(dst[i], factor)
    }

    /** dst = alpha * dst */
    fun mulAlpha(dst: LongArray) {
        for (i in dst.indices) dst[i] = xtime(dst[i])
    }

    /** XORs [length] bytes of [src] from [offset] into [dst], zero-extended to whole words. */
    fun xorPacked(src: ByteArray, offset: Int, length: Int, dst: LongArray) {
        val full = length ushr 3
        var p = offset
        for (w in 0 until full) {
            val v = (src[p].toLong() and 0xFF) or
                ((src[p + 1].toLong() and 0xFF) shl 8) or
                ((src[p + 2].toLong() and 0xFF) shl 16) or
                ((src[p + 3].toLong() and 0xFF) shl 24) or
                ((src[p + 4].toLong() and 0xFF) shl 32) or
                ((src[p + 5].toLong() and 0xFF) shl 40) or
                ((src[p + 6].toLong() and 0xFF) shl 48) or
                ((src[p + 7].toLong() and 0xFF) shl 56)
            dst[w] = dst[w] xor v
            p += 8
        }
        val rest = length and 7
        if (rest != 0) {
            var v = 0L
            for (j in 0 until rest) v = v or ((src[p + j].toLong() and 0xFF) shl (8 * j))
            dst[full] = dst[full] xor v
        }
    }

    /** Writes the first [length] bytes of [src] to [dst] at [offset]. */
    fun unpack(src: LongArray, dst: ByteArray, offset: Int, length: Int) {
        var p = offset
        val full = length ushr 3
        for (w in 0 until full) {
            val v = src[w]
            dst[p] = v.toByte()
            dst[p + 1] = (v ushr 8).toByte()
            dst[p + 2] = (v ushr 16).toByte()
            dst[p + 3] = (v ushr 24).toByte()
            dst[p + 4] = (v ushr 32).toByte()
            dst[p + 5] = (v ushr 40).toByte()
            dst[p + 6] = (v ushr 48).toByte()
            dst[p + 7] = (v ushr 56).toByte()
            p += 8
        }
        val rest = length and 7
        if (rest != 0) {
            val v = src[full]
            for (j in 0 until rest) dst[p + j] = (v ushr (8 * j)).toByte()
        }
    }
}
