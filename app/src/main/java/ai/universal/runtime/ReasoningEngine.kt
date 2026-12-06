package ai.universal.runtime

/**
 * Stable interface between the app and interchangeable local inference engines.
 * Implementations for llama.cpp, MediaPipe, ONNX Runtime, or remote providers
 * can be added without changing memory or seed discovery.
 */
interface InferenceAdapter {
    val adapterId: String
    suspend fun generate(prompt: String, context: List<MemoryEntry>): String
}

class ReasoningEngine(
    private val memory: MemoryStore,
    private val adapter: InferenceAdapter? = null
) {
    suspend fun respond(prompt: String): String {
        val cleanPrompt = prompt.trim()
        require(cleanPrompt.isNotEmpty()) { "Enter a message first." }
        require(cleanPrompt.length <= 20_000) { "Message is too long." }

        memory.add("user", cleanPrompt)
        val answer = if (adapter != null) {
            adapter.generate(cleanPrompt, memory.recent(20))
        } else {
            "Universal AI received your message and saved it in local memory. " +
            "No inference model is connected yet. Install and connect a supported " +
            "local model runtime to enable AI-generated answers."
        }
        memory.add("assistant", answer)
        return answer
    }
}
