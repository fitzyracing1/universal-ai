package ai.universal.runtime

import android.content.Context
import org.json.JSONObject
import java.io.File

data class LocalModel(
    val id: String,
    val name: String,
    val format: String,
    val directory: String,
    val status: String
)

/**
 * Inventories local model manifests. It does not download weights or claim
 * that a model is runnable; inference is supplied by a future runtime adapter.
 */
class ModelManager(context: Context) {
    private val modelRoot = File(context.filesDir, "models").apply { mkdirs() }

    fun scan(): List<LocalModel> =
        modelRoot.listFiles()?.filter { it.isDirectory }
            ?.mapNotNull { folder ->
                try {
                    val manifest = File(folder, "model.json")
                    if (!manifest.isFile || manifest.length() > 32_000) return@mapNotNull null
                    val json = JSONObject(manifest.readText())
                    val id = json.optString("id")
                    val name = json.optString("name")
                    val format = json.optString("format", "unknown")
                    if (!id.matches(Regex("[A-Za-z0-9._-]{3,120}"))) return@mapNotNull null
                    if (name.isBlank() || name.length > 120) return@mapNotNull null
                    LocalModel(id, name, format, folder.name, "registered")
                } catch (_: Exception) {
                    null
                }
            } ?: emptyList()

    fun registerExample(): String {
        val folder = File(modelRoot, "example-model-adapter")
        folder.mkdirs()
        val manifest = JSONObject().apply {
            put("schema_version", 1)
            put("id", "org.universalai.example-adapter")
            put("name", "Example Model Adapter (not an actual model)")
            put("format", "adapter-placeholder")
            put("weights_present", false)
        }
        File(folder, "model.json").writeText(manifest.toString(2))
        return "Example model entry registered. No model weights are installed."
    }

    /** Register the bundled Nexus AI Sub Nano models (seed-coded, run by NexusSubNanoAdapter). */
    fun registerNexusModels(): String {
        val names = listOf("0.53", "0.28", "0.09", "header", "radio", "image")
        for (n in names) {
            val folder = File(modelRoot, "nexus-sub-nano-$n").apply { mkdirs() }
            val manifest = JSONObject().apply {
                put("schema_version", 1)
                put("id", "nexus-ai-sub-nano.$n")
                put("name", if (n.startsWith("0.")) "Nexus Sub Nano MNIST $n bpw" else "Nexus Sub Nano IP $n")
                put("format", "subbit-sbl1")
                put("weights_present", true)
                put("bundled", true)
                put("is_language_model", false)
            }
            File(folder, "model.json").writeText(manifest.toString(2))
        }
        return "Registered ${names.size} bundled Nexus AI Sub Nano models (classifiers, not LLMs)."
    }
}
