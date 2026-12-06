// Copyright (c) 2026 Joshua Almeida
package ai.universal.core.game

import ai.universal.core.exec.Action
import ai.universal.core.exec.ActionParser
import ai.universal.core.llm.OpenAIChatClient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

data class GameObservation(val step: Int, val frame: Frame, val screenText: String?, val recent: List<String>,
                           val goal: String)

data class GameDecision(val actions: List<Action>, val done: Boolean = false, val note: String? = null)

/** Decides what to do from one frame. */
interface GamePolicy {
    val id: String
    fun decide(obs: GameObservation): GameDecision
}

/** The game tools offered to a model inside game_loop (plus game_done). */
object GameTools {
    val ACTION_TYPES = setOf("screenshot", "tap", "swipe", "hold", "gesture", "key", "wait_frames", "launch_app", "game_loop")

    /** Tool definitions in OpenAI format. [inLoop] = the subset a model uses while playing. */
    fun openAiTools(inLoop: Boolean): JsonArray = buildJsonArray {
        fun tool(name: String, description: String, props: JsonObject, required: List<String>) = add(buildJsonObject {
            put("type", "function")
            putJsonObject("function") {
                put("name", name); put("description", description)
                putJsonObject("parameters") {
                    put("type", "object"); put("properties", props)
                    putJsonArray("required") { required.forEach { add(JsonPrimitive(it)) } }
                }
            }
        })
        fun num(vararg names: String) = names.associateWith { buildJsonObject { put("type", "number") } }
        val xy = num("x", "y")
        tool("tap", "Tap the screen at x,y (normalised 0..1 of the screenshot). count=2 for a double tap.",
            JsonObject(xy + num("count", "duration_ms")), listOf("x", "y"))
        tool("swipe", "Swipe or drag from x1,y1 to x2,y2 (normalised 0..1) over duration_ms.",
            JsonObject(num("x1", "y1", "x2", "y2", "duration_ms")), listOf("x1", "y1", "x2", "y2"))
        tool("hold", "Press and hold at x,y (normalised 0..1) for duration_ms.",
            JsonObject(xy + num("duration_ms")), listOf("x", "y"))
        tool("gesture", "Multi-finger / multi-step gesture. strokes: [{points:[[x,y],...], start_ms, duration_ms}], normalised coordinates.",
            buildJsonObject { putJsonObject("strokes") { put("type", "array"); putJsonObject("items") { put("type", "object") } } },
            listOf("strokes"))
        tool("key", "Global action: back, home, recents, notifications, quick_settings, power_dialog, lock_screen.",
            buildJsonObject { putJsonObject("name") { put("type", "string") } }, listOf("name"))
        tool("wait_frames", "Do nothing for N display frames (60 per second).", JsonObject(num("frames")), listOf("frames"))
        if (inLoop) {
            tool("game_done", "Stop playing: the goal is reached or the game is over.",
                buildJsonObject { putJsonObject("reason") { put("type", "string") } }, listOf())
        } else {
            tool("screenshot", "Capture the screen. The image is sent to you in the next message, with the screen's text tree.",
                JsonObject(num("max_width")), listOf())
            tool("launch_app", "Launch an installed app by package name (optional activity).",
                buildJsonObject { putJsonObject("package") { put("type", "string") }; putJsonObject("activity") { put("type", "string") } },
                listOf("package"))
            tool("game_loop", "Play a game autonomously: capture a frame, ask the vision model for one action, run it, repeat.",
                buildJsonObject {
                    putJsonObject("goal") { put("type", "string") }
                    putJsonObject("max_steps") { put("type", "number") }
                    putJsonObject("rate_hz") { put("type", "number") }
                    putJsonObject("package") { put("type", "string") }
                }, listOf("goal"))
        }
    }
}

/**
 * Vision policy: sends the frame (base64 JPEG in an image_url part) to an
 * OpenAI-compatible model and runs the game tool call it returns.
 */
class VisionModelPolicy(private val client: OpenAIChatClient) : GamePolicy {
    override val id: String = "model"

