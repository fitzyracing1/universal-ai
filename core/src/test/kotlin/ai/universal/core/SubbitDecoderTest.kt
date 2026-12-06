// Copyright (c) 2026 Joshua Almeida
package ai.universal.core

import ai.universal.core.nexus.NexusSubNano
import ai.universal.core.subbit.Codebook
import ai.universal.core.subbit.Pcg64
import ai.universal.core.subbit.Sbl1Model
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SubbitDecoderTest {
    @Test fun pcg64RawOutputMatchesNumpy() {
        val g = Pcg64.fromEntropy(longArrayOf(1, 2, 3))
        val expected = Golden.root["pcg64_u64_123"]!!.jsonArray.map { java.lang.Long.parseUnsignedLong(it.jsonPrimitive.content) }
        val actual = expected.map { g.nextLong() }
        assertEquals(expected, actual)
    }

    @Test fun codebookNormalsAreBitExact() {
        for (c in Golden.root["codebooks"]!!.jsonArray) {
            val o = c.jsonObject
            val seed = o["seed"]!!.jsonPrimitive.long
            val block = o["block"]!!.jsonPrimitive.long.toInt()
            val cb = Codebook.get(seed, o["stage"]!!.jsonPrimitive.long.toInt(), block, 12)
            val first = Golden.floats(o["first"])
            val last = Golden.floats(o["last"])
            for (i in first.indices) assertEquals("seed $seed first[$i]", first[i].toRawBits(), cb[i].toRawBits())
            for (i in last.indices) assertEquals("seed $seed last[$i]", last[i].toRawBits(), cb[cb.size - last.size + i].toRawBits())
            val sum = cb.sumOf { it.toDouble() }
            assertEquals("seed $seed sum", o["sum"]!!.jsonPrimitive.double, sum, 1e-6)
        }
    }

    @Test fun unpackIntsRoundTrip() {
        // 3 values of 12 bits: 0xABC, 0x123, 0xFFF packed little-endian.
        val bytes = byteArrayOf(0xBC.toByte(), 0x3A.toByte(), 0x12, 0xFF.toByte(), 0xFF.toByte())
        val v = Sbl1Model.unpackInts(bytes, 12, 3)
        assertEquals(listOf(0xABC, 0x123, 0xFFF), v.toList())
    }

    @Test fun halfFloats() {
        assertEquals(1.0f, Sbl1Model.halfToFloat(0x3C00))
        assertEquals(-2.0f, Sbl1Model.halfToFloat(0xC000))
        assertEquals(0.0f, Sbl1Model.halfToFloat(0x0000))
        assertEquals(5.9604645E-8f, Sbl1Model.halfToFloat(0x0001))
    }

    @Test fun decodedMnistTensorsMatchPython() {
        val models = Golden.root["mnist"]!!.jsonObject["models"]!!.jsonObject
        for ((setting, m) in models) {
            val model = NexusSubNano.load(setting)
            for ((name, t) in m.jsonObject["tensors"]!!.jsonObject) {
                val w = model.params.getValue(name)
                val first = Golden.floats(t.jsonObject["first"])
                for (i in first.indices) assertEquals("$setting $name[$i]", first[i].toRawBits(), w[i].toRawBits())
                val sum = w.sumOf { it.toDouble() }
                assertEquals("$setting $name sum", t.jsonObject["sum"]!!.jsonPrimitive.double, sum, 1e-4)
            }
        }
    }

    @Test fun storageAccountingMatchesManifest() {
        // Values from nexus_ai_sub_nano/models/manifest.json
        val expected = mapOf("0.53" to 124256L, "0.28" to 65568L, "0.09" to 21552L)
        for ((s, bits) in expected) {
            val m = NexusSubNano.load(s)
            assertEquals(235146L, m.paramCount)
            assertEquals(bits, m.storedBits)
        }
        assertTrue(abs(NexusSubNano.load("0.53").bitsPerWeight - 0.52842) < 1e-4)
    }
}
