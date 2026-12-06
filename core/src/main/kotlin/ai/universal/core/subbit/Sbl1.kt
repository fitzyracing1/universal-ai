// Copyright (c) 2026 Joshua Almeida
package ai.universal.core.subbit

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One seed-coded weight tensor (see subbit.codec.SeedCode). */
class SeedCode(
    val name: String,
    val shape: IntArray,
    val block: Int,
    val seedBits: Int,
    val scaleBits: Int,
    val stages: Int,
    val baseSeed: Long,
    val idx: Array<IntArray>,   // [stage][block] chosen candidate (the "seed")
    val q: Array<IntArray>,     // [stage][block] quantised scale level
    val amax: FloatArray,       // [stage]
    val searched: Boolean,
) {
    val numel: Int get() = shape.fold(1) { a, b -> a * b }
    val nblocks: Int get() = idx[0].size

    /** Stored bits, same accounting as nexus_ai_sub_nano.pack.stored_bits_for_code. */
    fun storedBits(): Long {
        val seed = if (searched) seedBits else 0
        return stages.toLong() * nblocks * (seed + scaleBits) + 64 + 32L * stages + 32L * shape.size + 32
    }

    fun alphas(stage: Int): FloatArray {
        val l = (1 shl scaleBits)
        val a = amax[stage]
        return FloatArray(nblocks) { b ->
            if (scaleBits == 1) {
                if (q[stage][b] > 0) a else -a
            } else {
                // numpy: (amax * (2.0*q - (L-1)) / (L-1)) in float64, then float32
                ((a.toDouble() * (2.0 * q[stage][b] - (l - 1))) / (l - 1)).toFloat()
            }
        }
    }

    /** Regenerate the dense float32 tensor from seeds (subbit.codec.decode). */
    fun decode(): FloatArray {
        val out = FloatArray(nblocks * block)
        for (m in 0 until stages) {
            val cb = Codebook.get(baseSeed, m, block, seedBits)
            val alpha = alphas(m)
            for (b in 0 until nblocks) {
                val row = idx[m][b] * block
                val base = b * block
                val a = alpha[b]
                for (k in 0 until block) out[base + k] += a * cb[row + k]
            }
        }
        return if (out.size == numel) out else out.copyOf(numel)
    }
}

/** Candidate matrices: (2^seedBits, block) standard normals from PCG64([seed, stage, block]). */
object Codebook {
    private val cache = object : LinkedHashMap<String, FloatArray>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>?) = size > 4
    }

    @Synchronized
    fun get(baseSeed: Long, stage: Int, block: Int, seedBits: Int): FloatArray {
        require(seedBits in 0..20) { "seed_bits must be in [0, 20]" }
        val key = "$baseSeed/$stage/$block/$seedBits"
        return cache.getOrPut(key) {
            val g = Pcg64.fromEntropy(longArrayOf(baseSeed, stage.toLong(), block.toLong()))
            FloatArray((1 shl seedBits) * block).also { g.fillStandardNormal(it) }
        }
    }
}

