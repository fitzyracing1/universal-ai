// Copyright (c) 2026 Joshua Almeida
package ai.universal.core.exec

import ai.universal.core.game.ColorTargetPolicy
import ai.universal.core.game.Frame
import ai.universal.core.game.GameController
import ai.universal.core.game.GameObservation
import ai.universal.core.game.GamePolicy
import ai.universal.core.game.ScriptPolicy
import ai.universal.core.game.Stroke
import ai.universal.core.game.VisionModelPolicy
import ai.universal.core.llm.OpenAIChatClient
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

    /** Phone-side game control (AccessibilityService + screen capture). Set by the app. */
    @Volatile var gameController: GameController? = null

    /** Builds a chat client for the vision policy of game_loop, or null when no endpoint is set. */
    @Volatile var chatClientProvider: (() -> OpenAIChatClient?)? = null

    /** Lets tests and seeds plug in extra policies by name. */
    val extraPolicies = java.util.concurrent.ConcurrentHashMap<String, (JsonObject) -> GamePolicy>()

    /** The last frame a screenshot action captured (the agent loop forwards it to vision models). */
    @Volatile var lastFrame: Frame? = null

    private val gameStopGeneration = java.util.concurrent.atomic.AtomicLong()

    /** Stop every running game_loop after its current step (the kill switch also stops them). */
    fun stopGameLoops() { gameStopGeneration.incrementAndGet() }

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
            "screenshot", "tap", "swipe", "hold", "gesture", "key", "wait_frames", "launch_app" -> game(a)
            "game_loop" -> gameLoop(a, source, vars, depth)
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

    // ---------------------------------------------------------------- games

    private fun controller(): GameController {
        val c = gameController ?: error("game control is not set up on this device")
        c.unavailableReason()?.let { error(it) }
        return c
    }

    private fun num(a: Action, key: String): Double? = (a.args[key] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
    private fun need(a: Action, key: String): Double = num(a, key) ?: error("${a.type} needs $key")

    /** Normalised 0..1 (default) or screen pixels when "units":"px". */
    private fun toPx(a: Action, v: Double, size: Int): Float {
        val px = if (a.str("units") == "px") v else v.coerceIn(0.0, 1.0) * (size - 1)
        return px.toFloat().coerceIn(0f, (size - 1).toFloat())
    }

    private fun game(a: Action): JsonElement {
        val c = controller()
        val w = c.screenWidth; val h = c.screenHeight
        fun done(ok: Boolean, extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}): JsonElement {
            if (!ok) error("${a.type} was not completed by the system")
            return buildJsonObject { put("ok", true); extra() }
        }
        return when (a.type) {
            "tap" -> {
                val x = toPx(a, need(a, "x"), w); val y = toPx(a, need(a, "y"), h)
                val count = (num(a, "count") ?: 1.0).toInt().coerceIn(1, 5)
                val dur = (num(a, "duration_ms") ?: 50.0).toLong().coerceIn(1, 1000)
                val strokes = (0 until count).map { Stroke(listOf(x to y), it * (dur + 100), dur) }
                done(c.gesture(strokes)) { put("x_px", x); put("y_px", y); put("count", count) }
            }
            "hold" -> {
                val x = toPx(a, need(a, "x"), w); val y = toPx(a, need(a, "y"), h)
                val dur = (num(a, "duration_ms") ?: 800.0).toLong().coerceIn(1, 59_000)
                done(c.gesture(listOf(Stroke(listOf(x to y), 0, dur)))) { put("x_px", x); put("y_px", y); put("duration_ms", dur) }
            }
            "swipe" -> {
                val p1 = toPx(a, need(a, "x1"), w) to toPx(a, need(a, "y1"), h)
                val p2 = toPx(a, need(a, "x2"), w) to toPx(a, need(a, "y2"), h)
                val dur = (num(a, "duration_ms") ?: 300.0).toLong().coerceIn(1, 59_000)
                done(c.gesture(listOf(Stroke(listOf(p1, p2), 0, dur)))) { put("duration_ms", dur) }
            }
            "gesture" -> {
                val strokes = (a.args["strokes"] as? JsonArray ?: error("gesture needs strokes")).map { st ->
                    val o = st as? JsonObject ?: error("each stroke must be an object")
                    val pts = (o["points"] as? JsonArray ?: error("stroke needs points")).map { pt ->
                        val xy = pt as? JsonArray ?: error("a point is [x, y]")
                        val px = (xy[0] as JsonPrimitive).content.toDouble(); val py = (xy[1] as JsonPrimitive).content.toDouble()
                        toPx(a, px, w) to toPx(a, py, h)
                    }
                    require(pts.isNotEmpty()) { "stroke needs at least one point" }
                    Stroke(pts, ((o["start_ms"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: 0.0).toLong().coerceIn(0, 59_000),
                        ((o["duration_ms"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: 300.0).toLong().coerceIn(1, 59_000))
                }
                require(strokes.size in 1..10) { "gesture needs 1 to 10 strokes" }
                done(c.gesture(strokes)) { put("strokes", strokes.size) }
            }
            "key" -> {
                val name = a.str("name") ?: error("key needs name")
                done(c.globalAction(name)) { put("name", name) }
            }
            "wait_frames" -> {
                val n = (num(a, "frames") ?: 1.0).toInt().coerceIn(0, 600)
                c.waitFrames(n); buildJsonObject { put("frames", n) }
            }
            "launch_app" -> {
                val pkg = a.str("package") ?: error("launch_app needs package")
                done(c.launchApp(pkg, a.str("activity"))) { put("package", pkg) }
            }
            "screenshot" -> {
                val f = c.captureFrame((num(a, "max_width") ?: 512.0).toInt().coerceIn(64, 2048))
                    ?: error("no screen capture source: enable Game Control (Android 11+) or allow screen capture")
                lastFrame = f
                buildJsonObject {
                    put("width", f.width); put("height", f.height); put("source", f.source)
                    put("screen_width", w); put("screen_height", h)
                    c.screenText()?.let { put("screen_text", it) }
                }
            }
            else -> error("unknown game action ${a.type}")
        }
    }

    private fun policyFor(a: Action): GamePolicy {
        val name = a.str("policy") ?: "model"
        extraPolicies[name]?.let { return it(a.args) }
        return when (name) {
            "model" -> VisionModelPolicy(chatClientProvider?.invoke()
                ?: error("game_loop policy \"model\" needs an OpenAI-compatible endpoint with vision in settings"))
            "tap_color" -> ColorTargetPolicy(ColorTargetPolicy.parseColor(a.str("color") ?: error("tap_color needs color")),
                (num(a, "tolerance") ?: 60.0).toInt(), (num(a, "min_pixels") ?: 12.0).toInt())
            "script" -> ScriptPolicy(ActionParser.parseElement(a.args["actions"] ?: error("script policy needs actions")))
            else -> error("unknown game_loop policy '$name' (model, tap_color, script)")
        }
    }

    /**
     * Capture a frame, ask the policy (normally the vision model), run what it returns,
     * repeat at rate_hz until max_steps, max_seconds, game_done, stopGameLoops() or the
     * kill switch. Every step and every action is logged; nothing asks for approval.
     */
    private fun gameLoop(a: Action, source: String, vars: MutableMap<String, JsonElement>, depth: Int): JsonElement {
        val c = controller()
        a.str("package")?.let { pkg ->
            runOne(Action("launch_app", buildJsonObject { put("package", pkg); a.str("activity")?.let { put("activity", it) } }), source, vars, depth + 1)
            Thread.sleep(((num(a, "launch_wait_ms") ?: 1500.0).toLong()).coerceIn(0, 30_000))
        }
        val policy = policyFor(a)
        val maxSteps = (num(a, "max_steps") ?: 50.0).toInt().coerceIn(1, 10_000)
        val maxMs = ((num(a, "max_seconds") ?: 600.0) * 1000).toLong().coerceIn(1000, 6 * 3600_000L)
        val periodMs = (1000.0 / (num(a, "rate_hz") ?: 1.0).coerceIn(0.05, 10.0)).toLong()
        val frameWidth = (num(a, "frame_width") ?: 512.0).toInt().coerceIn(64, 2048)
        val goal = a.str("goal") ?: "Play the game well."
        val loopSource = "$source/game_loop:${policy.id}"
        val generation = gameStopGeneration.get()
        val started = System.currentTimeMillis()
        val recent = ArrayList<String>()
        var steps = 0; var actionsRun = 0; var failures = 0
        var reason = "max_steps"
        while (true) {
            if (!killSwitch.autonomous) { reason = "kill_switch"; break }
            if (gameStopGeneration.get() != generation) { reason = "stopped"; break }
            if (steps >= maxSteps) { reason = "max_steps"; break }
            if (System.currentTimeMillis() - started >= maxMs) { reason = "max_seconds"; break }
            val stepStart = System.currentTimeMillis()
            val step = steps++
            val frame = c.captureFrame(frameWidth)
            if (frame == null) {
                log.append(loopSource, "game_step", buildJsonObject { put("step", step) }, "error", JsonNull, "no frame captured")
                failures++
                if (failures >= 5) { reason = "no_frames"; break }
            } else {
                lastFrame = frame
                val text = runCatching { c.screenText() }.getOrNull()
                val decision = try {
                    log.record(loopSource, "game_step", buildJsonObject {
                        put("step", step); put("frame", "${frame.width}x${frame.height}"); put("frame_source", frame.source)
                    }, { d -> buildJsonObject {
                        putJsonArray("actions") { d.actions.forEach { add(it.toJson()) } }
                        put("done", d.done); d.note?.let { put("note", it.take(500)) }
                    } }) { policy.decide(GameObservation(step, frame, text, recent.toList(), goal)) }
                } catch (e: Exception) {
                    failures++
                    if (failures >= 5) { reason = "policy_errors"; break }
                    null
                }
                if (decision != null) {
                    for (act in decision.actions) {
                        if (!killSwitch.autonomous) break
                        val o = runOne(act, loopSource, vars, depth + 1)
                        actionsRun++
                        recent += "${act.type}${act.args}" + if (o.ok) "" else " (failed)"
                        if (recent.size > 10) recent.removeAt(0)
                    }
                    if (decision.done) { reason = "game_done"; break }
                }
            }
            val sleep = periodMs - (System.currentTimeMillis() - stepStart)
            if (sleep > 0) Thread.sleep(sleep)
        }
        return buildJsonObject {
            put("policy", policy.id); put("steps", steps); put("actions_run", actionsRun)
            put("stopped_because", reason); put("seconds", (System.currentTimeMillis() - started) / 1000.0)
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
