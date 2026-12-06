package ai.universal.runtime

import android.content.Context
import ai.universal.core.exec.AutonomousExecutor
import ai.universal.core.exec.KillSwitch
import ai.universal.core.log.ActionLog
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Composition root for the model-independent Universal AI core. */
class UniversalCore(context: Context) {
    private val appContext = context.applicationContext
    val memory = MemoryStore(appContext)
    val models = ModelManager(appContext)
    val seeds = LocalSeedDriver(appContext)
    val settings = Settings(appContext)

    /** Append-only JSONL log of every autonomous action: files/logs/actions.jsonl */
    val actionLog = ActionLog(File(appContext.filesDir, "logs/actions.jsonl"))

    /** Global kill switch. Autonomous is ON unless files/autonomy.disabled exists. */
    val killSwitch = KillSwitch(File(appContext.filesDir, "autonomy.disabled"))

    val executor = AutonomousExecutor(actionLog, appContext.filesDir, seeds.root, killSwitch)

    val nexusAdapter = NexusSubNanoAdapter(executor)
    val openAiAdapter = OpenAICompatibleAdapter(settings, executor)

    /** Picks the OpenAI-compatible adapter when an endpoint is set, otherwise Nexus Sub Nano. */
    val adapter: InferenceAdapter = object : InferenceAdapter {
        override val adapterId: String get() = current().adapterId
        override suspend fun generate(prompt: String, context: List<MemoryEntry>) = current().generate(prompt, context)
        private fun current(): InferenceAdapter = if (settings.hasRemoteModel) openAiAdapter else nexusAdapter
    }

    val reasoning = ReasoningEngine(memory, adapter)

    private var watcher: ScheduledExecutorService? = null

    /** Copy the bundled example game seed into files/seeds; the watcher then runs it. */
    fun installExampleGameSeed(): String {
        val dir = File(seeds.root, "example-game-player").apply { mkdirs() }
        appContext.assets.open("seeds/example-game-player/seed.json").use { input ->
            File(dir, "seed.json").outputStream().use { input.copyTo(it) }
        }
        return "Example game seed installed. It will launch the test game and play it on its own."
    }

    init {
        // Seeds can ask a model something with the "prompt" action.
        executor.promptRunner = { prompt, _ ->
            kotlinx.coroutines.runBlocking { adapter.generate(prompt, emptyList()) }
        }
        // Game control: AccessibilityService gestures + screen capture.
        executor.gameController = AndroidGameController(appContext)
        // game_loop "model" policy uses the OpenAI-compatible endpoint (needs a vision model).
        executor.chatClientProvider = {
            if (settings.hasRemoteModel) ai.universal.core.llm.OpenAIChatClient(settings.chat) else null
        }
    }

    /** Watch files/seeds and run every new or changed seed automatically, every [periodSeconds]. */
    @Synchronized
    fun startWatching(periodSeconds: Long = 10, onRan: (List<String>) -> Unit = {}) {
        if (watcher != null) return
        watcher = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "seed-watcher").apply { isDaemon = true } }
            .also { s ->
                s.scheduleWithFixedDelay({
                    val ran = runCatching { executor.scanAndRun() }.getOrDefault(emptyList())
                    if (ran.isNotEmpty()) onRan(ran)
                }, 0, periodSeconds, TimeUnit.SECONDS)
            }
    }

    @Synchronized
    fun stopWatching() {
        watcher?.shutdownNow()
        watcher = null
    }
}
