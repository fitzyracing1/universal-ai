// Copyright (c) 2026 Joshua Almeida
package ai.universal.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Reference outputs produced by tools/golden/make_golden.py from the Python repo. */
object Golden {
    val root: JsonObject by lazy {
        val text = Golden::class.java.getResourceAsStream("/golden.json")!!.use { it.readBytes().decodeToString() }
        Json.parseToJsonElement(text).jsonObject
    }

    fun floats(e: JsonElement?): FloatArray {
        val out = ArrayList<Float>()
        fun walk(x: JsonElement) { if (x is JsonArray) x.forEach { walk(it) } else out += x.jsonPrimitive.double.toFloat() }
        walk(e!!)
        return out.toFloatArray()
    }

    fun rows(e: JsonElement?): List<FloatArray> = e!!.jsonArray.map { floats(it) }
    fun ints(e: JsonElement?): IntArray = floats(e).map { it.toInt() }.toIntArray()
}
