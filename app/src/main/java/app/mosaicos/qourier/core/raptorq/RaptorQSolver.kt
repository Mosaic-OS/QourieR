package app.mosaicos.qourier.core.raptorq

/** Supplies the right-hand side of the LT rows: XORs the symbol of LT row [row] into [dst]. */
internal fun interface RowValues {
    fun xorInto(row: Int, dst: LongArray)
}

/**
 * Solves the RaptorQ constraint system A * C = D (RFC 6330, sections 5.3.3.4 and 5.4) for the L
 * intermediate symbols. The encoder feeds it the K' source symbols, the decoder whatever encoding
 * symbols arrived; the pre-coding rows (S LDPC, H HDPC) are the same either way.
 *
 * This is inactivation decoding: Gaussian elimination with a pivot order that keeps almost all of
 * the work sparse.
 *
 *  1. Sparse phase, on the structure only. Columns start out active, except the P PI columns,
 *     which the RFC makes inactive from the outset. Repeatedly take an unused binary row with the
 *     fewest active columns: one of them becomes that row's pivot, the others are inactivated.
 *     Usually the row has exactly one, which is plain peeling.
 *  2. Every pivot column is now a known symbol plus a GF(2) combination of inactive columns. The
 *     rows that never became pivots, plus the H dense GF(256) HDPC rows, collapse to a small dense
 *     system over the inactive columns alone, solved by Gaussian elimination. The HDPC rows are
 *     never built as matrices: their MT x GAMMA structure turns into one running recurrence over
 *     the columns, which costs O(K) symbol operations instead of O(H x K).
 *  3. Back-substitution through the sparse pivot rows, in pivot order.
 *
 * Every step is exact elimination, so a solve succeeds precisely when the rows determine C, and
 * the RFC's recovery guarantees apply unchanged.
 */
internal class RaptorQSolver(private val params: RaptorQParams, symbolSize: Int) {

    private val words = Symbols.words(symbolSize)

    /** Size of the dense system in the last solve: P plus the columns inactivated on the way. */
    var lastInactiveColumns: Int = 0
        private set

    /**
     * @param isis the ISI of each LT row
     * @param values the symbol of each LT row (by index into [isis]); rows it leaves untouched are
     *   zero, which is what padding symbols are
     * @return C[0] .. C[L-1], or null if these rows do not determine them
     */
    fun solve(isis: LongArray, values: RowValues): Array<LongArray>? {
        val p = params
        val rows = Rows.build(p, isis)

        // ---- Phase 1: choose pivots and inactivations -------------------------------------
        val sparse = SparsePhase(p, rows)
        sparse.run()
        val pivots = sparse.pivots
        val inactiveCols = sparse.inactiveColumns()
        val u = inactiveCols.size
        lastInactiveColumns = u

        val residual = IntList(64)
        for (r in 0 until rows.count) if (!sparse.used[r]) residual.add(r)
        if (residual.size + p.h < u) return null // fewer equations than unknowns

        val inactIndex = IntArray(p.l) { -1 }
        for (i in 0 until u) inactIndex[inactiveCols[i]] = i
        val pivotOrder = sparse.pivotOrder

        // ---- Phase 2a: each pivot column as symbol + GF(2) combination of inactive columns -
        val vWords = (u + 63) ushr 6
        val vBits = LongArray(pivots * vWords)
        val sym = arrayOfNulls<LongArray>(pivots)
        for (k in 0 until pivots) {
            val r = sparse.pivotRow[k]
            val pivotCol = sparse.pivotCol[k]
            val s = LongArray(words)
            if (r >= p.s) values.xorInto(r - p.s, s)
            val base = k * vWords
            for (idx in rows.start[r] until rows.start[r + 1]) {
                val col = rows.cols[idx]
                if (col == pivotCol) continue
                val ii = inactIndex[col]
                if (ii >= 0) {
                    val wi = base + (ii ushr 6)
                    vBits[wi] = vBits[wi] xor (1L shl ii)
                } else {
                    // A column pivoted earlier: when this row was chosen, every column it held
                    // was either still active (this pivot or now inactivated) or already settled.
                    val kk = pivotOrder[col]
                    val other = kk * vWords
                    for (wi in 0 until vWords) vBits[base + wi] = vBits[base + wi] xor vBits[other + wi]
                    Symbols.xorInto(s, sym[kk]!!)
                }
            }
            sym[k] = s
        }

        // ---- Phase 2b: the dense system over the inactive columns ---------------------------
        val denseRows = residual.size + p.h
        val coef = Array(denseRows) { ByteArray(u) }
        val rhs = Array(denseRows) { LongArray(words) }

        val bits = LongArray(vWords)
        for (i in 0 until residual.size) {
            val r = residual[i]
            java.util.Arrays.fill(bits, 0L)
            if (r >= p.s) values.xorInto(r - p.s, rhs[i])
            for (idx in rows.start[r] until rows.start[r + 1]) {
                val col = rows.cols[idx]
                val ii = inactIndex[col]
                if (ii >= 0) {
                    bits[ii ushr 6] = bits[ii ushr 6] xor (1L shl ii)
                } else {
                    val kk = pivotOrder[col]
                    val other = kk * vWords
                    for (wi in 0 until vWords) bits[wi] = bits[wi] xor vBits[other + wi]
                    Symbols.xorInto(rhs[i], sym[kk]!!)
                }
            }
            val row = coef[i]
            for (ii in 0 until u) {
                if ((bits[ii ushr 6] ushr ii) and 1L != 0L) row[ii] = 1
            }
        }
        addHdpcRows(inactIndex, u, pivotOrder, vBits, vWords, sym, coef, rhs, residual.size)

        val solution = eliminate(coef, rhs, u) ?: return null

        // ---- Phase 3: back-substitution, reusing the pivot buffers for C -------------------
        val c = arrayOfNulls<LongArray>(p.l)
        for (i in 0 until u) c[inactiveCols[i]] = solution[i]
        for (k in 0 until pivots) {
            val r = sparse.pivotRow[k]
            val pivotCol = sparse.pivotCol[k]
            val s = sym[k]!!
            java.util.Arrays.fill(s, 0L)
            if (r >= p.s) values.xorInto(r - p.s, s)
            for (idx in rows.start[r] until rows.start[r + 1]) {
                val col = rows.cols[idx]
                if (col != pivotCol) Symbols.xorInto(s, c[col]!!)
            }
            c[pivotCol] = s
        }
        @Suppress("UNCHECKED_CAST")
        return c as Array<LongArray>
    }

