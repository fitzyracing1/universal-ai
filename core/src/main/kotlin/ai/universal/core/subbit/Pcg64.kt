// Copyright (c) 2026 Joshua Almeida
package ai.universal.core.subbit

import kotlin.math.exp
import kotlin.math.ln1p

/**
 * Bit-exact port of numpy's `SeedSequence` + `PCG64` bit generator and its float32
 * ziggurat `standard_normal`, so the Python subbit codebooks can be rebuilt on a phone.
 *
 * `Pcg64.fromEntropy(longArrayOf(base, stage, block))` matches
 * `np.random.Generator(np.random.PCG64([base, stage, block]))` in numpy >= 1.17.
 */
class Pcg64 private constructor(private var stateHi: Long, private var stateLo: Long,
                                private val incHi: Long, private val incLo: Long) {
    private var hasUint32 = false
    private var uinteger = 0

    private fun step() {
        // state = state * MULT + inc (mod 2^128)
        val lo = stateLo * MULT_LO
        val hi = unsignedMulHigh(stateLo, MULT_LO) + stateHi * MULT_LO + stateLo * MULT_HI
        val sumLo = lo + incLo
        val carry = if (java.lang.Long.compareUnsigned(sumLo, lo) < 0) 1L else 0L
        stateLo = sumLo
        stateHi = hi + incHi + carry
    }

    /** Next raw 64-bit output (XSL-RR), same as `PCG64.random_raw()`. */
    fun nextLong(): Long {
        step()
        return java.lang.Long.rotateRight(stateHi xor stateLo, (stateHi ushr 58).toInt())
    }

    /** numpy `next_uint32`: low half first, then the buffered high half. */
    fun nextInt(): Int {
        if (hasUint32) {
            hasUint32 = false
            return uinteger
        }
        val next = nextLong()
        hasUint32 = true
        uinteger = (next ushr 32).toInt()
        return next.toInt()
    }

    /** numpy `next_float`: 24 random bits in [0, 1). */
    fun nextFloat(): Float = (nextInt() ushr 8).toFloat() * (1.0f / 16777216.0f)

    /** numpy `random_standard_normal_f` (float32 ziggurat). */
    fun standardNormalFloat(): Float {
        val ki = ZigguratTables.KI
        val wi = ZigguratTables.WI
        val fi = ZigguratTables.FI
        while (true) {
            val r = nextInt()
            val idx = r and 0xff
            val rabs = (r ushr 9) and 0x007fffff
            val sign = if (((r ushr 8) and 1) == 1) -1.0f else 1.0f
            val x = rabs.toFloat() * wi[idx] * sign
            if (rabs < ki[idx]) return x
            if (idx == 0) {
                while (true) {
                    val xx = -ZigguratTables.NOR_INV_R_F * ln1p(-nextFloat())
                    val yy = -ln1p(-nextFloat())
                    if (yy + yy > xx * xx) {
                        return if (((rabs ushr 8) and 1) == 1) -(ZigguratTables.NOR_R_F + xx)
                        else ZigguratTables.NOR_R_F + xx
                    }
                }
            } else {
                val lhs = (fi[idx - 1] - fi[idx]) * nextFloat() + fi[idx]
                if (lhs.toDouble() < exp(-0.5 * x.toDouble() * x.toDouble())) return x
            }
        }
    }

    fun fillStandardNormal(out: FloatArray) {
        for (i in out.indices) out[i] = standardNormalFloat()
    }

    companion object {
        private const val MULT_HI = 2549297995355413924L
        private const val MULT_LO = 4865540595714422341L

        /** Seed exactly like `np.random.PCG64(entropy)` for a list of non-negative ints. */
        fun fromEntropy(entropy: LongArray): Pcg64 {
            val words = SeedSequence(entropy).generateState64(4)
            return fromSeed(words[0], words[1], words[2], words[3])
        }

        /** `pcg64_set_seed(seed = (hi, lo), inc = (hi, lo))` */
        fun fromSeed(seedHi: Long, seedLo: Long, incSeqHi: Long, incSeqLo: Long): Pcg64 {
            // inc = (initseq << 1) | 1
            val incHi = (incSeqHi shl 1) or (incSeqLo ushr 63)
            val incLo = (incSeqLo shl 1) or 1L
            val g = Pcg64(0L, 0L, incHi, incLo)
            g.step()
            val lo = g.stateLo + seedLo
            val carry = if (java.lang.Long.compareUnsigned(lo, g.stateLo) < 0) 1L else 0L
            g.stateLo = lo
            g.stateHi = g.stateHi + seedHi + carry
            g.step()
            return g
        }

        /** Unsigned high 64 bits of a*b (Math.multiplyHigh needs API 31, so do it by hand). */
        internal fun unsignedMulHigh(a: Long, b: Long): Long {
            val aLo = a and 0xFFFFFFFFL
            val aHi = a ushr 32
            val bLo = b and 0xFFFFFFFFL
            val bHi = b ushr 32
            val ll = aLo * bLo
            val lh = aLo * bHi
            val hl = aHi * bLo
            val hh = aHi * bHi
            val mid = (ll ushr 32) + (lh and 0xFFFFFFFFL) + (hl and 0xFFFFFFFFL)
            return hh + (lh ushr 32) + (hl ushr 32) + (mid ushr 32)
        }
    }
}

