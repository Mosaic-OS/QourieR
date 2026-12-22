package app.mosaicos.qourier.core.raptorq

import kotlin.math.max
import kotlin.math.min

class RaptorQEncoder(private val data: ByteArray, val symbolSize: Int) {

    /** K: source symbols in the block. */
    val sourceSymbols: Int = max(1, (data.size + symbolSize - 1) / symbolSize)

    init {
        require(symbolSize > 0) { "symbol size must be positive" }
        require(sourceSymbols <= RaptorQParams.MAX_SOURCE_SYMBOLS) {
            "$sourceSymbols symbols of $symbolSize B exceed RaptorQ's " +
                "${RaptorQParams.MAX_SOURCE_SYMBOLS}-symbol limit"
        }
    }

    private val params = RaptorQParams.forSourceSymbols(sourceSymbols)
    private val words = Symbols.words(symbolSize)

    /** The L intermediate symbols every repair symbol is drawn from. Computing them is the
     *  one expensive step (one solve, same as a decode); construct off the main thread. */
    private val intermediate: Array<LongArray> = run {
        val isis = LongArray(params.kPrime) { it.toLong() }
        RaptorQSolver(params, symbolSize).solve(isis) { row, dst ->
            if (row < sourceSymbols) Symbols.xorPacked(data, row * symbolSize, sourceLength(row), dst)
        } ?: error("RaptorQ constraint matrix is singular for K'=${params.kPrime}")
    }

    private val scratch = object : ThreadLocal<Scratch>() {
        override fun initialValue() = Scratch(words)
    }

    /** Writes encoding symbol [esi] ([symbolSize] bytes) to [out] at [offset]. Thread safe. */
    fun encode(esi: Int, out: ByteArray, offset: Int) {
        require(esi >= 0) { "negative ESI" }
        if (esi < sourceSymbols) {
            val n = sourceLength(esi)
            System.arraycopy(data, esi * symbolSize, out, offset, n)
            java.util.Arrays.fill(out, offset + n, offset + symbolSize, 0.toByte())
            return
        }
        val s = scratch.get()!!
        symbolForIsi(params.isiForEsi(esi), s)
        Symbols.unpack(s.symbol, out, offset, symbolSize)
    }

    /** Enc[] over the intermediate symbols. Exposed for the tests, which check systematicity. */
    internal fun symbolForIsi(isi: Long, into: Scratch) {
        java.util.Arrays.fill(into.symbol, 0L)
        val n = params.columns(isi, into.columns)
        for (i in 0 until n) Symbols.xorInto(into.symbol, intermediate[into.columns[i]])
    }

    private fun sourceLength(index: Int): Int = min(symbolSize, data.size - index * symbolSize).coerceAtLeast(0)

    internal class Scratch(words: Int) {
        val columns = IntArray(RaptorQParams.MAX_ROW_COLUMNS)
        val symbol = LongArray(words)
    }
}

/**
 * Collects encoding symbols for one source block and solves for the source symbols.
 *
 * [add] is cheap and meant to be called as codes arrive; [decode] is the expensive part and works
 * on a [snapshot], so the caller can run it on another thread while collection continues.
 */
class RaptorQDecoder(val sourceSymbols: Int, val symbolSize: Int) {

    init {
        require(symbolSize > 0) { "symbol size must be positive" }
    }

    private val params = RaptorQParams.forSourceSymbols(sourceSymbols)
    private val symbols = HashMap<Int, ByteArray>()

    /** Distinct encoding symbols stored so far. */
    val receivedCount: Int get() = symbols.size

    /** @return false for a symbol already held (or an invalid ESI). */
    fun add(esi: Int, payload: ByteArray, offset: Int): Boolean {
        if (esi < 0 || symbols.containsKey(esi)) return false
        symbols[esi] = payload.copyOfRange(offset, offset + symbolSize)
        return true
    }

    fun contains(esi: Int): Boolean = symbols.containsKey(esi)

    /** The symbols held right now; stored arrays are never modified, so this is safe to share. */
    fun snapshot(): Map<Int, ByteArray> = HashMap(symbols)

    /**
     * Recovers the K source symbols, concatenated (K x symbolSize bytes), or returns null if the
     * symbols in [snapshot] do not determine them yet. Pure function of [snapshot]; thread safe.
     */
    fun decode(snapshot: Map<Int, ByteArray>): ByteArray? {
        val k = sourceSymbols
        val t = symbolSize
        val out = ByteArray(k * t)

        var sourceHeld = 0
        for (esi in 0 until k) if (snapshot.containsKey(esi)) sourceHeld++
        if (sourceHeld == k) {
            for (esi in 0 until k) System.arraycopy(snapshot.getValue(esi), 0, out, esi * t, t)
            return out
        }
        if (snapshot.size < k) return null

        // K + a small margin is all the RFC's guarantees need; more rows only add dense work.
        val budget = k + EXTRA_ROWS
        val chosen = ArrayList<Map.Entry<Int, ByteArray>>(min(snapshot.size, budget))
        for (entry in snapshot.entries) if (entry.key < k && chosen.size < budget) chosen.add(entry)
        for (entry in snapshot.entries) if (entry.key >= k && chosen.size < budget) chosen.add(entry)

        val padding = params.kPrime - k
        val isis = LongArray(chosen.size + padding)
        val values = arrayOfNulls<ByteArray>(chosen.size)
        for (i in chosen.indices) {
            isis[i] = params.isiForEsi(chosen[i].key)
            values[i] = chosen[i].value
        }
        // Padding symbols ISI K .. K'-1 are known zeros: free equations.
        for (i in 0 until padding) isis[chosen.size + i] = (k + i).toLong()

        val c = RaptorQSolver(params, t).solve(isis) { row, dst ->
            if (row < values.size) Symbols.xorPacked(values[row]!!, 0, t, dst)
        } ?: return null

        val columns = IntArray(RaptorQParams.MAX_ROW_COLUMNS)
        val symbol = LongArray(Symbols.words(t))
        for (esi in 0 until k) {
            val held = snapshot[esi]
            if (held != null) {
                System.arraycopy(held, 0, out, esi * t, t)
            } else {
                java.util.Arrays.fill(symbol, 0L)
                val n = params.columns(esi.toLong(), columns)
                for (i in 0 until n) Symbols.xorInto(symbol, c[columns[i]])
                Symbols.unpack(symbol, out, esi * t, t)
            }
        }
        return out
    }

    companion object {
        const val MAX_SOURCE_SYMBOLS = RaptorQParams.MAX_SOURCE_SYMBOLS
        private const val EXTRA_ROWS = 24
    }
}
