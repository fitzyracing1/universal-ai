// Copyright (c) 2026 Joshua Almeida
package ai.universal.core

import ai.universal.core.nexus.HeaderRecovery
import ai.universal.core.nexus.ImageRecovery
import ai.universal.core.nexus.MnistClassifier
import ai.universal.core.nexus.RadioRecovery
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class NexusModelsTest {
    private fun close(msg: String, exp: FloatArray, act: FloatArray, tol: Float = 2e-3f) {
        assertEquals(msg, exp.size, act.size)
        for (i in exp.indices) assertEquals("$msg[$i]", exp[i], act[i], tol * maxOf(1f, kotlin.math.abs(exp[i])))
    }

    @Test fun mnistLogitsMatchPython() {
        val models = Golden.root["mnist"]!!.jsonObject["models"]!!.jsonObject
        val x = FloatArray(784) { ((it * 37) % 256).toFloat() }
        for ((setting, m) in models) {
            val r = MnistClassifier.load(setting).classify(x)
            close("mnist $setting logits", Golden.floats(m.jsonObject["logits"]), r.logits)
            assertEquals(m.jsonObject["pred"]!!.jsonPrimitive.int, r.digit)
        }
    }

    @Test fun headerModelMatchesPython() {
        val g = Golden.root["ip"]!!.jsonObject["header"]!!.jsonObject
        val hr = HeaderRecovery.load()
        val recv = Golden.rows(g["recv"]); val erased = Golden.rows(g["erased"])
        val xs = Golden.rows(g["X"]); val lgs = Golden.rows(g["logits"]); val preds = Golden.rows(g["pred"])
        for (i in xs.indices) {
            val r = recv[i].map { it.toInt() }.toIntArray()
            val e = BooleanArray(20) { erased[i][it] > 0.5f }
            assertArrayEquals("features $i", xs[i], hr.features(r, e), 0f)
            close("header logits $i", lgs[i], hr.logits(xs[i]))
            val reading = hr.recover(r, e)
            val p = preds[i].map { it.toInt() }
            assertEquals("${p[0]}.${p[1]}.${p[2]}.${p[3]}", reading.ips[0])
            assertEquals("${p[4]}.${p[5]}.${p[6]}.${p[7]}", reading.ips[1])
        }
    }

    @Test fun radioModelMatchesPython() {
        val g = Golden.root["ip"]!!.jsonObject["radio"]!!.jsonObject
        val rr = RadioRecovery.load()
        val xs = Golden.rows(g["X"]); val lgs = Golden.rows(g["logits"]); val preds = Golden.rows(g["pred"])
        for (i in xs.indices) {
            close("radio logits $i", lgs[i], rr.logits(xs[i]))
            val reading = rr.recover(xs[i].copyOf(96), xs[i][96] > 0.5f)
            assertEquals(preds[i].joinToString(".") { it.toInt().toString() }, reading.ips[0])
        }
    }

    @Test fun imageModelMatchesPython() {
        val g = Golden.root["ip"]!!.jsonObject["image"]!!.jsonObject
        val ir = ImageRecovery.load()
        val imgs = Golden.rows(g["img"]); val xs = Golden.rows(g["X"]); val lgs = Golden.rows(g["logits"])
        val preds = Golden.rows(g["pred"])
        for (i in imgs.indices) {
            val ps = ir.patches(imgs[i])
            for (c in 0 until 12) {
                assertArrayEquals("patch $i/$c", xs[i * 12 + c], ps[c], 0f)
                close("image logits $i/$c", lgs[i * 12 + c], ir.logits(ps[c]))
            }
            assertEquals(preds[i].joinToString(".") { it.toInt().toString() }, ir.recover(imgs[i]).ips[0])
        }
    }

    @Test fun rendererMatchesPython() {
        val expected = Golden.floats(Golden.root["render_192_168_1_20"])
        assertArrayEquals(expected, ImageRecovery.render(intArrayOf(192, 168, 1, 20)), 0f)
    }

    @Test fun headerFrontEndFillsOneErasedByte() {
        val h = HeaderRecovery.buildHeader(intArrayOf(192, 168, 1, 20), intArrayOf(10, 0, 0, 5))
        assertEquals(0, HeaderRecovery.syndrome(h))
        val hex = h.mapIndexed { i, b -> if (i == 14) "??" else "%02x".format(b) }.joinToString(" ")
        val r = HeaderRecovery.load().recoverHex(hex)
        assertEquals("192.168.1.20", r.frontEndOnly[0])
        assertEquals("192.168.1.20", r.ips[0])
        assertEquals("10.0.0.5", r.ips[1])
    }
}
