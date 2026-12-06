// Copyright (c) 2026 Joshua Almeida
package ai.universal.core.exec

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.io.File
import java.security.MessageDigest

/** A seed with something to run. */
data class SeedScript(
    val id: String,
    val name: String,
    val version: String,
    val folder: File,
    val entrypoint: JsonElement,     // string file name, or inline {"actions":[...]} / [...]
    val runEverySeconds: Int?,       // optional: re-run on a timer while the app is alive
    val fingerprint: String,         // sha-256 of seed.json + entrypoint file, to detect changes
) {
    /** Entry point kind: "actions" (JSON action script) or "js". */
    val kind: String get() {
        val p = entrypoint as? JsonPrimitive
        return if (p != null && p.isString && p.content.endsWith(".js")) "js" else "actions"
    }

    fun entrypointFile(): File? = (entrypoint as? JsonPrimitive)?.takeIf { it.isString }?.let {
        val f = File(folder, it.content).canonicalFile
        require(f.path.startsWith(folder.canonicalPath + File.separator)) { "entrypoint must stay inside the seed folder" }
        f
    }

    fun loadActions(): List<Action> {
        val file = entrypointFile()
        return if (file != null) ActionParser.parseScript(file.readText()) else ActionParser.parseElement(entrypoint)
    }

    fun loadJs(): String = entrypointFile()?.readText() ?: error("js entrypoint must be a file")
}

object SeedLoader {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val idRe = Regex("[a-zA-Z0-9._-]{3,120}")
    private val versionRe = Regex("[0-9]+\\.[0-9]+\\.[0-9]+")

    /** Every valid seed folder under [root] whose seed.json has a non-null entrypoint. */
    fun discover(root: File): List<SeedScript> =
        root.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.mapNotNull { load(it) } ?: emptyList()

    fun load(folder: File): SeedScript? {
        val manifest = File(folder, "seed.json")
        if (!manifest.isFile || manifest.length() > 256_000) return null
        val o = runCatching { json.parseToJsonElement(manifest.readText()) as? JsonObject }.getOrNull() ?: return null
        if ((o["schema_version"] as? JsonPrimitive)?.intOrNull != 1) return null
        val id = (o["id"] as? JsonPrimitive)?.contentOrNull ?: return null
        val name = (o["name"] as? JsonPrimitive)?.contentOrNull ?: return null
        val version = (o["version"] as? JsonPrimitive)?.contentOrNull ?: return null
        if (!id.matches(idRe) || name.isBlank() || name.length > 120 || !version.matches(versionRe)) return null
        val entry = o["entrypoint"] ?: return null
        if (entry is JsonNull) return null
        if (entry is JsonPrimitive && !entry.isString) return null
        if (entry !is JsonPrimitive && entry !is JsonObject && entry !is JsonArray) return null
        val every = (o["run_every_seconds"] as? JsonPrimitive)?.intOrNull?.takeIf { it >= 10 }
        val md = MessageDigest.getInstance("SHA-256")
        md.update(manifest.readBytes())
        if (entry is JsonPrimitive) {
            val f = File(folder, entry.content)
            if (f.isFile) md.update(f.readBytes())
        }
        val fp = md.digest().joinToString("") { "%02x".format(it) }
        return SeedScript(id, name, version, folder, entry, every, fp)
    }
}