/** numpy `SeedSequence` (pool size 4, no spawn key). */
class SeedSequence(entropy: LongArray) {
    private val pool = IntArray(POOL_SIZE)

    init {
        val ent = coerce(entropy)
        val hashConst = intArrayOf(INIT_A)
        for (i in 0 until POOL_SIZE) {
            pool[i] = hashmix(if (i < ent.size) ent[i] else 0, hashConst)
        }
        for (iSrc in 0 until POOL_SIZE) for (iDst in 0 until POOL_SIZE) {
            if (iSrc != iDst) pool[iDst] = mix(pool[iDst], hashmix(pool[iSrc], hashConst))
        }
        for (iSrc in POOL_SIZE until ent.size) for (iDst in 0 until POOL_SIZE) {
            pool[iDst] = mix(pool[iDst], hashmix(ent[iSrc], hashConst))
        }
    }

    fun generateState32(nWords: Int): IntArray {
        val out = IntArray(nWords)
        var hashConst = INIT_B
        for (i in 0 until nWords) {
            var v = pool[i % POOL_SIZE]
            v = v xor hashConst
            hashConst *= MULT_B
            v *= hashConst
            v = v xor (v ushr XSHIFT)
            out[i] = v
        }
        return out
    }

    fun generateState64(nWords: Int): LongArray {
        val w = generateState32(nWords * 2)
        return LongArray(nWords) { (w[2 * it].toLong() and 0xFFFFFFFFL) or (w[2 * it + 1].toLong() shl 32) }
    }

    private companion object {
        const val POOL_SIZE = 4
        const val INIT_A = 0x43b0d7e5
        const val MULT_A = 0x931e8875.toInt()
        const val INIT_B = 0x8b51f9dd.toInt()
        const val MULT_B = 0x58f38ded
        const val MIX_MULT_L = 0xca01f9dd.toInt()
        const val MIX_MULT_R = 0x4973f715
        const val XSHIFT = 16

        fun hashmix(value: Int, hashConst: IntArray): Int {
            var v = value xor hashConst[0]
            hashConst[0] *= MULT_A
            v *= hashConst[0]
            return v xor (v ushr XSHIFT)
        }

        fun mix(x: Int, y: Int): Int {
            val r = MIX_MULT_L * x - MIX_MULT_R * y
            return r xor (r ushr XSHIFT)
        }

        /** `_coerce_to_uint32_array` for a sequence of non-negative ints. */
        fun coerce(entropy: LongArray): IntArray {
            val out = ArrayList<Int>()
            for (e in entropy) {
                require(e >= 0) { "entropy values must be non-negative" }
                if (e == 0L) {
                    out.add(0)
                } else {
                    var n = e
                    while (n > 0) {
                        out.add((n and 0xFFFFFFFFL).toInt())
                        n = n ushr 32
                    }
                }
            }
            return out.toIntArray()
        }
    }
}
