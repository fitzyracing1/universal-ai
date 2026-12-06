// Copyright (c) 2026 Joshua Almeida
package ai.universal.core

import ai.universal.core.exec.ActionParseException
import ai.universal.core.exec.ActionParser
import ai.universal.core.exec.AutonomousExecutor
import ai.universal.core.exec.HttpResponse
import ai.universal.core.exec.KillSwitch
import ai.universal.core.game.ColorTargetPolicy
import ai.universal.core.game.Frame
import ai.universal.core.game.GameController
import ai.universal.core.game.GameDecision
import ai.universal.core.game.GameObservation
import ai.universal.core.game.GamePolicy
import ai.universal.core.game.Stroke
import ai.universal.core.llm.AgentLoop
import ai.universal.core.llm.ChatSettings
import ai.universal.core.llm.OpenAIChatClient
import ai.universal.core.log.ActionLog
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** A fake phone: a 100x200 screen with a red 10x10 target that moves when tapped. */
class FakeGameController : GameController {
    override val screenWidth = 1000
    override val screenHeight = 2000
    var available = true
    var targetX = 200; var targetY = 300   // in frame pixels (100x200 frame)
    var score = 0
    val gestures = mutableListOf<List<Stroke>>()
    val globals = mutableListOf<String>()
    val launched = mutableListOf<String>()
    var frames = 0

    override fun unavailableReason() = if (available) null else "Game Control accessibility service is off"

    override fun gesture(strokes: List<Stroke>): Boolean {
        gestures += strokes
        val (x, y) = strokes.first().points.first()
        // frame pixel -> screen pixel is x10
        if (strokes.size == 1 && x / 10 in (targetX / 10 - 6f)..(targetX / 10 + 6f) && y / 10 in (targetY / 10 - 6f)..(targetY / 10 + 6f)) {
            score++
            targetX = 100 + (score * 370) % 800; targetY = 200 + (score * 530) % 1600
        }
        return true
    }

    override fun globalAction(name: String) = name in setOf("back", "home", "recents").also { globals += name }

    override fun captureFrame(maxWidth: Int): Frame {
        frames++
        val w = 100; val h = 200
        val px = IntArray(w * h) { 0xFF101820.toInt() }
        for (y in targetY / 10 - 5 until targetY / 10 + 5) for (x in targetX / 10 - 5 until targetX / 10 + 5) {
            if (x in 0 until w && y in 0 until h) px[y * w + x] = 0xFFFF1744.toInt()
        }
        return Frame(w, h, px, source = "fake") { "BASE64JPEG" }
    }

    override fun screenText(maxChars: Int) = "TextView \"Score: $score\""
    override fun launchApp(packageName: String, activity: String?) = true.also { launched += "$packageName/$activity" }
    override fun waitFrames(frames: Int) {}
}

class GameLoopTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var log: ActionLog
    private lateinit var kill: KillSwitch
    private lateinit var http: FakeHttp
    private lateinit var ex: AutonomousExecutor
    private lateinit var game: FakeGameController

    @Before fun setUp() {
        val root = tmp.newFolder("files")
        log = ActionLog(File(root, "logs/actions.jsonl"))
        kill = KillSwitch(File(root, "autonomy.disabled"))
        http = FakeHttp()
        ex = AutonomousExecutor(log, root, File(root, "seeds"), kill, http)
        game = FakeGameController()
        ex.gameController = game
        ex.chatClientProvider = { OpenAIChatClient(ChatSettings("http://model.local/v1", "", "vision"), http) }
    }

    private fun run(script: String) = ex.runActions(ActionParser.parseScript(script), "test")

    @Test fun parsesGameActionsAndToolCalls() {
        val a = ActionParser.parseScript("""[{"type":"tap","x":0.5,"y":0.5},{"type":"game_loop","policy":"tap_color","color":"#ff1744"}]""")
        assertEquals(listOf("tap", "game_loop"), a.map { it.type })
        assertEquals("2", ActionParser.fromToolCall("double_tap", """{"x":0.1,"y":0.2}""")[0].args["count"].toString())
        assertEquals("swipe", ActionParser.fromToolCall("swipe", """{"x1":0,"y1":0,"x2":1,"y2":1}""")[0].type)
        assertThrows(ActionParseException::class.java) { ActionParser.fromToolCall("teleport", "{}") }
    }

    @Test fun gestureActionsMapNormalisedCoordinatesToPixels() {
        val outs = run("""[
            {"type":"tap","x":0.5,"y":0.25},
            {"type":"tap","x":0.1,"y":0.1,"count":2},
            {"type":"hold","x":10,"y":20,"units":"px","duration_ms":900},
            {"type":"swipe","x1":0,"y1":1,"x2":1,"y2":0,"duration_ms":200},
            {"type":"gesture","strokes":[{"points":[[0.1,0.1],[0.2,0.2],[0.3,0.1]],"start_ms":0,"duration_ms":300},{"points":[[0.9,0.9]],"start_ms":100,"duration_ms":400}]},
            {"type":"key","name":"back"},
            {"type":"key","name":"teleport"},
            {"type":"launch_app","package":"com.example.game","activity":".Main"},
            {"type":"wait_frames","frames":3}]""")
        assertEquals(listOf(true, true, true, true, true, true, false, true, true), outs.map { it.ok })
        assertEquals(499.5f, game.gestures[0].single().points.single().first, 0.01f)
        assertEquals(2, game.gestures[1].size)                  // double tap = 2 strokes
        assertEquals(150L, game.gestures[1][1].startMs)         // second tap starts after the first
        assertEquals(10f to 20f, game.gestures[2].single().points.single())
        assertEquals(900L, game.gestures[2].single().durationMs)
        assertEquals(2, game.gestures[4].size)
        assertEquals(listOf("back", "teleport"), game.globals)
        assertEquals(listOf("com.example.game/.Main"), game.launched)
        assertTrue(log.readAll().all { it.source == "test" })
    }

    @Test fun reportsWhenGameControlIsOff() {
        game.available = false
        val o = run("""[{"type":"tap","x":0.5,"y":0.5}]""").single()
        assertFalse(o.ok)
        assertTrue(o.error!!.contains("accessibility service is off"))
    }

    @Test fun colorPolicyFindsTheTarget() {
        val d = ColorTargetPolicy(0xFF1744).decide(GameObservation(0, game.captureFrame(512), null, emptyList(), "g"))
        val tap = d.actions.single()
        assertEquals(0.2, tap.args["x"]!!.jsonPrimitive.content.toDouble(), 0.01)
        assertEquals(0.15, tap.args["y"]!!.jsonPrimitive.content.toDouble(), 0.01)
    }

    @Test fun scriptedColorLoopScoresAndLogsEveryStep() {
        val o = run("""[{"type":"game_loop","policy":"tap_color","color":"#ff1744","max_steps":8,"rate_hz":10}]""").single()
        assertTrue(o.error, o.ok)
        assertEquals(8, game.score)
        assertEquals("max_steps", o.result.jsonObject["stopped_because"]!!.jsonPrimitive.content)
        val entries = log.readAll()
        assertEquals(8, entries.count { it.action == "game_step" })
        assertEquals(8, entries.count { it.action == "tap" && it.source == "test/game_loop:tap_color" })
        assertEquals("game_loop", entries.last().action)
    }

    @Test fun visionModelLoopSendsImageAndRunsToolCalls() {
        fun toolReply(name: String, args: String) = HttpResponse(200, """{"choices":[{"message":{"role":"assistant","content":null,
            "tool_calls":[{"id":"c","type":"function","function":{"name":"$name","arguments":${kotlinx.serialization.json.JsonPrimitive(args)}}}]}}]}""", emptyMap())
        http.replies.addAll(listOf(
            toolReply("tap", """{"x":0.2,"y":0.15}"""),
            toolReply("swipe", """{"x1":0.1,"y1":0.9,"x2":0.1,"y2":0.1}"""),
            toolReply("game_done", """{"reason":"won"}""")))
        val o = run("""[{"type":"game_loop","goal":"tap the red square","package":"com.example.game","launch_wait_ms":0,"max_steps":10,"rate_hz":10}]""").single()
        assertTrue(o.error, o.ok)
        assertEquals("game_done", o.result.jsonObject["stopped_because"]!!.jsonPrimitive.content)
        assertEquals(1, game.score)
        assertEquals(listOf("com.example.game/null"), game.launched)
        assertEquals(3, http.requests.size)
        val body = http.requests[0].third!!
        assertTrue(body.contains("data:image/jpeg;base64,BASE64JPEG"))
        assertTrue(body.contains("\"image_url\""))
        assertTrue(body.contains("game_done"))
        assertTrue(body.contains("Score: 0"))     // node-tree text goes to the model too
        assertTrue(http.requests[1].third!!.contains("Your last actions: tap"))
    }

    @Test fun killSwitchAndStopEndTheLoop() {
        var steps = 0
        ex.extraPolicies["count"] = { _ -> object : GamePolicy {
            override val id = "count"
            override fun decide(obs: GameObservation): GameDecision {
                steps++
                if (steps == 3) kill.setAutonomous(false)
                return GameDecision(emptyList())
            }
        } }
        val o = ex.runOne(ActionParser.parseAction(kotlinx.serialization.json.Json.parseToJsonElement(
            """{"type":"game_loop","policy":"count","max_steps":100,"rate_hz":10}""")), "test", mutableMapOf(), 0)
        // The loop notices the kill switch after step 3; the outer action finished before the switch flipped.
        assertEquals(3, steps)
        assertTrue(o.ok)
        assertEquals("kill_switch", o.result.jsonObject["stopped_because"]!!.jsonPrimitive.content)

        kill.setAutonomous(true)
        steps = 0
        ex.extraPolicies["stopper"] = { _ -> object : GamePolicy {
            override val id = "stopper"
            override fun decide(obs: GameObservation): GameDecision { steps++; if (steps == 2) ex.stopGameLoops(); return GameDecision(emptyList()) }
        } }
        val o2 = run("""[{"type":"game_loop","policy":"stopper","max_steps":100,"rate_hz":10}]""").single()
        assertEquals("stopped", o2.result.jsonObject["stopped_because"]!!.jsonPrimitive.content)
        assertEquals(2, steps)
    }

    @Test fun agentLoopForwardsScreenshotsToTheModel() {
        http.replies.addAll(listOf(
            HttpResponse(200, """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[{"id":"s","type":"function","function":{"name":"screenshot","arguments":"{}"}}]}}]}""", emptyMap()),
            HttpResponse(200, """{"choices":[{"message":{"content":"I see the game."}}]}""", emptyMap())))
        val answer = AgentLoop(ex.chatClientProvider!!()!!, ex).run("look at the screen", emptyList(), "model:test")
        assertEquals("I see the game.", answer)
        val second = http.requests[1].third!!
        assertTrue(second.contains("data:image/jpeg;base64,BASE64JPEG"))
        assertTrue(second.contains("Score: 0"))
    }
}
