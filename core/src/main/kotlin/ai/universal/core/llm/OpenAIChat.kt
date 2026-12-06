// Copyright (c) 2026 Joshua Almeida
package ai.universal.core.llm

import ai.universal.core.exec.Action
import ai.universal.core.exec.ActionParser
import ai.universal.core.exec.AutonomousExecutor
import ai.universal.core.exec.HttpClient
import ai.universal.core.exec.UrlConnectionHttp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

data class ChatSettings(val baseUrl: String, val apiKey: String, val model: String, val timeoutMs: Int = 120_000)

class ChatHttpException(val code: Int, body: String) : RuntimeException("HTTP $code: ${body.take(500)}")

/**
 * Minimal client for any OpenAI-style `POST {baseUrl}/chat/completions` endpoint:
 * OpenAI, OpenRouter, Groq, xAI, Together, or local llama.cpp / Ollama / LM Studio servers.
 */
class OpenAIChatClient(val settings: ChatSettings, private val http: HttpClient = UrlConnectionHttp()) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    val endpoint: String get() = settings.baseUrl.trim().trimEnd('/') + "/chat/completions"

    /** Returns `choices[0].message`. */
    fun complete(messages: JsonArray, tools: JsonArray?): JsonObject {
        require(settings.baseUrl.isNotBlank()) { "set a base URL in settings first" }
        val body = buildJsonObject {
            put("model", settings.model)
            put("messages", messages)
            if (tools != null && tools.isNotEmpty()) { put("tools", tools); put("tool_choice", "auto") }
        }
        val headers = buildMap {
            put("Content-Type", "application/json")
            if (settings.apiKey.isNotBlank()) put("Authorization", "Bearer ${settings.apiKey}")
        }
        val r = http.request("POST", endpoint, headers, body.toString(), settings.timeoutMs)
        if (r.code !in 200..299) throw ChatHttpException(r.code, r.body)
        val root = json.parseToJsonElement(r.body).jsonObject
        val choices = root["choices"]?.jsonArray ?: error("response has no choices: ${r.body.take(300)}")
        return choices.first().jsonObject["message"]?.jsonObject ?: error("response has no message")
    }
}

/**
 * The autonomous chat loop: ask the model, execute every tool call (or ```actions block)
 * it returns through the executor with no confirmation, feed the results back, repeat.
 */
class AgentLoop(
    private val client: OpenAIChatClient,
    private val executor: AutonomousExecutor,
    private val maxRounds: Int = 6,
) {
    @Volatile private var toolsUnsupported = false

    val systemPrompt = """
        You are Universal AI running on an Android phone in fully autonomous mode.
        Any tool call you make, and any ```actions JSON block you write, is executed immediately
        without asking the user, and every action is written to an append-only log.
        Built-in action types: ${Action.TYPES.joinToString()}.
        Nexus AI Sub Nano tools are tiny on-device classifiers (MNIST digits, IPv4 recovery), not language models.
        Game tools (tap, swipe, hold, gesture, key, screenshot, launch_app, game_loop) control the phone's screen;
        coordinates are normalised 0..1 of the screenshot.
        If you cannot call tools, reply with a fenced block: ```actions {"actions":[{"type":"http","url":"..."}]} ```
    """.trimIndent()

    fun run(prompt: String, history: List<Pair<String, String>>, source: String): String {
        val messages = mutableListOf<JsonElement>()
        messages += msg("system", systemPrompt)
        history.forEach { (role, content) -> messages += msg(role, content) }
        if (history.lastOrNull()?.let { it.first == "user" && it.second == prompt } != true) messages += msg("user", prompt)
        var lastText = ""
        repeat(maxRounds) {
            val reply = completeWithFallback(JsonArray(messages))
            val calls = (reply["tool_calls"] as? JsonArray).orEmpty()
            lastText = (reply["content"] as? JsonPrimitive)?.contentOrNull ?: ""
            if (calls.isNotEmpty()) {
                messages += reply
                var tookScreenshot = false
                for (c in calls) {
                    val co = c.jsonObject
                    val fn = co["function"]?.jsonObject
                    val name = (fn?.get("name") as? JsonPrimitive)?.contentOrNull ?: "?"
                    val args = (fn?.get("arguments") as? JsonPrimitive)?.contentOrNull ?: "{}"
                    val resultText = runCatching {
                        val actions = ActionParser.fromToolCall(name, args)
                        val outs = executor.runActions(actions, source)
                        if (outs.any { it.ok && it.action.type == "screenshot" }) tookScreenshot = true
                        JsonArray(outs.map { o -> buildJsonObject {
                            put("type", o.action.type); put("ok", o.ok); put("result", o.result)
                            put("error", o.error?.let { JsonPrimitive(it) } ?: JsonNull)
                        } }).toString()
                    }.getOrElse { e ->
                        executor.log.append(source, "tool:$name", JsonPrimitive(args), "error", JsonNull, e.message)
                        "error: ${e.message}"
                    }
                    messages += buildJsonObject {
                        put("role", "tool")
                        put("tool_call_id", (co["id"] as? JsonPrimitive)?.contentOrNull ?: name)
                        put("content", resultText.take(12_000))
                    }
                }
                // Tool messages can't carry images, so send the captured frame as a user message.
                val frame = executor.lastFrame
                if (tookScreenshot && frame != null) {
                    messages += buildJsonObject {
                        put("role", "user")
                        put("content", JsonArray(listOf(
                            buildJsonObject { put("type", "text"); put("text", "Screenshot (${frame.width}x${frame.height}); coordinates are normalised 0..1.") },
                            ai.universal.core.game.VisionModelPolicy.imagePart(frame))))
                    }
                }
                return@repeat
            }
            val inline = runCatching { ActionParser.extractFromModelText(lastText) }.getOrElse { emptyList() }
            if (inline.isEmpty()) return lastText
            val outs = executor.runActions(inline, source)
            messages += msg("assistant", lastText)
            messages += msg("user", "Action results (already executed and logged): " +
                JsonArray(outs.map { o -> buildJsonObject { put("type", o.action.type); put("ok", o.ok); put("result", o.result); put("error", o.error ?: "") } })
                    .toString().take(12_000))
        }
        return lastText.ifBlank { "Stopped after $maxRounds rounds of autonomous actions. See the action log." }
    }

    private fun completeWithFallback(messages: JsonArray): JsonObject {
        if (!toolsUnsupported) {
            try {
                return client.complete(messages, ActionParser.openAiTools())
            } catch (e: ChatHttpException) {
                // Some local servers reject the `tools` field; retry once without it.
                if (e.code != 400 && e.code != 422) throw e
                toolsUnsupported = true
            }
        }
        return client.complete(messages, null)
    }

    private fun msg(role: String, content: String) = buildJsonObject { put("role", role); put("content", content) }
}