/** A parsed `.sbl1` file (format: nexus_ai_sub_nano/pack.py, version 1). */
class Sbl1Model(
    val setting: String,
    val sizes: IntArray,
    val codes: Map<String, SeedCode>,
    val others: Map<String, Pair<IntArray, FloatArray>>,
    val baseSeed: Long,
    val ftSteps: Long,
    val fileBytes: Int,
) {
    /** Dense parameters: W{i} as (in, out) row-major, b{i} as (out). */
    val params: Map<String, FloatArray> by lazy {
        val p = HashMap<String, FloatArray>()
        for ((k, v) in others) p[k] = v.second
        for ((k, c) in codes) p[k] = c.decode()
        p
    }

    val paramCount: Long get() = codes.values.sumOf { it.numel.toLong() } + others.values.sumOf { it.second.size.toLong() }
    val storedBits: Long get() = codes.values.sumOf { it.storedBits() } + others.values.sumOf { it.second.size * 16L }
    val bitsPerWeight: Double get() = storedBits.toDouble() / paramCount

    /** ReLU MLP forward pass for one input row; returns logits (no front-end). */
    fun mlp(x: FloatArray): FloatArray {
        require(x.size == sizes[0]) { "expected ${sizes[0]} inputs, got ${x.size}" }
        var h = x
        val layers = sizes.size - 1
        for (i in 0 until layers) {
            val w = params["W$i"] ?: error("missing W$i")
            val b = params["b$i"] ?: error("missing b$i")
            val nIn = sizes[i]
            val nOut = sizes[i + 1]
            val acc = DoubleArray(nOut) { b[it].toDouble() }
            for (r in 0 until nIn) {
                val v = h[r]
                if (v == 0f) continue
                val off = r * nOut
                for (c in 0 until nOut) acc[c] += v.toDouble() * w[off + c]
            }
            h = FloatArray(nOut) { c ->
                val y = acc[c].toFloat()
                if (i < layers - 1 && y < 0f) 0f else y
            }
        }
        return h
    }

    companion object {
        private val MAGIC = byteArrayOf('S'.code.toByte(), 'B'.code.toByte(), 'L'.code.toByte(), '1'.code.toByte())

        fun parse(data: ByteArray): Sbl1Model {
            val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(4).also { buf.get(it) }
            require(magic.contentEquals(MAGIC)) { "not an .sbl1 file" }
            val version = u8(buf)
            require(version == 1) { "unsupported .sbl1 version $version" }
            u8(buf) // flags
            val nCodes = u8(buf)
            val nOthers = u8(buf)
            val nSizes = u8(buf)
            u8(buf) // reserved
            val sizes = IntArray(nSizes) { u16(buf) }
            val setting = ascii(buf, u8(buf))
            val block = u16(buf)
            val seedBits = u8(buf)
            val scaleBits = u8(buf)
            val stages = u8(buf)
            val baseSeed = u32(buf)
            val ftSteps = u32(buf)

            val codes = LinkedHashMap<String, SeedCode>()
            repeat(nCodes) {
                val name = ascii(buf, u8(buf))
                val shape = readShape(buf)
                val tensorSeed = buf.long
                require(tensorSeed >= 0) { "base seed above 2^63 is not supported" }
                val searched = u8(buf) != 0
                val amax = FloatArray(stages) { buf.float }
                val numel = shape.fold(1) { a, b -> a * b }
                val nblocks = (numel + block - 1) / block
                val n = stages * nblocks
                val usedSeedBits = if (searched) seedBits else 0
                val idxRaw = ByteArray(packedBytes(n, usedSeedBits)).also { buf.get(it) }
                val qRaw = ByteArray(packedBytes(n, scaleBits)).also { buf.get(it) }
                val idxFlat = unpackInts(idxRaw, usedSeedBits, n)
                val qFlat = unpackInts(qRaw, scaleBits, n)
                val idx = Array(stages) { m ->
                    IntArray(nblocks) { b -> if (searched) idxFlat[m * nblocks + b] else b % (1 shl seedBits) }
                }
                val q = Array(stages) { m -> IntArray(nblocks) { b -> qFlat[m * nblocks + b] } }
                codes[name] = SeedCode(name, shape, block, seedBits, scaleBits, stages, tensorSeed,
                    idx, q, amax, searched)
            }
            val others = LinkedHashMap<String, Pair<IntArray, FloatArray>>()
            repeat(nOthers) {
                val name = ascii(buf, u8(buf))
                val shape = readShape(buf)
                val nbytes = u32(buf).toInt()
                val vals = FloatArray(nbytes / 2) { halfToFloat(buf.short.toInt() and 0xFFFF) }
                others[name] = shape to vals
            }
            return Sbl1Model(setting, sizes, codes, others, baseSeed, ftSteps, data.size)
        }

        fun packedBytes(count: Int, nbits: Int): Int = if (nbits > 0) (count * nbits + 7) / 8 else 0

        /** Inverse of pack_ints: little-endian bit stream of `nbits`-bit values. */
        fun unpackInts(data: ByteArray, nbits: Int, count: Int): IntArray {
            if (nbits == 0) return IntArray(count)
            require(nbits <= 31)
            val out = IntArray(count)
            val mask = (1L shl nbits) - 1
            var acc = 0L
            var fill = 0
            var pos = 0
            for (i in 0 until count) {
                while (fill < nbits) {
                    acc = acc or ((data[pos].toLong() and 0xFF) shl fill)
                    fill += 8
                    pos++
                }
                out[i] = (acc and mask).toInt()
                acc = acc ushr nbits
                fill -= nbits
            }
            return out
        }

        /** IEEE 754 half -> float (Float.float16ToFloat needs Java 20 / newer Android). */
        fun halfToFloat(h: Int): Float {
            val sign = (h ushr 15) and 1
            val exp = (h ushr 10) and 0x1f
            val mant = h and 0x3ff
            val v = when {
                exp == 0 -> mant * 5.9604644775390625E-8 // 2^-24
                exp == 31 -> if (mant == 0) Double.POSITIVE_INFINITY else Double.NaN
                else -> (1.0 + mant / 1024.0) * Math.pow(2.0, (exp - 15).toDouble())
            }
            return (if (sign == 1) -v else v).toFloat()
        }

        private fun u8(b: ByteBuffer) = b.get().toInt() and 0xFF
        private fun u16(b: ByteBuffer) = b.short.toInt() and 0xFFFF
        private fun u32(b: ByteBuffer) = b.int.toLong() and 0xFFFFFFFFL
        private fun ascii(b: ByteBuffer, n: Int) = String(ByteArray(n).also { b.get(it) }, Charsets.US_ASCII)
        private fun readShape(b: ByteBuffer): IntArray {
            val nd = u8(b)
            return IntArray(nd) { u32(b).toInt() }
        }
    }
}
