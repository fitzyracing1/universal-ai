package ai.universal.runtime

import android.content.Context
import org.json.JSONObject
import java.io.File

data class SeedRecord(
    val id: String,
    val name: String,
    val version: String,
    val capabilities: List<String>
)

/**
 * First implementation of the Local Seed Driver.
 * It discovers and validates JSON manifests stored under app-private files/seeds.
 * It deliberately does not load or execute code from a seed.
 */
class LocalSeedDriver(context: Context) {
    private val seedRoot = File(context.filesDir, "seeds").apply { mkdirs() }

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
            put("entrypoint", JSONObject.NULL)
        }
        File(folder, "seed.json").writeText(manifest.toString(2))
        return "Example seed installed locally. No code was executed."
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

            // Permission requests are recorded in the manifest but never granted automatically.
            SeedRecord(id, name, version, caps)
        } catch (_: Exception) {
            null
        }
    }
}
