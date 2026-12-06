// Copyright (c) 2026 Joshua Almeida
package ai.universal.core.nexus

import ai.universal.core.subbit.Sbl1Model
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Pure-Kotlin runtime for the Nexus AI Sub Nano models
 * (https://github.com/fitzyracing1/nexus-ai-sub-nano). These are tiny seed-coded
 * MLPs, not language models: three MNIST digit classifiers and three IPv4 recovery
 * models (header / radio / image). Weights are rebuilt from seeds at load time.
 */
object NexusSubNano {
    val MNIST_SETTINGS = listOf("0.53", "0.28", "0.09")
    val IP_MODES = listOf("header", "radio", "image")

    private val cache = HashMap<String, Sbl1Model>()

    /** Load a bundled model by name ("0.53", "0.28", "0.09", "header", "radio", "image"). */
    @Synchronized
    fun load(name: String): Sbl1Model = cache.getOrPut(name) {
        require(name in MNIST_SETTINGS || name in IP_MODES) { "unknown Nexus Sub Nano model '$name'" }
        val stream = NexusSubNano::class.java.getResourceAsStream("/nexus/$name.sbl1")
            ?: error("bundled model $name.sbl1 missing")
        Sbl1Model.parse(stream.use { it.readBytes() })
    }

    fun loadBytes(bytes: ByteArray): Sbl1Model = Sbl1Model.parse(bytes)
}

data class DigitResult(val digit: Int, val probabilities: FloatArray, val logits: FloatArray)

/** MNIST digit classifier: 784 pixels (28x28, row-major, 0..255 or 0..1) -> digit 0..9. */
class MnistClassifier(val model: Sbl1Model) {
    fun classify(pixels: FloatArray): DigitResult {
        require(pixels.size == 784) { "expected 784 pixels, got ${pixels.size}" }
        val scale = if (pixels.any { it > 1.5f }) 1f / 255f else 1f
        val x = FloatArray(784) { pixels[it] * scale }
        val lg = model.mlp(x)
        val m = lg.max()
        val e = DoubleArray(lg.size) { exp((lg[it] - m).toDouble()) }
        val s = e.sum()
        val p = FloatArray(lg.size) { (e[it] / s).toFloat() }
        return DigitResult(argmax(lg), p, lg)
    }

    companion object {
        fun load(setting: String = "0.53") = MnistClassifier(NexusSubNano.load(setting))
    }
}

data class IpReading(val ips: List<String>, val frontEndOnly: List<String>, val baseline: List<String>,
                     val logits: FloatArray)

internal fun argmax(a: FloatArray): Int {
    var best = 0
    for (i in 1 until a.size) if (a[i] > a[best]) best = i
    return best
}

internal fun argmax(a: DoubleArray): Int {
    var best = 0
    for (i in 1 until a.size) if (a[i] > a[best]) best = i
    return best
}

fun ipString(octets: IntArray, from: Int = 0): String =
    (from until from + 4).joinToString(".") { octets[it].toString() }

/** bits (logit > 0) MSB first -> octets. */
internal fun bitsToOctets(logits: FloatArray): IntArray = IntArray(logits.size / 8) { o ->
    var v = 0
    for (k in 0 until 8) v = (v shl 1) or (if (logits[o * 8 + k] > 0f) 1 else 0)
    v
}

/** Mode 1: corrupted 20-byte IPv4 header -> source and destination IPs. */
class HeaderRecovery(val model: Sbl1Model) {
    /** Model input (196): 160 bits as +-1 (erased bytes 0), 20 erased flags, 16 syndrome bits as +-1. */
    fun features(recv: IntArray, erased: BooleanArray): FloatArray {
        require(recv.size == 20 && erased.size == 20) { "header needs 20 bytes" }
        val x = FloatArray(196)
        for (byte in 0 until 20) for (k in 0 until 8) {
            val bit = (recv[byte] ushr (7 - k)) and 1
            x[byte * 8 + k] = if (erased[byte]) 0f else (bit * 2 - 1).toFloat()
        }
        for (byte in 0 until 20) x[160 + byte] = if (erased[byte]) 1f else 0f
        val s = syndrome(recv)
        for (k in 0 until 16) x[180 + k] = (((s ushr (15 - k)) and 1) * 2 - 1).toFloat()
        return x
    }

    /** Fixed front-end (header.skip): read IP bits, fill one erased byte from the syndrome. */
    fun skip(x: FloatArray): FloatArray {
        val out = FloatArray(64) { GAIN * x[96 + it] }
        var maskSum = 0f
        for (i in 0 until 20) maskSum += x[160 + i]
        val one = if (maskSum == 1f) 1f else 0f
        for (pos in 12 until 20) {
            val half = if (pos % 2 == 0) 180 else 188
            val lo = (pos - 12) * 8
            val w = x[160 + pos] * one
            for (k in 0 until 8) out[lo + k] += GAIN * w * x[half + k]
        }
        return out
    }

    fun logits(x: FloatArray): FloatArray {
        val m = model.mlp(x)
        val s = skip(x)
        return FloatArray(64) { m[it] + s[it] }
    }

    fun recover(recv: IntArray, erased: BooleanArray): IpReading {
        val x = features(recv, erased)
        val lg = logits(x)
        val o = bitsToOctets(lg)
        val fe = bitsToOctets(skip(x))
        val raw = IntArray(8) { recv[12 + it] }
        return IpReading(listOf(ipString(o, 0), ipString(o, 4)), listOf(ipString(fe, 0), ipString(fe, 4)),
            listOf(ipString(raw, 0), ipString(raw, 4)), lg)
    }

    /** Parse hex like "45 00 00 3c ..." where "??" marks an erased byte. */
    fun recoverHex(hex: String): IpReading {
        val tokens = hex.replace(Regex("[^0-9a-fA-F?]"), "").chunked(2)
        require(tokens.size == 20) { "header hex must have 20 bytes (use ?? for an erased byte)" }
        val erased = BooleanArray(20) { tokens[it] == "??" }
        val recv = IntArray(20) { if (erased[it]) 0 else tokens[it].toInt(16) }
        return recover(recv, erased)
    }

    companion object {
        const val GAIN = 4.0f
        fun load() = HeaderRecovery(NexusSubNano.load("header"))

        fun syndrome(h: IntArray): Int {
            var s = 0L
            for (i in 0 until 10) s += ((h[2 * i] and 0xFF) shl 8 or (h[2 * i + 1] and 0xFF)).toLong()
            s = (s and 0xFFFF) + (s ushr 16)
            s = (s and 0xFFFF) + (s ushr 16)
            return (s.inv() and 0xFFFF).toInt()
        }

        /** A valid synthetic IPv4 header (no options) for the given IPs. */
        fun buildHeader(src: IntArray, dst: IntArray, ident: Int = 0x1c46, total: Int = 60): IntArray {
            val h = IntArray(20)
            h[0] = 0x45; h[2] = total ushr 8; h[3] = total and 0xFF
            h[4] = ident ushr 8 and 0xFF; h[5] = ident and 0xFF; h[6] = 0x40; h[8] = 64; h[9] = 6
            for (i in 0 until 4) { h[12 + i] = src[i]; h[16 + i] = dst[i] }
            val c = syndrome(h)
            h[10] = c ushr 8; h[11] = c and 0xFF
            return h
        }
    }
}

/** Mode 2: 96 received soft values (3x repetition of 32 bits, BPSK or QPSK) -> IP. */
class RadioRecovery(val model: Sbl1Model) {
    fun features(y: FloatArray, qpsk: Boolean): FloatArray {
        require(y.size == 96) { "radio needs 96 received values" }
        return FloatArray(97) { if (it < 96) y[it] else if (qpsk) 1f else 0f }
    }

    /** Fixed front-end (radio.skip): impulse blanking, then soft combining of the 3 copies. */
    fun skip(x: FloatArray): FloatArray {
        val pad = WINDOW / 2
        val z = FloatArray(96)
        for (i in 0 until 96) {
            var e = 0.0
            for (j in i - pad..i + pad) {
                val v = x[j.coerceIn(0, 95)].toDouble()
                e += v * v
            }
            z[i] = if ((e / WINDOW).toFloat() <= THRESHOLD) x[i] else 0f
        }
        return FloatArray(32) { GAIN * (z[it] + z[32 + it] + z[64 + it]) }
    }

    fun logits(x: FloatArray): FloatArray {
        val m = model.mlp(x)
        val s = skip(x)
        return FloatArray(32) { m[it] + s[it] }
    }

    fun recover(y: FloatArray, qpsk: Boolean): IpReading {
        val x = features(y, qpsk)
        val lg = logits(x)
        val hard = FloatArray(32) { b ->
            val votes = (0 until 3).count { y[it * 32 + b] > 0f }
            if (votes * 2 > 3) 1f else -1f
        }
        return IpReading(listOf(ipString(bitsToOctets(lg))), listOf(ipString(bitsToOctets(skip(x)))),
            listOf(ipString(bitsToOctets(hard))), lg)
    }

    companion object {
        const val GAIN = 1.5f
        const val WINDOW = 9
        const val THRESHOLD = 4.5f
        fun load() = RadioRecovery(NexusSubNano.load("radio"))

        /** Simulated BPSK link with AWGN and an optional tone jammer (demo only; no real radio). */
        fun simulate(ip: IntArray, snrDb: Double, toneAmp: Double, rng: java.util.Random): FloatArray {
            val sigma = Math.pow(10.0, -snrDb / 20.0)
            val f = 0.03 + rng.nextDouble() * 0.42
            val phi = rng.nextDouble() * 2 * Math.PI
            return FloatArray(96) { k ->
                val bit = (ip[(k % 32) / 8] ushr (7 - (k % 8))) and 1
                (2.0 * bit - 1 + sigma * rng.nextGaussian() + toneAmp * Math.cos(2 * Math.PI * f * k + phi)).toFloat()
            }
        }
    }
}

/** Mode 3: a 9x92 image of zero-padded IP text ("192.168.001.020") -> IP. */
class ImageRecovery(val model: Sbl1Model) {
    /** (9*92) image -> 12 patches of 72 values (one per digit cell). */
    fun patches(img: FloatArray): List<FloatArray> {
        require(img.size == H * W) { "image must be ${H}x$W = ${H * W} values" }
        return DIGIT_CELLS.map { c ->
            FloatArray(H * PATCH_W) { i -> img[(i / PATCH_W) * W + CELL * c + (i % PATCH_W)] }
        }
    }

    /** Fixed front-end (image.skip): normalised correlation with the 10 clean digit templates. */
    fun skip(patch: FloatArray): FloatArray {
        val p = centredUnit(inner(patch), 1e-6)
        return FloatArray(10) { d ->
            var s = 0.0
            for (k in 0 until 35) s += p[k] * TEMPLATES[d][k]
            (GAIN * s).toFloat()
        }
    }

    fun logits(patch: FloatArray): FloatArray {
        val m = model.mlp(patch)
        val s = skip(patch)
        return FloatArray(10) { m[it] + s[it] }
    }

    fun recover(img: FloatArray): IpReading {
        val ps = patches(img)
        val lgs = ps.map { logits(it) }
        val octets = decode(lgs)
        val fe = decode(ps.map { skip(it) })
        val digitsBase = ps.map { argmax(skip(it)) }
        val base = (0 until 4).joinToString(".") { o ->
            (digitsBase[3 * o] * 100 + digitsBase[3 * o + 1] * 10 + digitsBase[3 * o + 2]).toString()
        }
        val flat = FloatArray(120).also { a -> lgs.forEachIndexed { i, l -> l.copyInto(a, i * 10) } }
        return IpReading(listOf(ipString(octets)), listOf(ipString(fe)), listOf(base), flat)
    }

    companion object {
        const val H = 9
        const val W = 92
        const val CELL = 6
        const val PATCH_W = 8
        const val GAIN = 8.0
        val DIGIT_CELLS = intArrayOf(0, 1, 2, 4, 5, 6, 8, 9, 10, 12, 13, 14)
        fun load() = ImageRecovery(NexusSubNano.load("image"))

        private val FONT = mapOf(
            '0' to listOf(".###.", "#...#", "#..##", "#.#.#", "##..#", "#...#", ".###."),
            '1' to listOf("..#..", ".##..", "..#..", "..#..", "..#..", "..#..", ".###."),
            '2' to listOf(".###.", "#...#", "....#", "...#.", "..#..", ".#...", "#####"),
            '3' to listOf("#####", "...#.", "..#..", "...#.", "....#", "#...#", ".###."),
            '4' to listOf("...#.", "..##.", ".#.#.", "#..#.", "#####", "...#.", "...#."),
            '5' to listOf("#####", "#....", "####.", "....#", "....#", "#...#", ".###."),
            '6' to listOf("..##.", ".#...", "#....", "####.", "#...#", "#...#", ".###."),
            '7' to listOf("#####", "....#", "...#.", "..#..", ".#...", ".#...", ".#..."),
            '8' to listOf(".###.", "#...#", "#...#", ".###.", "#...#", "#...#", ".###."),
            '9' to listOf(".###.", "#...#", "#...#", ".####", "....#", "...#.", ".##.."),
            '.' to listOf(".....", ".....", ".....", ".....", ".....", ".....", "..#.."),
        )

        private fun glyph(ch: Char): FloatArray {
            val rows = FONT.getValue(ch)
            return FloatArray(35) { if (rows[it / 5][it % 5] == '#') 1f else 0f }
        }

        private val TEMPLATES: Array<DoubleArray> = Array(10) { d -> centredUnit(glyph('0' + d), 0.0) }

        private fun inner(patch: FloatArray) = FloatArray(35) { k -> patch[(1 + k / 5) * PATCH_W + 1 + k % 5] }

        private fun centredUnit(v: FloatArray, eps: Double): DoubleArray {
            val mean = v.sumOf { it.toDouble() } / v.size
            val c = DoubleArray(v.size) { v[it] - mean }
            val n = sqrt(c.sumOf { it * it }) + eps
            return DoubleArray(v.size) { c[it] / n }
        }

        /** Octet read-out: the value 0..255 whose 3 digits have the best summed log-probability. */
        fun decode(logits: List<FloatArray>): IntArray {
            require(logits.size == 12)
            val lp = logits.map { l ->
                val m = l.max().toDouble()
                val s = ln(l.sumOf { exp(it - m) })
                DoubleArray(10) { l[it] - m - s }
            }
            return IntArray(4) { o ->
                val score = DoubleArray(256) { v ->
                    lp[3 * o][v / 100] + lp[3 * o + 1][(v / 10) % 10] + lp[3 * o + 2][v % 10]
                }
                argmax(score)
            }
        }

        /** Clean render of an IP, same pixels as nexus_ai_sub_nano.ip.image.render. */
        fun render(ip: IntArray): FloatArray {
            val text = ip.joinToString(".") { it.toString().padStart(3, '0') }
            val img = FloatArray(H * W)
            text.forEachIndexed { c, ch ->
                val g = glyph(ch)
                val x0 = 1 + CELL * c
                for (r in 0 until 7) for (k in 0 until 5) img[(1 + r) * W + x0 + k] = g[r * 5 + k]
            }
            return img
        }

        /** Demo degradation: contrast, box blur-ish smoothing and Gaussian noise (not the training simulator). */
        fun degrade(img: FloatArray, noise: Double, rng: java.util.Random): FloatArray {
            val out = FloatArray(img.size)
            for (y in 0 until H) for (x in 0 until W) {
                var s = 0.0
                var n = 0
                for (dx in -1..1) {
                    val xx = (x + dx).coerceIn(0, W - 1)
                    s += img[y * W + xx] * (if (dx == 0) 0.6 else 0.2); n++
                }
                out[y * W + x] = (0.85 * s + 0.05 + noise * rng.nextGaussian()).toFloat()
            }
            return out
        }
    }
}
