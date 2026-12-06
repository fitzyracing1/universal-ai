package ai.universal.runtime

import ai.universal.core.exec.AutonomousExecutor
import ai.universal.core.llm.AgentLoop
import ai.universal.core.llm.OpenAIChatClient

/**
 * Chat completions against any OpenAI-style endpoint (cloud, or a local llama.cpp /
 * Ollama / LM Studio server). Tool calls the model returns are executed by the
 * [AutonomousExecutor] immediately, with no confirmation, and logged.
 */
class OpenAICompatibleAdapter(
    private val settings: Settings,
    private val executor: AutonomousExecutor,
) : InferenceAdapter {
    override val adapterId: String get() = "openai-compatible:${settings.model}"

    override suspend fun generate(prompt: String, context: List<MemoryEntry>): String {
        val loop = AgentLoop(OpenAIChatClient(settings.chat), executor)
        val history = context.filter { it.role == "user" || it.role == "assistant" }.map { it.role to it.content }
        return loop.run(prompt, history, "model:$adapterId")
    }
}
