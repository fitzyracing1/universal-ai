package ai.universal.runtime

import ai.universal.core.exec.Action
import ai.universal.core.exec.ActionParser
import ai.universal.core.exec.AutonomousExecutor
import ai.universal.core.nexus.HeaderRecovery
import ai.universal.core.nexus.ImageRecovery
import ai.universal.core.nexus.RadioRecovery
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * On-device adapter for the Nexus AI Sub Nano models. These are tiny seed-coded
 * classifiers (MNIST digits and IPv4 recovery), NOT a language model, so this adapter
 * does not chat. It understands a few commands, runs them through the executor as
 * "nexus" actions (logged like everything else), and says plainly what it can't do.
 */
class NexusSubNanoAdapter(private val executor: AutonomousExecutor) : InferenceAdapter {
    override val adapterId: String = "nexus-ai-sub-nano"
    private val source = "model:$adapterId"

    override suspend fun generate(prompt: String, context: List<MemoryEntry>): String {
        val p = prompt.trim()
        val inline = runCatching { ActionParser.extractFromModelText(p) }.getOrDefault(emptyList())
        if (inline.isNotEmpty()) return summarize(executor.runActions(inline, source))
        val lower = p.lowercase()
        return when {
            lower.startsWith("ip header") -> run("ip_header") { put("hex", p.substring(9).trim()) }
            lower == "ip demo" || lower == "demo" -> demo()
            lower == "models" || lower == "info" -> run("info") {}
            else -> HELP
        }
    }

    private fun run(tool: String, args: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): String {
        val action = Action("nexus", buildJsonObject { put("tool", tool); args() })
        return summarize(executor.runActions(listOf(action), source))
    }

    /** Builds synthetic corrupted inputs and runs all three IP-recovery models on them. */
    fun demo(): String {
        val rng = java.util.Random()
        val ip = intArrayOf(192, 168, 1, 20)
        val header = HeaderRecovery.buildHeader(ip, intArrayOf(10, 0, 0, 5))
        val hex = header.mapIndexed { i, b -> if (i == 14) "??" else "%02x".format(b) }.joinToString(" ")
        val radio = RadioRecovery.simulate(ip, 6.0, 0.8, rng)
        val img = ImageRecovery.degrade(ImageRecovery.render(ip), 0.1, rng)
        fun arr(a: FloatArray) = JsonArray(a.map { JsonPrimitive(it) })
        val actions = listOf(
            Action("nexus", buildJsonObject { put("tool", "ip_header"); put("hex", hex) }),
            Action("nexus", buildJsonObject { put("tool", "ip_radio"); put("symbols", arr(radio)); put("qpsk", false) }),
            Action("nexus", buildJsonObject { put("tool", "ip_image"); put("pixels", arr(img)) }),
        )
        return "Truth: 192.168.1.20 (synthetic test data)\n\n" + summarize(executor.runActions(actions, source))
    }

    private fun summarize(outs: List<AutonomousExecutor.Outcome>): String =
        if (outs.isEmpty()) "Nothing ran (the kill switch may be on)." else outs.joinToString("\n\n") { o ->
            val name = o.action.str("tool") ?: o.action.type
            if (o.ok) "$name: ${o.result}" else "$name failed: ${o.error}"
        }

    companion object {
        const val HELP = "Nexus AI Sub Nano is not a language model, so it can't chat. It runs tiny on-device " +
            "classifiers. Try:\n• ip demo  (recover a garbled IP from a header, radio symbols and an image)\n" +
            "• ip header 45 00 00 3c ... (20 bytes, ?? for an erased byte)\n• models\n" +
            "• or paste an ```actions JSON block.\nSet an OpenAI-compatible endpoint in Settings for real chat."
    }
}