    /**
     * The H HDPC relations, reduced to the inactive columns:
     *
     *   MT * GAMMA * (C[0] .. C[K'+S-1]) + (C[K'+S] .. C[L-1]) = 0
     *
     * GAMMA is lower triangular with GAMMA[i][j] = alpha^(i-j), so Z = GAMMA * x obeys
     * Z[col] = alpha * Z[col-1] + x[col]. Each column of MT has two ones (rows chosen by Rand),
     * except the last, which is alpha^i in row i. One pass over the columns therefore builds all H
     * rows, for the symbol part and the inactive-coefficient part alike.
     */
    private fun addHdpcRows(
        inactIndex: IntArray,
        u: Int,
        pivotOrder: IntArray,
        vBits: LongArray,
        vWords: Int,
        sym: Array<LongArray?>,
        coef: Array<ByteArray>,
        rhs: Array<LongArray>,
        firstRow: Int
    ) {
        val p = params
        val h = p.h
        val packed = (u + 7) ushr 3 // GF(256) coefficients, eight per word
        val zVec = LongArray(packed)
        val zSym = LongArray(words)
        val accVec = Array(h) { LongArray(packed) }
        val accSym = Array(h) { LongArray(words) }
        val last = p.kPrime + p.s - 1

        for (col in 0..last) {
            Symbols.mulAlpha(zVec)
            Symbols.mulAlpha(zSym)
            val ii = inactIndex[col]
            if (ii >= 0) {
                zVec[ii ushr 3] = zVec[ii ushr 3] xor (1L shl ((ii and 7) shl 3))
            } else {
                val kk = pivotOrder[col]
                val base = kk * vWords
                for (wi in 0 until vWords) {
                    var word = vBits[base + wi]
                    while (word != 0L) {
                        val bit = (wi shl 6) + java.lang.Long.numberOfTrailingZeros(word)
                        zVec[bit ushr 3] = zVec[bit ushr 3] xor (1L shl ((bit and 7) shl 3))
                        word = word and (word - 1)
                    }
                }
                Symbols.xorInto(zSym, sym[kk]!!)
            }
            if (col < last) {
                val r1 = RaptorQParams.rand((col + 1).toLong(), 6, h)
                val r2 = (r1 + RaptorQParams.rand((col + 1).toLong(), 7, h - 1) + 1) % h
                Symbols.xorInto(accVec[r1], zVec)
                Symbols.xorInto(accSym[r1], zSym)
                Symbols.xorInto(accVec[r2], zVec)
                Symbols.xorInto(accSym[r2], zSym)
            } else {
                for (i in 0 until h) {
                    val f = Octets.alphaPow(i)
                    Symbols.mulAddInto(accVec[i], zVec, f)
                    Symbols.mulAddInto(accSym[i], zSym, f)
                }
            }
        }

        for (i in 0 until h) {
            val row = coef[firstRow + i]
            val acc = accVec[i]
            for (ii in 0 until u) row[ii] = (acc[ii ushr 3] ushr ((ii and 7) shl 3)).toByte()
            // + C[K'+S+i], an HDPC symbol: a PI column, so inactive.
            val hi = inactIndex[p.hdpcStart + i]
            row[hi] = (row[hi].toInt() xor 1).toByte()
            rhs[firstRow + i] = accSym[i]
        }
    }

