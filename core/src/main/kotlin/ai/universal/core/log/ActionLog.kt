// Copyright (c) 2026 Joshua Almeida
package ai.universal.core.log

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.long
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.time.Instant

/** One line of the action log. */
data class ActionLogEntry(
    val seq: Long,
    val time: String,          // ISO-8601 UTC, e.g. 2026-12-06T05:31:00.123Z
    val epochMs: Long,
    val source: String,        // "seed:<id>", "model:<adapter>", "app"
    val action: String,        // what ran, e.g. "http", "write_file", "tool:run_js"
    val inputs: JsonElement,
    val status: String,        // "ok" | "error" | "halted"
    val result: JsonElement,
    val error: String?,
    val durationMs: Long,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("seq", seq)
        put("time", time)
        put("epoch_ms", epochMs)
        put("source", source)
        put("action", action)
        put("inputs", inputs)
        put("status", status)
        put("result", result)
        put("error", error?.let { JsonPrimitive(it) } ?: JsonNull)
        put("duration_ms", durationMs)
    }

    companion object {
        fun fromJson(o: JsonObject) = ActionLogEntry(
            seq = o["seq"]!!.jsonPrimitive.long,
            time = o["time"]!!.jsonPrimitive.content,
            epochMs = o["epoch_ms"]!!.jsonPrimitive.long,
            source = o["source"]!!.jsonPrimitive.content,
            action = o["action"]!!.jsonPrimitive.content,
            inputs = o["inputs"] ?: JsonNull,
            status = o["status"]!!.jsonPrimitive.content,
            result = o["result"] ?: JsonNull,
            error = (o["error"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content,
            durationMs = o["duration_ms"]!!.jsonPrimitive.long,
        )
    }
}

/**
 * Append-only, timestamped JSONL log of every autonomous action.
 *
 * The file is only ever opened in append mode; there is no API to edit, truncate or
 * delete lines. Large inputs/results are clipped to [maxFieldChars] so one big HTTP
 * body can't fill the phone.
 */
class ActionLog(val file: File, private val clock: () -> Long = System::currentTimeMillis,
                private val maxFieldChars: Int = 8_000) {
    private var seq: Long

    init {
        file.parentFile?.mkdirs()
        seq = if (file.isFile) file.useLines { lines -> lines.count { it.isNotBlank() }.toLong() } else 0L
    }

    @Synchronized
    fun append(source: String, action: String, inputs: JsonElement, status: String,
               result: JsonElement = JsonNull, error: String? = null, durationMs: Long = 0): ActionLogEntry {
        val now = clock()
        val entry = ActionLogEntry(++seq, Instant.ofEpochMilli(now).toString(), now, source, action,
            clip(inputs), status, clip(result), error?.take(maxFieldChars), durationMs)
        FileOutputStream(file, true).use { out ->
            out.write((json.encodeToString(JsonObject.serializer(), entry.toJson()) + "\n").toByteArray())
            out.fd.sync()
        }
        return entry
    }

    /** Time an action, log it (ok or error), and rethrow failures after logging. */
    fun <T> record(source: String, action: String, inputs: JsonElement, resultToJson: (T) -> JsonElement,
                   block: () -> T): T {
        val start = System.nanoTime()
        try {
            val r = block()
            append(source, action, inputs, "ok", resultToJson(r), null, (System.nanoTime() - start) / 1_000_000)
            return r
        } catch (t: Throwable) {
            append(source, action, inputs, "error", JsonNull, "${t::class.java.simpleName}: ${t.message}",
                (System.nanoTime() - start) / 1_000_000)
            throw t
        }
    }

    fun readAll(): List<ActionLogEntry> = if (!file.isFile) emptyList() else
        file.readLines().filter { it.isNotBlank() }.mapNotNull {
            runCatching { ActionLogEntry.fromJson(json.parseToJsonElement(it).jsonObject) }.getOrNull()
        }

    fun tail(n: Int): List<ActionLogEntry> = readAll().takeLast(n)

    /** Copy the raw JSONL to [out] (used for export / share). */
    fun exportTo(out: OutputStream) {
        if (file.isFile) file.inputStream().use { it.copyTo(out) }
    }

    private fun clip(e: JsonElement): JsonElement {
        val s = json.encodeToString(JsonElement.serializer(), e)
        return if (s.length <= maxFieldChars) e else buildJsonObject {
            put("truncated", true)
            put("original_chars", s.length)
            put("preview", s.take(maxFieldChars))
        }
    }

    companion object {
        val json = Json { encodeDefaults = true }
    }
}
