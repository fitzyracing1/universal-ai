package ai.universal.runtime

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import ai.universal.core.exec.UrlConnectionHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var core: UniversalCore
    private lateinit var driver: LocalSeedDriver
    private lateinit var status: TextView
    private lateinit var seedList: TextView
    private lateinit var answer: TextView
    private lateinit var logView: TextView
    private lateinit var gameStatus: TextView
    private lateinit var enableGameControl: Button
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        core = UniversalCore(this)
        driver = core.seeds
        buildScreen()
        refreshSeeds()
        refreshLog()
        // Fully autonomous: watch files/seeds and run whatever shows up (unless the kill switch is on).
        core.startWatching { ran -> runOnUiThread { status.text = "Ran seed(s): ${ran.joinToString()}"; refreshSeeds(); refreshLog() } }
    }

    override fun onResume() {
        super.onResume()
        refreshGameStatus()
    }

    private fun refreshGameStatus() {
        if (!::gameStatus.isInitialized) return
        val connected = GameControlService.instance != null
        val inSettings = GameControlService.isEnabledInSettings(this)
        val capture = when {
            connected && android.os.Build.VERSION.SDK_INT >= 30 -> "accessibility screenshots"
            ScreenCaptureService.instance != null -> "MediaProjection (this session)"
            else -> "none: allow screen capture" + if (android.os.Build.VERSION.SDK_INT >= 30) " or turn on Game Control" else ""
        }
        gameStatus.text = "Game Control: " + (if (connected) "ON" else if (inSettings) "enabled, connecting…" else "OFF") +
            "\nScreen capture: $capture"
        enableGameControl.visibility = if (connected) android.view.View.GONE else android.view.View.VISIBLE
    }

    override fun onDestroy() {
        core.stopWatching()
        scope.cancel()
        super.onDestroy()
    }

    private fun buildScreen() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 42, 28, 28)
            setBackgroundColor(Color.rgb(12, 18, 30))
        }
        fun heading(text: String, size: Float) = TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(Color.WHITE)
        }
        fun section(title: String) = page.addView(heading(title, 16f).apply { setPadding(0, 30, 0, 8) })
        fun button(text: String, onClick: () -> Unit) = Button(this).apply {
            this.text = text
            setOnClickListener { onClick() }
        }.also { page.addView(it) }
        fun field(hint: String, value: String = "", password: Boolean = false, lines: Int = 1) = EditText(this).apply {
            this.hint = hint
            setText(value)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            if (password) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            if (lines > 1) { minLines = lines; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE }
        }.also { page.addView(it) }

        page.addView(heading("UNIVERSAL AI", 28f))
        page.addView(heading("Local-first AI runtime · v0.2.0 · autonomous", 14f))
        status = heading("Seed Driver: ready", 16f)
        status.setPadding(0, 28, 0, 18)
        page.addView(status)

        page.addView(Switch(this).apply {
            text = "Autonomous mode: run every seed and model action without asking (kill switch)"
            setTextColor(Color.WHITE)
            isChecked = core.killSwitch.autonomous
            setOnCheckedChangeListener { _, on ->
                core.killSwitch.setAutonomous(on)
                core.actionLog.append("app", "kill_switch", buildJsonObject { put("autonomous", on) }, "ok")
                status.text = if (on) "Autonomous mode ON" else "Autonomous mode OFF: nothing will run"
                refreshLog()
            }
        })

        section("CHAT")
        val prompt = field("Message (Nexus Sub Nano: try \"ip demo\")", lines = 3)
        answer = heading("", 14f)
        button("Send") {
            val text = prompt.text.toString()
            answer.text = "Thinking with ${core.adapter.adapterId}…"
            scope.launch {
                answer.text = try {
                    withContext(Dispatchers.IO) { core.reasoning.respond(text) }
                } catch (e: Exception) {
                    "Error: ${e.message}"
                }
                refreshLog()
            }
        }
        page.addView(answer)

        section("LOCAL SEED REGISTRY")
        button("Scan and run new seeds now") { background("Scanning…") { core.executor.scanAndRun().let { "Ran: ${it.ifEmpty { listOf("nothing new") }.joinToString()}" } } }
        button("Re-run all seeds") { background("Running…") { core.executor.discoverSeeds().onEach { core.executor.runSeed(it) }.let { "Ran ${it.size} seed(s)" } } }
        button("Install example seed") {
            status.text = driver.installExampleSeed()
            refreshSeeds()
        }
        val seedUrl = field("Seed manifest URL (https://…/seed.json)")
        button("Install seed from URL") {
            val url = seedUrl.text.toString().trim()
            background("Downloading seed…") { installFromUrl(url) }
        }
        seedList = heading("No seeds discovered.", 14f)
        page.addView(seedList)

        section("NEXUS AI SUB NANO (on-device, not an LLM)")
        button("Run IP recovery demo") { background("Running Nexus models…") { core.nexusAdapter.demo() } }
        button("Register bundled models") { status.text = core.models.registerNexusModels() }

        section("GAME CONTROL (offline / single-player games)")
        gameStatus = heading("", 14f)
        page.addView(gameStatus)
        enableGameControl = button("Turn on Game Control (Accessibility settings)") {
            startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        button("Allow screen capture (this session)") {
            val mpm = getSystemService(android.media.projection.MediaProjectionManager::class.java)
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
        }
        button("Open test game") { startActivity(Intent(this, TargetGameActivity::class.java)) }
        button("Install example game seed") { background("Installing…") { core.installExampleGameSeed() } }
        button("Play test game now (no AI, colour policy)") {
            background("Playing the test game…") {
                val outs = core.executor.runActions(ai.universal.core.exec.ActionParser.parseScript(
                    """[{"type":"game_loop","package":"$packageName","activity":"${TargetGameActivity::class.java.name}",
                        "policy":"tap_color","color":"#ff1744","max_steps":20,"rate_hz":1}]"""), "app")
                outs.firstOrNull()?.let { if (it.ok) "Game loop finished: ${it.result}" else "Game loop failed: ${it.error}" } ?: "Nothing ran"
            }
        }
        button("Stop game loops") { core.executor.stopGameLoops(); status.text = "Stopping game loops after their current step." }
        page.addView(heading(
            "Online games with anti-cheat may ban accounts that use automation. Use this for offline and single-player games.",
            12f))

        section("SETTINGS · OpenAI-compatible endpoint")
        val baseUrl = field("Base URL, e.g. https://api.openai.com/v1 or http://192.168.1.10:11434/v1", core.settings.baseUrl)
        val apiKey = field("API key (blank for local servers)", core.settings.apiKey, password = true)
        val model = field("Model, e.g. gpt-4o-mini, llama3.1", core.settings.model)
        button("Save settings") {
            core.settings.baseUrl = baseUrl.text.toString()
            core.settings.apiKey = apiKey.text.toString()
            core.settings.model = model.text.toString()
            core.actionLog.append("app", "settings_saved", buildJsonObject {
                put("base_url", core.settings.baseUrl); put("model", core.settings.model)
            }, "ok")
            status.text = "Saved. Chat now uses ${core.adapter.adapterId}"
        }

        section("ACTION LOG (append-only)")
        button("Refresh log") { refreshLog() }
        button("Export log (JSONL)") {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/x-ndjson"
                putExtra(Intent.EXTRA_TITLE, "universal-ai-actions.jsonl")
            }, REQ_EXPORT)
        }
        logView = heading("", 11f).apply { typeface = Typeface.MONOSPACE }
        page.addView(logView)

        page.addView(heading(
            "Warning: autonomous mode runs seeds and model tool calls with this app's permissions " +
            "(network, its private files) without asking. The action log is the record of what ran. " +
            "Turn the switch off to stop everything.",
            12f
        ).apply { setPadding(0, 28, 0, 0) })

        val scroll = ScrollView(this).apply { addView(page) }
        setContentView(scroll)
    }

    private fun background(busy: String, work: () -> String) {
        status.text = busy
        scope.launch {
            status.text = try { withContext(Dispatchers.IO) { work() } } catch (e: Exception) { "Error: ${e.message}" }
            refreshSeeds()
            refreshLog()
        }
    }

    private fun installFromUrl(url: String): String {
        val http = UrlConnectionHttp()
        return core.actionLog.record("app", "install_seed", JsonPrimitive(url), { JsonPrimitive(it) }) {
            val r = http.request("GET", url)
            require(r.code in 200..299) { "HTTP ${r.code}" }
            val manifest = JSONObject(r.body)
            val entry = manifest.opt("entrypoint")
            if (entry is String) {
                val entryUrl = java.net.URL(java.net.URL(url), entry).toString()
                val e = http.request("GET", entryUrl)
                require(e.code in 200..299) { "entrypoint HTTP ${e.code}" }
                driver.installSeed(r.body, entry, e.body)
            } else {
                driver.installSeed(r.body, null, null)
            }
        }
    }

    @Deprecated("Activity result API is not available on plain Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode == REQ_CAPTURE) {
            if (resultCode == RESULT_OK && data != null) {
                ScreenCaptureService.start(this, resultCode, data)
                status.text = "Screen capture allowed for this session."
            } else status.text = "Screen capture was not allowed."
            refreshGameStatus()
            return
        }
        if (requestCode == REQ_EXPORT && resultCode == RESULT_OK && uri != null) {
            contentResolver.openOutputStream(uri)?.use { core.actionLog.exportTo(it) }
            status.text = "Action log exported."
        }
    }

    private fun refreshLog() {
        val entries = core.actionLog.tail(40).asReversed()
        logView.text = if (entries.isEmpty()) "No actions yet." else entries.joinToString("\n") { e ->
            "#${e.seq} ${e.time} ${e.status.uppercase()} ${e.source} ${e.action} (${e.durationMs} ms)" +
                (e.error?.let { "\n   error: $it" } ?: "")
        }
    }

    private fun refreshSeeds() {
        val seeds = driver.scan()
        seedList.text = if (seeds.isEmpty()) {
            "No valid seeds found.\n\nUse “Install example seed” to create a local test seed."
        } else {
            seeds.joinToString("\n\n") {
                "${it.name} (${it.id})\nVersion: ${it.version}\nCapabilities: ${it.capabilities.joinToString()}" +
                    "\nEntrypoint: ${it.entrypoint ?: "none (manifest only, nothing to run)"}"
            }
        }
    }

    companion object {
        private const val REQ_EXPORT = 41
        private const val REQ_CAPTURE = 42
    }
}