    val systemPrompt = """
        You are playing a game on an Android phone, fully autonomously. Each turn you get one screenshot.
        Reply with exactly one tool call: tap, swipe, hold, gesture, key or wait_frames.
        Coordinates are normalised: x and y from 0.0 (left/top) to 1.0 (right/bottom) of the screenshot.
        Call game_done when the goal is reached or the game is over. Your actions run immediately and are logged.
    """.trimIndent()

    override fun decide(obs: GameObservation): GameDecision {
        val text = buildString {
            append("Goal: ").append(obs.goal).append("\nStep ").append(obs.step)
            if (obs.recent.isNotEmpty()) append("\nYour last actions: ").append(obs.recent.takeLast(5).joinToString("; "))
            obs.screenText?.takeIf { it.isNotBlank() }?.let { append("\nScreen text tree:\n").append(it.take(3000)) }
        }
        val messages = buildJsonArray {
            add(buildJsonObject { put("role", "system"); put("content", systemPrompt) })
            add(buildJsonObject {
                put("role", "user")
                putJsonArray("content") {
                    add(buildJsonObject { put("type", "text"); put("text", text) })
                    add(imagePart(obs.frame))
                }
            })
        }
        val reply = client.complete(messages, GameTools.openAiTools(inLoop = true))
        val calls = (reply["tool_calls"] as? JsonArray).orEmpty()
        val content = (reply["content"] as? JsonPrimitive)?.contentOrNull
        val actions = mutableListOf<Action>()
        var done = false
        var note: String? = content
        for (c in calls) {
            val fn = c.jsonObject["function"]?.jsonObject ?: continue
            val name = (fn["name"] as? JsonPrimitive)?.contentOrNull ?: continue
            val args = (fn["arguments"] as? JsonPrimitive)?.contentOrNull ?: "{}"
            if (name == "game_done") { done = true; note = args; continue }
            actions += ActionParser.fromToolCall(name, args).filter { it.type in GameTools.ACTION_TYPES && it.type != "game_loop" }
        }
        if (calls.isEmpty() && content != null) {
            actions += runCatching { ActionParser.extractFromModelText(content) }.getOrDefault(emptyList())
                .filter { it.type in GameTools.ACTION_TYPES && it.type != "game_loop" }
        }
        return GameDecision(actions, done, note)
    }

    companion object {
        fun imagePart(frame: Frame) = buildJsonObject {
            put("type", "image_url")
            putJsonObject("image_url") { put("url", "data:${frame.mimeType};base64,${frame.imageBase64}") }
        }
    }
}

/** No-LLM policy: tap the centroid of pixels close to a colour (used by the test game and the CI test). */
class ColorTargetPolicy(private val rgb: Int, private val tolerance: Int = 60, private val minPixels: Int = 12) : GamePolicy {
    override val id: String = "tap_color"

    override fun decide(obs: GameObservation): GameDecision {
        val f = obs.frame
        val tr = (rgb shr 16) and 0xFF; val tg = (rgb shr 8) and 0xFF; val tb = rgb and 0xFF
        var sx = 0L; var sy = 0L; var n = 0
        for (y in 0 until f.height) for (x in 0 until f.width) {
            val p = f.pixels[y * f.width + x]
            val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
            if (Math.abs(r - tr) <= tolerance && Math.abs(g - tg) <= tolerance && Math.abs(b - tb) <= tolerance) {
                sx += x; sy += y; n++
            }
        }
        if (n < minPixels) return GameDecision(emptyList(), note = "target colour not on screen")
        val cx = (sx.toDouble() / n + 0.5) / f.width
        val cy = (sy.toDouble() / n + 0.5) / f.height
        return GameDecision(listOf(Action("tap", buildJsonObject { put("x", cx); put("y", cy) })),
            note = "target at %.3f,%.3f (%d px)".format(cx, cy, n))
    }

    companion object {
        fun parseColor(s: String): Int {
            val h = s.trim().removePrefix("#")
            require(h.length == 6 && h.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) { "colour must be #rrggbb" }
            return h.toInt(16)
        }
    }
}

/** No-LLM policy: run the same list of actions every step (a macro). */
class ScriptPolicy(private val actions: List<Action>) : GamePolicy {
    override val id: String = "script"
    override fun decide(obs: GameObservation) = GameDecision(actions)
}