    /**
     * Gauss-Jordan elimination over GF(256) on a [coef] x unknowns = [rhs] system with more rows
     * than [u] unknowns. Returns the u solutions, or null if the system is rank deficient.
     */
    private fun eliminate(coef: Array<ByteArray>, rhs: Array<LongArray>, u: Int): Array<LongArray>? {
        val n = coef.size
        val order = IntArray(n) { it }
        val mul = Octets.MUL
        for (j in 0 until u) {
            var found = -1
            for (t in j until n) {
                if (coef[order[t]][j].toInt() != 0) {
                    found = t
                    break
                }
            }
            if (found < 0) return null
            val swap = order[j]; order[j] = order[found]; order[found] = swap

            val pr = order[j]
            val prow = coef[pr]
            val pv = prow[j].toInt() and 0xFF
            if (pv != 1) {
                val inv = Octets.inv(pv)
                val base = inv shl 8
                for (x in j until u) prow[x] = mul[base or (prow[x].toInt() and 0xFF)]
                Symbols.scale(rhs[pr], inv)
            }
            for (t in 0 until n) {
                if (t == j) continue
                val qr = order[t]
                val qrow = coef[qr]
                val f = qrow[j].toInt() and 0xFF
                if (f == 0) continue
                if (f == 1) {
                    for (x in j until u) qrow[x] = (qrow[x].toInt() xor prow[x].toInt()).toByte()
                } else {
                    val base = f shl 8
                    for (x in j until u) {
                        val pvx = prow[x].toInt() and 0xFF
                        if (pvx != 0) qrow[x] = (qrow[x].toInt() xor mul[base or pvx].toInt()).toByte()
                    }
                }
                Symbols.mulAddInto(rhs[qr], rhs[pr], f)
            }
        }
        return Array(u) { rhs[order[it]] }
    }

    /**
     * The binary rows in compressed form: the S LDPC rows (section 5.3.3.3), then one LT row per
     * ISI. Columns cancel in pairs, since every coefficient is in GF(2).
     */
    private class Rows(val count: Int, val start: IntArray, val cols: IntArray) {
        companion object {
            fun build(p: RaptorQParams, isis: LongArray): Rows {
                val count = p.s + isis.size
                val start = IntArray(count + 1)
                val out = IntList(count * 8 + p.b * 3 + p.s * 3)

                val ldpc = Array(p.s) { IntList(8) }
                for (i in 0 until p.s) ldpc[i].add(p.b + i)
                for (i in 0 until p.b) {
                    val a = 1 + i / p.s
                    var b = i % p.s
                    ldpc[b].add(i)
                    b = (b + a) % p.s
                    ldpc[b].add(i)
                    b = (b + a) % p.s
                    ldpc[b].add(i)
                }
                for (i in 0 until p.s) {
                    ldpc[i].add(p.w + i % p.p)
                    ldpc[i].add(p.w + (i + 1) % p.p)
                }
                for (r in 0 until p.s) {
                    start[r] = out.size
                    val list = ldpc[r]
                    out.addCancellingPairs(list.data, list.size)
                }

                val tmp = IntArray(RaptorQParams.MAX_ROW_COLUMNS)
                for (i in isis.indices) {
                    start[p.s + i] = out.size
                    val n = p.columns(isis[i], tmp)
                    out.addCancellingPairs(tmp, n)
                }
                start[count] = out.size
                return Rows(count, start, out.toArray())
            }
        }
    }

