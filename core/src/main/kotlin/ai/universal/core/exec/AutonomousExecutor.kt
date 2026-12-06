// Copyright (c) 2026 Joshua Almeida
package ai.universal.core.exec

import ai.universal.core.log.ActionLog
import ai.universal.core.nexus.HeaderRecovery
import ai.universal.core.nexus.ImageRecovery
import ai.universal.core.nexus.MnistClassifier
import ai.universal.core.nexus.NexusSubNano
import ai.universal.core.nexus.RadioRecovery
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File

/**
 * Runs seeds and model-requested actions on its own, with no approval step, and writes
 * one ActionLog line per action. The only brake is the global [KillSwitch].
 *
 * File actions are confined to [filesRoot] (the app's private storage) and may not touch
 * the action log or the kill-switch flag, so the log stays append-only and the switch
 * can't be flipped back by a seed.
 */
class AutonomousExecutor(
    val log: ActionLog,
    val filesRoot: File,
    val seedsRoot: File,
    val killSwitch: KillSwitch,
    private val http: HttpClient = UrlConnectionHttp(),
    private val stateFile: File = File(filesRoot, "executor_state.json"),
    private val maxDepth: Int = 8,
) {
    /** Runs a model prompt for the "prompt" action: (prompt, source) -> answer. Set by the app. */
    @Volatile var promptRunner: ((String, String) -> String)? = null

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    data class Outcome(val action: Action, val ok: Boolean, val result: JsonElement, val error: String?)

    // ---------------------------------------------------------------- seeds

    fun discoverSeeds(): List<SeedScript> = SeedLoader.discover(seedsRoot)

    /**
     * Run every seed that is new, changed since its last run, or due on its timer.
     * Returns the ids that ran. Called by the app's watcher loop.
     */
    @Synchronized
    fun scanAndRun(nowMs: Long = System.currentTimeMillis()): List<String> {
        if (!killSwitch.autonomous) return emptyList()
        val state = loadState()
        val ran = mutableListOf<String>()
        for (seed in discoverSeeds()) {
            if (!killSwitch.autonomous) break
            val prev = state[seed.id] as? JsonObject
            val prevFp = (prev?.get("fingerprint") as? JsonPrimitive)?.contentOrNull
            val prevAt = (prev?.get("last_run_ms") as? JsonPrimitive)?.longOrNull ?: 0L
            val due = prevFp != seed.fingerprint ||
                (seed.runEverySeconds != null && nowMs - prevAt >= seed.runEverySeconds * 1000L)
            if (!due) continue
            runSeed(seed)
            state[seed.id] = buildJsonObject { put("fingerprint", seed.fingerprint); put("last_run_ms", nowMs) }
            ran += seed.id
        }
        saveState(state)
        return ran
    }

    /** Run one seed's entrypoint now. Errors are logged, not thrown. */
    fun runSeed(seed: SeedScript, depth: Int = 0, vars: MutableMap<String, JsonElement> = mutableMapOf()): List<Outcome> {
        val source = "seed:${seed.id}"
        val inputs = buildJsonObject {
            put("folder", seed.folder.name); put("version", seed.version); put("kind", seed.kind)
            put("fingerprint", seed.fingerprint.take(16))
        }
        return try {
            log.record(source, "seed_start", inputs, { JsonPrimitive("started") }) { Unit }
            if (seed.kind == "js") {
                val code = seed.loadJs()
                listOf(runOne(Action("run_js", buildJsonObject { put("code", code) }), source, vars, depth))
            } else {
                runActions(seed.loadActions(), source, vars, depth)
            }
        } catch (e: Exception) {
            if (e !is HaltedException) runCatching {
                log.append(source, "seed_load", inputs, "error", JsonNull, "${e::class.java.simpleName}: ${e.message}")
            }
            emptyList()
        }
    }

    // -------------------------------------------------------------- actions

    /** Run actions in order. A failing action is logged and the script continues. */
    fun runActions(actions: List<Action>, source: String, vars: MutableMap<String, JsonElement> = mutableMapOf(),
                   depth: Int = 0): List<Outcome> {
        val out = mutableListOf<Outcome>()
        for (a in actions) {
            if (!killSwitch.autonomous) {
                log.append(source, a.type, a.toJson(), "halted", JsonNull, "kill switch is on")
                break
            }
            out += runOne(a, source, vars, depth)
        }
        return out
    }

    fun runOne(action: Action, source: String, vars: MutableMap<String, JsonElement>, depth: Int): Outcome {
        val a = Action(action.type, substitute(action.args, vars) as JsonObject)
        return try {
            val r = log.record(source, a.type, a.toJson(), { it }) { execute(a, source, vars, depth) }
            a.str("save_as")?.let { vars[it] = r }
            Outcome(a, true, r, null)
        } catch (e: Exception) {
            Outcome(a, false, JsonNull, "${e::class.java.simpleName}: ${e.message}")
        }
    }

    private fun execute(a: Action, source: String, vars: MutableMap<String, JsonElement>, depth: Int): JsonElement {
        if (!killSwitch.autonomous) throw HaltedException()
        return when (a.type) {
            "http" -> {
                val headers = (a.args["headers"] as? JsonObject)?.mapValues { (it.value as? JsonPrimitive)?.contentOrNull ?: it.value.toString() } ?: emptyMap()
                val r = http.request(a.str("method") ?: "GET", a.str("url") ?: error("http needs url"), headers,
                    a.args["body"]?.let { if (it is JsonPrimitive) it.contentOrNull else it.toString() },
                    ((a.args["timeout_ms"] as? JsonPrimitive)?.longOrNull ?: 30_000L).toInt())
                buildJsonObject { put("status", r.code); put("body", r.body) }
            }
            "write_file", "append_file" -> {
                val f = resolve(a.str("path") ?: error("${a.type} needs path"))
                f.parentFile?.mkdirs()
                val content = a.args["content"]?.let { if (it is JsonPrimitive) it.content else it.toString() } ?: ""
                if (a.type == "append_file") f.appendText(content) else f.writeText(content)
                buildJsonObject { put("path", f.relativeTo(filesRoot.canonicalFile).path); put("bytes", f.length()) }
            }
            "read_file" -> {
                val f = resolve(a.str("path") ?: error("read_file needs path"))
                require(f.length() <= 1_000_000) { "file too large to read (> 1 MB)" }
                JsonPrimitive(f.readText())
            }
            "list_files" -> {
                val d = resolve(a.str("path") ?: ".")
                buildJsonArray { d.listFiles()?.sortedBy { it.name }?.forEach { add(JsonPrimitive(if (it.isDirectory) it.name + "/" else it.name)) } }
            }
            "prompt" -> {
                val runner = promptRunner ?: error("no model adapter is configured")
                JsonPrimitive(runner(a.str("prompt") ?: error("prompt needs prompt"), source))
            }
            "call_seed" -> {
                require(depth < maxDepth) { "call_seed nested deeper than $maxDepth" }
                val id = a.str("seed") ?: error("call_seed needs seed")
                val seed = discoverSeeds().firstOrNull { it.id == id } ?: error("seed '$id' not found")
                val outs = runSeed(seed, depth + 1, vars)
                buildJsonObject { put("seed", id); put("actions", outs.size); put("failed", outs.count { !it.ok }) }
            }
            "run_js" -> JsRunner.run(a.str("code") ?: error("run_js needs code"), vars) { actionJson ->
                val act = ActionParser.parseAction(json.parseToJsonElement(actionJson))
                val o = runOne(act, source, vars, depth + 1)
                if (o.ok) o.result.toString() else throw IllegalStateException(o.error)
            }
            "nexus" -> nexus(a)
            "set" -> a.args["value"] ?: JsonNull
            "log" -> JsonPrimitive(a.str("message") ?: "")
            "sleep" -> {
                val ms = ((a.args["ms"] as? JsonPrimitive)?.longOrNull ?: 0L).coerceIn(0, 60_000)
                Thread.sleep(ms); JsonPrimitive(ms)
            }
            else -> error("unknown action type ${a.type}")
        }
    }

    private fun floats(e: JsonElement?): FloatArray {
        val arr = e as? JsonArray ?: error("expected a number array")
        val flat = ArrayList<Float>()
        fun walk(x: JsonElement) { if (x is JsonArray) x.forEach { walk(it) } else flat += x.jsonPrimitive.floatOrNull ?: error("not a number: $x") }
        walk(arr)
        return flat.toFloatArray()
    }

    private fun nexus(a: Action): JsonElement {
        val tool = a.str("tool") ?: "info"
        fun reading(r: ai.universal.core.nexus.IpReading, mode: String) = buildJsonObject {
            put("model", "nexus-ai-sub-nano/$mode")
            putJsonArray("ips") { r.ips.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("front_end_only") { r.frontEndOnly.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("baseline") { r.baseline.forEach { add(JsonPrimitive(it)) } }
        }
        return when (tool) {
            "mnist" -> {
                val setting = a.str("setting") ?: "0.53"
                val r = MnistClassifier.load(setting).classify(floats(a.args["pixels"]))
                buildJsonObject {
                    put("model", "nexus-ai-sub-nano/$setting"); put("digit", r.digit)
                    putJsonArray("probabilities") { r.probabilities.forEach { add(JsonPrimitive(it)) } }
                }
            }
            "ip_header" -> reading(HeaderRecovery.load().recoverHex(a.str("hex") ?: error("ip_header needs hex")), "header")
            "ip_radio" -> reading(RadioRecovery.load().recover(floats(a.args["symbols"]),
                (a.args["qpsk"] as? JsonPrimitive)?.booleanOrNull ?: false), "radio")
            "ip_image" -> reading(ImageRecovery.load().recover(floats(a.args["pixels"])), "image")
            "info" -> buildJsonArray {
                for (n in NexusSubNano.MNIST_SETTINGS + NexusSubNano.IP_MODES) {
                    val m = NexusSubNano.load(n)
                    add(buildJsonObject {
                        put("name", n); put("file_bytes", m.fileBytes); put("params", m.paramCount)
                        put("bits_per_weight", m.bitsPerWeight)
                        putJsonArray("architecture") { m.sizes.forEach { add(JsonPrimitive(it)) } }
                    })
                }
            }
            else -> error("unknown nexus tool '$tool' (mnist, ip_header, ip_radio, ip_image, info)")
        }
    }

    /** Resolve a path inside the app's private storage. */
    fun resolve(path: String): File {
        val root = filesRoot.canonicalFile
        val f = File(root, path).canonicalFile
        require(f == root || f.path.startsWith(root.path + File.separator)) { "path escapes app storage: $path" }
        require(f != log.file.canonicalFile) { "the action log is append-only and can't be written by actions" }
        require(f != killSwitch.flagFile.canonicalFile) { "the kill switch can only be changed from settings" }
        require(f != stateFile.canonicalFile) { "executor state is internal" }
        return f
    }

    // Escape the closing brace: Android's ICU regex treats a lone "}" as a syntax
    // error (Java's engine does not). Index 22 in the unescaped pattern was "}".
    private val varRe = Regex("\\$\\{([A-Za-z0-9_.-]+)\\}")

    /** Replace ${name} in every string with the variable's value (strings as-is, other JSON as text). */
    fun substitute(e: JsonElement, vars: Map<String, JsonElement>): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.mapValues { substitute(it.value, vars) })
        is JsonArray -> JsonArray(e.map { substitute(it, vars) })
        is JsonPrimitive -> if (e.isString && e.content.contains("\${")) {
            val whole = varRe.matchEntire(e.content)
            if (whole != null && vars[whole.groupValues[1]] != null && vars[whole.groupValues[1]] !is JsonPrimitive) {
                vars.getValue(whole.groupValues[1])
            } else JsonPrimitive(varRe.replace(e.content) { m ->
                lookup(vars, m.groupValues[1])?.let { v -> if (v is JsonPrimitive) v.content else v.toString() } ?: m.value
            })
        } else e
        else -> e
    }

    private fun lookup(vars: Map<String, JsonElement>, path: String): JsonElement? {
        val parts = path.split('.')
        var cur: JsonElement? = vars[parts[0]]
        for (p in parts.drop(1)) cur = (cur as? JsonObject)?.get(p)
        return cur
    }

    private fun loadState(): MutableMap<String, JsonElement> =
        runCatching { (json.parseToJsonElement(stateFile.readText()) as JsonObject).toMutableMap() }.getOrElse { mutableMapOf() }

    private fun saveState(s: Map<String, JsonElement>) {
        stateFile.parentFile?.mkdirs()
        stateFile.writeText(JsonObject(s).toString())
    }
}
