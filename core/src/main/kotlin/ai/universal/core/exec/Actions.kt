// Copyright (c) 2026 Joshua Almeida
package ai.universal.core.exec

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** One built-in action, e.g. {"type":"http","url":"https://...","save_as":"page"}. */
data class Action(val type: String, val args: JsonObject) {
    fun str(key: String): String? = (args[key] as? JsonPrimitive)?.contentOrNull
    fun toJson(): JsonObject = JsonObject(args + ("type" to JsonPrimitive(type)))

    companion object {
        val TYPES = setOf("http", "write_file", "append_file", "read_file", "list_files", "prompt",
            "call_seed", "run_js", "nexus", "set", "log", "sleep") + ai.universal.core.game.GameTools.ACTION_TYPES
    }
}

class ActionParseException(message: String) : IllegalArgumentException(message)

object ActionParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** An action script: {"actions":[...]}, a bare [...] list, or a single {"type":...} object. */
    fun parseScript(text: String): List<Action> = parseElement(
        try { json.parseToJsonElement(text) } catch (e: Exception) {
            throw ActionParseException("action script is not valid JSON: ${e.message}")
        })

    fun parseElement(e: JsonElement): List<Action> = when (e) {
        is JsonArray -> e.map { parseAction(it) }
        is JsonObject -> when {
            e["actions"] is JsonArray -> (e["actions"] as JsonArray).map { parseAction(it) }
            e["type"] != null -> listOf(parseAction(e))
            else -> throw ActionParseException("expected {\"actions\": [...]} or an action object")
        }
        else -> throw ActionParseException("expected a JSON object or array of actions")
    }

    fun parseAction(e: JsonElement): Action {
        val o = e as? JsonObject ?: throw ActionParseException("action must be a JSON object")
        val type = (o["type"] as? JsonPrimitive)?.contentOrNull
            ?: throw ActionParseException("action is missing \"type\"")
        if (type !in Action.TYPES) throw ActionParseException("unknown action type '$type'")
        return Action(type, JsonObject(o - "type"))
    }

    private val fence = Regex("```(?:actions|json)?\\s*\\n(.*?)```", RegexOption.DOT_MATCHES_ALL)

    /**
     * Actions written in plain model text (for servers without tool-calling):
     * a ```actions / ```json fenced block, or the whole reply, holding {"actions":[...]}.
     */
    fun extractFromModelText(text: String): List<Action> {
        val candidates = fence.findAll(text).map { it.groupValues[1].trim() }.toMutableList()
        val trimmed = text.trim()
        if (candidates.isEmpty() && trimmed.startsWith("{") && trimmed.contains("\"actions\"")) candidates += trimmed
        val out = mutableListOf<Action>()
        for (c in candidates) {
            val el = runCatching { json.parseToJsonElement(c) }.getOrNull() ?: continue
            if (el is JsonObject && el["actions"] is JsonArray) out += parseElement(el)
        }
        return out
    }

    /** Map an OpenAI-style tool call (name + JSON arguments string) onto an action. */
    fun fromToolCall(name: String, arguments: String): List<Action> {
        val args = if (arguments.isBlank()) JsonObject(emptyMap()) else
            json.parseToJsonElement(arguments) as? JsonObject
                ?: throw ActionParseException("tool arguments must be a JSON object")
        return when (name) {
            "run_actions" -> parseElement(args)
            "http_request" -> listOf(Action("http", args))
            "write_file" -> listOf(Action("write_file", args))
            "read_file" -> listOf(Action("read_file", args))
            "list_files" -> listOf(Action("list_files", args))
            "run_js" -> listOf(Action("run_js", args))
            "call_seed" -> listOf(Action("call_seed", args))
            "nexus_mnist_classify" -> listOf(Action("nexus", JsonObject(args + ("tool" to JsonPrimitive("mnist")))))
            "nexus_ip_recover" -> listOf(Action("nexus", args.withDefaultTool()))
            "double_tap" -> listOf(Action("tap", JsonObject(args + ("count" to JsonPrimitive(2)))))
            in ai.universal.core.game.GameTools.ACTION_TYPES -> listOf(Action(name, args))
            else -> throw ActionParseException("unknown tool '$name'")
        }
    }

    private fun JsonObject.withDefaultTool(): JsonObject {
        val mode = (this["mode"] as? JsonPrimitive)?.contentOrNull ?: "header"
        return JsonObject(this + ("tool" to JsonPrimitive("ip_$mode")))
    }

    /** Tool definitions advertised to OpenAI-compatible models. */
    fun openAiTools(): JsonArray = buildJsonArray {
        fun tool(name: String, description: String, props: JsonObject, required: List<String>) = add(buildJsonObject {
            put("type", "function")
            putJsonObject("function") {
                put("name", name)
                put("description", description)
                putJsonObject("parameters") {
                    put("type", "object")
                    put("properties", props)
                    putJsonArray("required") { required.forEach { add(JsonPrimitive(it)) } }
                }
            }
        })
        fun p(vararg pairs: Pair<String, String>) = buildJsonObject {
            for ((k, t) in pairs) putJsonObject(k) { put("type", t) }
        }
        tool("http_request", "Make an HTTP request. Runs immediately, no approval.",
            p("method" to "string", "url" to "string", "body" to "string", "headers" to "object"), listOf("url"))
        tool("write_file", "Write a text file inside the app's private storage.",
            p("path" to "string", "content" to "string"), listOf("path", "content"))
        tool("read_file", "Read a text file from the app's private storage.", p("path" to "string"), listOf("path"))
        tool("list_files", "List files in a folder of the app's private storage.", p("path" to "string"), listOf())
        tool("run_js", "Run JavaScript (Rhino). `vars` holds script variables; ua.run(jsonAction) runs another action.",
            p("code" to "string"), listOf("code"))
        tool("call_seed", "Run another installed seed by id.", p("seed" to "string"), listOf("seed"))
        tool("nexus_mnist_classify", "Classify a 28x28 handwritten digit with a Nexus AI Sub Nano model (not an LLM).",
            buildJsonObject {
                putJsonObject("pixels") { put("type", "array"); putJsonObject("items") { put("type", "number") } }
                putJsonObject("setting") { put("type", "string") }
            }, listOf("pixels"))
        tool("nexus_ip_recover", "Recover a garbled IPv4 address with a Nexus AI Sub Nano model. mode=header (hex, ?? = erased byte), radio (96 symbols, qpsk) or image (828 pixels, 9x92).",
            buildJsonObject {
                putJsonObject("mode") { put("type", "string") }
                putJsonObject("hex") { put("type", "string") }
                putJsonObject("symbols") { put("type", "array"); putJsonObject("items") { put("type", "number") } }
                putJsonObject("qpsk") { put("type", "boolean") }
                putJsonObject("pixels") { put("type", "array"); putJsonObject("items") { put("type", "number") } }
            }, listOf("mode"))
        tool("run_actions", "Run a list of built-in actions in order: {\"actions\": [{\"type\": ...}, ...]}.",
            buildJsonObject { putJsonObject("actions") { put("type", "array"); putJsonObject("items") { put("type", "object") } } },
            listOf("actions"))
        ai.universal.core.game.GameTools.openAiTools(inLoop = false).forEach { add(it) }
    }

    fun obj(e: JsonElement?): JsonObject? = e as? JsonObject
    fun JsonElement.asObject(): JsonObject = jsonObject
}