    /** Phase 1: pivot selection with inactivation, on the row/column structure alone. */
    private class SparsePhase(private val p: RaptorQParams, private val rows: Rows) {
        val used = BooleanArray(rows.count)
        val pivotRow = IntArray(p.w)
        val pivotCol = IntArray(p.w)
        val pivotOrder = IntArray(p.l) { -1 }
        var pivots = 0
            private set

        private val active = BooleanArray(p.l)
        private val count = IntArray(rows.count)
        private val inactivated = IntList(64)

        // Rows containing each LT column (PI columns are never active, so need no index).
        private val colStart = IntArray(p.w + 1)
        private val colRows: IntArray

        init {
            for (c in 0 until p.w) active[c] = true
            val occurrences = IntArray(p.w)
            for (r in 0 until rows.count) {
                for (idx in rows.start[r] until rows.start[r + 1]) {
                    val c = rows.cols[idx]
                    if (c < p.w) {
                        occurrences[c]++
                        count[r]++
                    }
                }
            }
            for (c in 0 until p.w) colStart[c + 1] = colStart[c] + occurrences[c]
            colRows = IntArray(colStart[p.w])
            val fill = colStart.copyOf(p.w)
            for (r in 0 until rows.count) {
                for (idx in rows.start[r] until rows.start[r + 1]) {
                    val c = rows.cols[idx]
                    if (c < p.w) colRows[fill[c]++] = r
                }
            }
        }

        fun run() {
            var maxCount = 0
            for (r in 0 until rows.count) if (count[r] > maxCount) maxCount = count[r]
            val buckets = Array(maxCount + 1) { IntList(16) }
            for (r in 0 until rows.count) if (count[r] > 0) buckets[count[r]].add(r)
            var minBucket = 1

            while (true) {
                // The unused row with the fewest active columns. Buckets hold stale entries;
                // an entry is current only if the row's count still matches its bucket.
                var r = -1
                while (minBucket <= maxCount) {
                    val bucket = buckets[minBucket]
                    if (bucket.size == 0) {
                        minBucket++
                        continue
                    }
                    val candidate = bucket.removeLast()
                    if (!used[candidate] && count[candidate] == minBucket) {
                        r = candidate
                        break
                    }
                }
                if (r < 0) break

                used[r] = true
                var pivot = -1
                for (idx in rows.start[r] until rows.start[r + 1]) {
                    val c = rows.cols[idx]
                    if (!active[c]) continue
                    if (pivot < 0) pivot = c else inactivated.add(c)
                    active[c] = false
                    for (ci in colStart[c] until colStart[c + 1]) {
                        val other = colRows[ci]
                        if (used[other]) continue
                        val n = --count[other]
                        if (n > 0) {
                            buckets[n].add(other)
                            if (n < minBucket) minBucket = n
                        }
                    }
                }
                pivotOrder[pivot] = pivots
                pivotRow[pivots] = r
                pivotCol[pivots] = pivot
                pivots++
            }

            // LT columns no binary row could pin down: only the dense rows can.
            for (c in 0 until p.w) {
                if (active[c]) {
                    active[c] = false
                    inactivated.add(c)
                }
            }
        }

        /** The P PI columns, then every column inactivated during the sparse phase. */
        fun inactiveColumns(): IntArray {
            val out = IntArray(p.p + inactivated.size)
            for (i in 0 until p.p) out[i] = p.w + i
            for (i in 0 until inactivated.size) out[p.p + i] = inactivated[i]
            return out
        }
    }

    /** A growable IntArray. */
    private class IntList(capacity: Int) {
        var data = IntArray(maxOf(capacity, 4))
            private set
        var size = 0
            private set

        operator fun get(i: Int): Int = data[i]

        fun add(v: Int) {
            if (size == data.size) data = data.copyOf(size * 2)
            data[size++] = v
        }

        fun removeLast(): Int = data[--size]

        /** Appends [n] values from [src] after cancelling equal values in pairs (GF(2)). */
        fun addCancellingPairs(src: IntArray, n: Int) {
            java.util.Arrays.sort(src, 0, n)
            var i = 0
            while (i < n) {
                var j = i
                while (j < n && src[j] == src[i]) j++
                if ((j - i) and 1 == 1) add(src[i])
                i = j
            }
        }

        fun toArray(): IntArray = data.copyOf(size)
    }
}
