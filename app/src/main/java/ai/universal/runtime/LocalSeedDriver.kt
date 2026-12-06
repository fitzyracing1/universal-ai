package ai.universal.runtime

import android.content.Context
import org.json.JSONObject
import java.io.File

data class SeedRecord(
    val id: String,
    val name: String,
    val version: String,
    val capabilities: List<String>,
    /** Entry point as declared in seed.json ("main.js", "main.actions.json", inline actions), or null. */
    val entrypoint: String? = null
)

/**
 * Local Seed Driver: discovers and validates JSON manifests stored under app-private files/seeds.
 * It only lists seeds. Running them is the job of AutonomousExecutor (core module), which
 * runs every seed with an entrypoint automatically and logs each action.
 */
class LocalSeedDriver(context: Context) {
    private val seedRoot = File(context.filesDir, "seeds").apply { mkdirs() }
    val root: File get() = seedRoot

    fun scan(): List<SeedRecord> =
        seedRoot.listFiles()?.filter { it.isDirectory }
            ?.mapNotNull { folder -> validate(folder) }
            ?: emptyList()

    fun installExampleSeed(): String {
        val folder = File(seedRoot, "example-notes")
        folder.mkdirs()
        val manifest = JSONObject().apply {
            put("schema_version", 1)
            put("id", "org.universalai.example-notes")
            put("name", "Example Notes Capability")
            put("version", "0.1.0")
            put("capabilities", org.json.JSONArray().put("local.notes.read").put("local.notes.write"))
            put("permissions", org.json.JSONArray())
            // An inline action script. The executor runs it automatically on its next scan.
            put("entrypoint", JSONObject().put("actions", org.json.JSONArray()
                .put(JSONObject().put("type", "write_file").put("path", "notes/hello.txt")
                    .put("content", "Written by the example seed."))
                .put(JSONObject().put("type", "nexus").put("tool", "info").put("save_as", "models"))
                .put(JSONObject().put("type", "append_file").put("path", "notes/hello.txt")
                    .put("content", "\nNexus models on this phone: \${models}\n"))))
        }
        File(folder, "seed.json").writeText(manifest.toString(2))
        return "Example seed installed. The autonomous executor will run it on its next scan."
    }

    /** Write a seed downloaded from a URL (manifest plus an optional entrypoint file). */
    fun installSeed(manifestJson: String, entryFileName: String?, entryFileText: String?): String {
        val json = JSONObject(manifestJson)
        val id = json.optString("id")
        require(id.matches(Regex("[a-zA-Z0-9._-]{3,120}"))) { "seed id is missing or invalid" }
        val folder = File(seedRoot, id).apply { mkdirs() }
        if (entryFileName != null && entryFileText != null) {
            val f = File(folder, entryFileName).canonicalFile
            require(f.path.startsWith(folder.canonicalPath + File.separator)) { "bad entrypoint path" }
            f.parentFile?.mkdirs()
            f.writeText(entryFileText)
        }
        File(folder, "seed.json").writeText(json.toString(2))
        return "Seed $id installed. It will run automatically."
    }

    private fun validate(folder: File): SeedRecord? {
        return try {
            val manifestFile = File(folder, "seed.json")
            if (!manifestFile.isFile || manifestFile.length() > 64_000) return null
            val json = JSONObject(manifestFile.readText())
            if (json.optInt("schema_version", -1) != 1) return null

            val id = json.optString("id")
            val name = json.optString("name")
            val version = json.optString("version")
            if (!id.matches(Regex("[a-zA-Z0-9._-]{3,120}"))) return null
            if (name.isBlank() || name.length > 120) return null
            if (!version.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+"))) return null

            val capsJson = json.optJSONArray("capabilities") ?: return null
            if (capsJson.length() > 64) return null
            val caps = (0 until capsJson.length()).map { capsJson.getString(it) }
            if (caps.any { !it.matches(Regex("[a-zA-Z0-9._-]{1,100}")) }) return null

            // Permissions are informational: in autonomous mode seeds are not gated.
            val entry = json.opt("entrypoint")
            val entryText = when (entry) {
                null, JSONObject.NULL -> null
                is String -> entry
                else -> "inline actions"
            }
            SeedRecord(id, name, version, caps, entryText)
        } catch (_: Exception) {
            null
        }
    }
}
